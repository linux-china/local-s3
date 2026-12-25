package com.robothy.s3.core.storage;

import com.robothy.s3.core.exception.DataPathLockedException;
import com.robothy.s3.core.util.PathUtils;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.h2.mvstore.DataUtils;
import org.h2.mvstore.MVStore;
import org.h2.mvstore.MVStoreException;

/**
 * The key-value store of one LocalS3 service, {@value #FILE_NAME}, which holds the metadata of all its buckets; which
 * mode uses which store is described in {@code docs/architecture.md#metadata-locals3store}.
 *
 * <p>MVStore locks the file it opens, so the services of a JVM that use the same data directory share one open store,
 * reference-counted, which also keeps them from overwriting each other's metadata. A shared store stays open for reading
 * or for writing as it was first opened: {@linkplain #readOnly(Path)} shares a writable store, but
 * {@linkplain #persistent(Path)} rejects one that is open read-only.
 *
 * <p>The first holder that opens a directory for writing starts the {@linkplain UnreferencedContentSweeper}. The file is
 * compacted once it is mostly superseded chunks: while it runs ({@linkplain #compactIfWasteful()}), so that a
 * long-running service, e.g. in an IDE, doesn't keep the room of every write it took, and when the last holder closes
 * it ({@linkplain #closeCompactionTime()}).
 *
 * <p>A {@linkplain PersistencePolicy#FAST} store holds the actions of {@linkplain #whenDurable(Runnable)} until
 * MVStore has written the chunk that holds the change they follow, so that a killed process never leaves metadata
 * that references content deleted after a change that wasn't written.
 */
public final class LocalS3Store implements AutoCloseable {

  private static final Logger log = LoggerFactory.getLogger(LocalS3Store.class);

  /**
   * The name of the metadata file of a data directory.
   */
  public static final String FILE_NAME = "buckets.mvstore";

  /**
   * The live metadata up to which a wasteful file is rewritten when the last holder closes the store, in bytes.
   * Rewriting costs the live metadata, about a second per hundred megabytes; for more, a shutdown, e.g. of an IDE, or
   * of a container that {@code docker stop} kills after 10 seconds, would wait for it too long.
   */
  static final long CLOSE_REWRITE_MAX_LIVE_BYTES = 256L * 1024 * 1024;

  /**
   * How often a store open for writing checks whether its file is worth compacting, in seconds.
   */
  private static final long COMPACTION_CHECK_INTERVAL = 30;

  /**
   * The size below which the file of a store isn't compacted while it runs: the room it could reclaim is too small to
   * matter.
   */
  static final long COMPACTION_MIN_FILE_SIZE = 16L * 1024 * 1024;

  /**
   * The percentage of the file that the live metadata fills, at or above which the file isn't compacted while it runs.
   */
  static final int COMPACTION_MAX_FILL_RATE = 50;

  /**
   * Time allotted to a compaction while the store runs, in milliseconds. It holds the store lock of MVStore, so the
   * commits of the requests wait for it; what it costs is the live metadata, which it rewrites, not the size of the
   * file.
   */
  private static final int RUNTIME_COMPACTION_TIME = 1000;

  /**
   * How often a {@linkplain PersistencePolicy#FAST} store checks whether MVStore has written the changes that
   * {@linkplain #whenDurable(Runnable)} actions wait for, in milliseconds; MVStore writes them at most a second after
   * they are made.
   */
  private static final long DURABILITY_CHECK_INTERVAL = 200;

  /**
   * The stores of the files that are open, by the absolute path of the file. Guarded by itself, and notified when a
   * store is removed.
   *
   * <p>A store stays here while it is being closed, with no {@linkplain #holders}, since it still locks its file:
   * opening the file meanwhile would fail as if another process had locked it, so it waits, see
   * {@linkplain #awaitClosing(Path)}. It isn't closed under the lock, so that opening another file doesn't wait for as
   * long as compacting this one takes.
   *
   * <p>Static by design: MVStore locks the file it opens, so the services of a JVM that use the same data directory
   * must share one open store rather than each open their own. It is only locked when a store is opened or closed,
   * never by a request.
   */
  private static final Map<Path, LocalS3Store> OPEN_FILES = new HashMap<>();

  private final MVStore store;

  /**
   * When the changes written to this store reach the disk; {@linkplain PersistencePolicy#DURABLE} for a store that
   * has no file, whose changes never do.
   */
  private final PersistencePolicy policy;

  /**
   * The file that the store holds open; {@code null} for an in-memory store, which is shared with nobody.
   */
  private final Path file;

  /**
   * How many holders {@linkplain #close()} the store before it is closed; {@code 0} once it is being closed. Guarded
   * by {@linkplain #OPEN_FILES}.
   */
  private int holders = 1;

  /**
   * The sweep of the unreferenced content files of the data directory, which the last holder stops before the store is
   * closed; {@code null} if there is none. Set before the store is handed out.
   */
  private UnreferencedContentSweeper sweeper;

  /**
   * The periodic compaction of the file, which the last holder stops before the store is closed; {@code null} for a
   * store that is not open for writing. Guarded by {@linkplain #compactionLock}.
   */
  private ScheduledFuture<?> compaction;

  /**
   * Held by a compaction while it runs and by {@linkplain #close()} while it stops them, so that the store isn't
   * closed under a compaction.
   */
  private final Object compactionLock = new Object();

  /**
   * The actions of {@linkplain #whenDurable(Runnable)} that wait for MVStore to write the change they follow, in the
   * order of the versions they wait for. Guarded by itself.
   */
  private final Deque<DurabilityWaiter> durabilityWaiters = new ArrayDeque<>();

  /**
   * The periodic run of the {@linkplain #durabilityWaiters} whose change is written; {@code null} for a store that
   * commits every change, or that is not open for writing.
   */
  private ScheduledFuture<?> durabilityCheck;

  private LocalS3Store(MVStore store, Path file, PersistencePolicy policy) {
    this.store = store;
    this.file = file;
    this.policy = policy;
  }

  /**
   * Open a store that keeps the metadata in memory, and writes no file.
   *
   * @return a new store.
   */
  public static LocalS3Store inMemory() {
    // Nothing is written to a disk, so committing a change costs almost nothing and there is no policy to choose.
    return new LocalS3Store(MVStore.open(null), null, PersistencePolicy.DURABLE);
  }

  /**
   * Open the store of a data directory for reading and writing, creating the directory and the file if they don't
   * exist.
   *
   * @param dataPath the data directory.
   * @return the store over {@code dataPath/}{@value #FILE_NAME}, shared with the other holders of the same file.
   * @throws IllegalStateException if the file is already open read-only, e.g. by an {@code IN_MEMORY} service that is
   *     loading its initial data from the same directory. Such a store can't be written, and can't become writable
   *     while its holder still reads it.
   */
  public static LocalS3Store persistent(Path dataPath) {
    return persistent(dataPath, PersistencePolicy.DURABLE);
  }

  /**
   * Open the store of a data directory for reading and writing, creating the directory and the file if they don't
   * exist.
   *
   * <p>If no holder has the store open, and the file exists, the content files of the directory that the metadata
   * doesn't reference are deleted in the background, see {@linkplain UnreferencedContentSweeper}, until the last holder
   * closes the store.
   *
   * @param dataPath the data directory.
   * @param policy when the changes written to the store reach the disk.
   * @return the store over {@code dataPath/}{@value #FILE_NAME}, shared with the other holders of the same file.
   * @throws IllegalStateException if the file is already open read-only, or open with another policy, see
   *     {@linkplain #persistent(Path)}.
   */
  public static LocalS3Store persistent(Path dataPath, PersistencePolicy policy) {
    Objects.requireNonNull(dataPath, "dataPath");
    Objects.requireNonNull(policy, "policy");
    PathUtils.createDirectoryIfNotExist(dataPath);
    return open(fileOf(dataPath), false, policy);
  }

  /**
   * Open the store of a data directory for reading, e.g. to load the initial data of an {@code IN_MEMORY} service.
   *
   * @param dataPath the data directory.
   * @return the store over {@code dataPath/}{@value #FILE_NAME}, shared with the other holders of the same file, which
   *     is writable if one of them writes it; an empty in-memory store if the directory holds no {@value #FILE_NAME}.
   */
  public static LocalS3Store readOnly(Path dataPath) {
    Objects.requireNonNull(dataPath, "dataPath");
    Path file = fileOf(dataPath);
    synchronized (OPEN_FILES) {
      awaitClosing(file);
      if (!OPEN_FILES.containsKey(file) && !Files.isRegularFile(file)) {
        // Nothing to read, and opening a file that doesn't exist read-only fails.
        return inMemory();
      }
      return open(file, true, PersistencePolicy.DURABLE);
    }
  }

  private static Path fileOf(Path dataPath) {
    return dataPath.toAbsolutePath().normalize().resolve(FILE_NAME);
  }

  /**
   * Open the store of a file, or share the one that is already open. Writing a store that is open read-only is rejected
   * here, where the reason is known, rather than by MVStore at the first write, long after the store was handed out.
   *
   * @param file the file of the store.
   * @param readOnly whether the caller only reads the store.
   * @return the store, whose holder the caller now is.
   * @throws IllegalStateException if the caller writes the store and it is open read-only.
   * @throws DataPathLockedException if another process holds the file open.
   */
  private static LocalS3Store open(Path file, boolean readOnly, PersistencePolicy policy) {
    synchronized (OPEN_FILES) {
      awaitClosing(file);
      LocalS3Store open = OPEN_FILES.get(file);
      if (open != null) {
        if (!readOnly && open.store.isReadOnly()) {
          throw new IllegalStateException("The metadata store " + file + " is open read-only, e.g. to load the"
              + " initial data of an IN_MEMORY service, so it can't be opened for writing at the same time."
              + " Give the service that writes it a data directory of its own, or open it once the read-only"
              + " holder has closed it.");
        }
        if (!readOnly && open.policy != policy) {
          throw new IllegalStateException("The metadata store " + file + " is open with the persistence policy "
              + open.policy + ", so it can't be opened with " + policy + " at the same time: the holders of a store"
              + " share when its changes reach the disk. Configure the services of a data directory the same way.");
        }
        open.holders++;
        return open;
      }
      MVStore.Builder builder = new MVStore.Builder().fileName(file.toString());
      if (readOnly) {
        builder.readOnly();
      }
      boolean existed = Files.isRegularFile(file);
      Instant openedAt = Instant.now();
      // A DURABLE store commits every change itself; a FAST one leaves that to the background thread of MVStore,
      // which commits at most a second after a change, or once a megabyte of them is unsaved.
      LocalS3Store store = new LocalS3Store(openLocking(builder, file), file, policy);
      if (!readOnly && existed) {
        // No holder of this JVM writes the directory, and MVStore's lock of the file keeps other processes out, so no
        // request is storing content that the metadata doesn't reference yet. A new file references nothing.
        store.sweeper = UnreferencedContentSweeper.start(store.store, file.getParent(), openedAt);
      }
      if (!readOnly) {
        synchronized (store.compactionLock) {
          store.compaction = Compactor.EXECUTOR.scheduleWithFixedDelay(store::compactQuietly,
              COMPACTION_CHECK_INTERVAL, COMPACTION_CHECK_INTERVAL, TimeUnit.SECONDS);
        }
        if (!store.commitsEveryChange()) {
          store.durabilityCheck = Compactor.EXECUTOR.scheduleWithFixedDelay(store::runDurableQuietly,
              DURABILITY_CHECK_INTERVAL, DURABILITY_CHECK_INTERVAL, TimeUnit.MILLISECONDS);
        }
      }
      OPEN_FILES.put(file, store);
      return store;
    }
  }

  /**
   * Wait until the store of a file is closed, if it is being closed. The caller holds the lock of
   * {@linkplain #OPEN_FILES}, which is released while it waits. An interrupt doesn't end the wait, which is as long as
   * {@linkplain #close()} takes, and is kept for the caller.
   */
  private static void awaitClosing(Path file) {
    boolean interrupted = false;
    LocalS3Store open = OPEN_FILES.get(file);
    while (open != null && open.holders == 0) {
      try {
        OPEN_FILES.wait();
      } catch (InterruptedException _) {
        interrupted = true;
      }
      open = OPEN_FILES.get(file);
    }
    if (interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  /**
   * Open the store that {@code builder} describes, which locks its file.
   *
   * @throws DataPathLockedException if another process locked the file, so that callers can tell it from the other
   *     failures without parsing the message of MVStore.
   */
  private static MVStore openLocking(MVStore.Builder builder, Path file) {
    try {
      return builder.open();
    } catch (MVStoreException e) {
      if (e.getErrorCode() == DataUtils.ERROR_FILE_LOCKED) {
        throw new DataPathLockedException(file.getParent(), e);
      }
      throw e;
    }
  }

  /**
   * The sweep of the unreferenced content files that opening the store started; for tests.
   *
   * @return the sweep; {@code null} if none was started.
   */
  UnreferencedContentSweeper sweeper() {
    return sweeper;
  }

  /**
   * Compact the file if it is mostly room that no metadata uses anymore.
   *
   * <p>A commit appends a chunk to the file rather than replacing the chunks it supersedes, whose room MVStore reuses
   * only once they are older than its retention time, and never gives back while the store is open. A service that
   * takes many small writes, e.g. the files of a table that a big data engine writes, therefore grows the file to many
   * times the metadata it holds, which only closing the store would reclaim otherwise.
   *
   * <p>Compacting rewrites the live metadata next to each other and truncates the file, after syncing what it moves
   * to the disk. The file is compacted only once it is at least {@value #COMPACTION_MIN_FILE_SIZE} bytes and less than
   * {@value #COMPACTION_MAX_FILL_RATE}% full, so a store that is written little is left alone.
   *
   * @return {@code true} if the file was compacted.
   */
  boolean compactIfWasteful() {
    synchronized (compactionLock) {
      if (compaction == null || store.isClosed() || store.isReadOnly()) {
        return false;
      }
      if (store.getFileStore().size() < COMPACTION_MIN_FILE_SIZE || !isMostlySuperseded()) {
        return false;
      }
      // Compacting overwrites the chunks it frees whatever the retention time is, and leaves the retention time at
      // 0; the chunks that later commits free are kept for the usual time again.
      int retentionTime = store.getRetentionTime();
      try {
        store.compactFile(RUNTIME_COMPACTION_TIME);
      } finally {
        store.setRetentionTime(retentionTime);
      }
      return true;
    }
  }

  /**
   * Whether less than {@value #COMPACTION_MAX_FILL_RATE}% of the file is live metadata, i.e. whether compacting it
   * reclaims at least as much as it rewrites.
   */
  private boolean isMostlySuperseded() {
    return liveFillRate() < COMPACTION_MAX_FILL_RATE;
  }

  /**
   * The percentage of the file that live metadata fills: of the room that chunks take, what the chunks still use. A
   * chunk that no metadata uses anymore takes its room until a commit drops it, which a store that isn't written
   * doesn't do, so the room that chunks take alone overstates what is live.
   */
  int liveFillRate() {
    return store.getFillRate() * store.getFileStore().getChunksFillRate() / 100;
  }

  private void compactQuietly() {
    try {
      long before = store.getFileStore().size();
      if (compactIfWasteful()) {
        log.debug("Compacted {} from {} to {} bytes.", file, before, store.getFileStore().size());
      }
    } catch (RuntimeException e) {
      // Not compacting leaves the file larger than it needs to be, and closing the store compacts it anyway.
      log.warn("Failed to compact {}; it is compacted when the service is shut down.", file, e);
    }
  }

  /**
   * The MVStore that holds the metadata.
   *
   * @return the store.
   */
  public MVStore store() {
    return store;
  }

  /**
   * When the changes written to this store reach the disk.
   *
   * @return the policy the store was opened with.
   */
  public PersistencePolicy policy() {
    return policy;
  }

  /**
   * Whether a change must be committed as it is written, i.e. whether the store was opened as
   * {@linkplain PersistencePolicy#DURABLE}.
   *
   * @return {@code true} if every change is committed.
   */
  public boolean commitsEveryChange() {
    return policy == PersistencePolicy.DURABLE;
  }

  /**
   * Whether the store keeps its metadata in memory and writes no file, which {@linkplain #inMemory()} opens. Such a
   * store is the only copy of what it holds, so nothing that is read from it may be dropped and read again.
   *
   * @return {@code true} if the store has no file.
   */
  public boolean isInMemory() {
    return file == null;
  }

  /**
   * Whether the store is open for reading only, which {@linkplain #readOnly(Path)} opens a data directory as. Writing
   * such a store fails, so {@linkplain #persistent(Path)} refuses to hand one out.
   *
   * @return {@code true} if the store can only be read.
   */
  public boolean isReadOnly() {
    return store.isReadOnly();
  }

  /**
   * Run an action once the changes written to the store so far are durable: at once if the store commits every change,
   * which its writer did before; otherwise once MVStore has written them, or the store is closed.
   *
   * <p>A {@linkplain PersistencePolicy#FAST} store doesn't commit the changes itself, so that what it writes stays a
   * chunk a second rather than one a change. An action that may not run before the change is written, e.g. deleting
   * the content that the change no longer references, waits for it here instead.
   *
   * @param action the action, which runs on the thread that writes the change, or on the one that checks the store.
   */
  public void whenDurable(Runnable action) {
    Objects.requireNonNull(action, "action");
    if (commitsEveryChange() || store.isReadOnly()) {
      action.run();
      return;
    }
    synchronized (durabilityWaiters) {
      // The changes of the caller are in the current version, or in an earlier one if a commit started meanwhile.
      durabilityWaiters.add(new DurabilityWaiter(store.getCurrentVersion(), action));
    }
  }

  /**
   * Run the {@linkplain #whenDurable(Runnable)} actions whose change MVStore has written, which a
   * {@linkplain PersistencePolicy#FAST} store checks every {@value #DURABILITY_CHECK_INTERVAL} ms; for tests.
   *
   * @return how many actions ran.
   */
  int runDurable() {
    List<DurabilityWaiter> durable = new ArrayList<>();
    synchronized (durabilityWaiters) {
      while (!durabilityWaiters.isEmpty() && isWritten(durabilityWaiters.peekFirst().version())) {
        durable.add(durabilityWaiters.pollFirst());
      }
    }
    durable.forEach(DurabilityWaiter::runQuietly);
    return durable.size();
  }

  /**
   * Whether MVStore has written the changes made while its current version was {@code version}.
   *
   * <p>A commit raises the current version to {@code version + 1} and writes what the maps held as chunk
   * {@code version + 1}; a background commit writes the chunk on a thread of MVStore after it returns, and the chunk
   * counts as written once it is in the file. A version that holds no changes, e.g. an action whose change wrote
   * nothing, is never committed, so it counts as written once the chunk before it is and no change has been made
   * since.
   */
  private boolean isWritten(long version) {
    if (store.isClosed()) {
      return false;
    }
    long lastWritten = store.getFileStore().lastChunkVersion();
    if (lastWritten > version) {
      return true;
    }
    // The current version is read last: if it is still the version, no commit had started when the maps were checked.
    return lastWritten == version && !store.hasUnsavedChanges() && store.getCurrentVersion() == version;
  }

  private void runDurableQuietly() {
    try {
      runDurable();
    } catch (RuntimeException e) {
      // The actions are kept, and run on the next check, or when the store is closed.
      log.warn("Failed to check which changes of {} are written.", file, e);
    }
  }

  /**
   * Write the pending changes to the file, if the store has one.
   */
  public void flush() {
    if (!store.isClosed()) {
      store.commit();
    }
  }

  /**
   * Release the store, closing it and its file once every holder has released it. Releasing it twice from the same
   * holder closes it while another one still reads it, so a holder closes it exactly once.
   */
  @Override
  public void close() {
    if (file == null) {
      if (!store.isClosed()) {
        store.close();
      }
      return;
    }
    synchronized (OPEN_FILES) {
      if (holders == 0 || --holders > 0) {
        return;
      }
    }
    try {
      closeFile();
    } finally {
      // Also if closing it failed: a store that stayed here would keep whoever opens its directory waiting forever.
      synchronized (OPEN_FILES) {
        OPEN_FILES.remove(file);
        OPEN_FILES.notifyAll();
      }
    }
  }

  /**
   * Release the store for a holder that failed to be created, e.g. because its metadata can't be loaded: nobody gets
   * the holder to close it, so the store would keep its data directory locked until the JVM exits.
   *
   * @param failure why the holder failed, which a failure to close the store is suppressed on.
   */
  public void closeAfter(Throwable failure) {
    try {
      close();
    } catch (RuntimeException e) {
      failure.addSuppressed(e);
    }
  }

  /**
   * Close the store and its file, which the last holder has released, and run what waits for its changes to be written.
   * The data directory belongs to this store until that has run: it deletes content, and vectors from the files that the
   * next service of the directory loads.
   */
  private void closeFile() {
    if (sweeper != null) {
      // It reads the store, and would keep touching the data directory after its services are gone.
      sweeper.cancel();
    }
    synchronized (compactionLock) {
      // Waits for a compaction that is running, and keeps the next one from starting.
      if (compaction != null) {
        compaction.cancel(false);
        compaction = null;
      }
      if (durabilityCheck != null) {
        durabilityCheck.cancel(false);
        durabilityCheck = null;
      }
    }
    if (!store.isClosed()) {
      // Writes what is left, and compacts the file if most of it is superseded chunks: a commit appends a chunk rather
      // than replacing what it supersedes, so without this a data directory keeps the room that its writes needed.
      store.close(closeCompactionTime());
    }
    // Every change is written now. If closing failed, the actions are dropped: what they would have deleted is
    // unreferenced content, which the sweep deletes when the data directory is opened next.
    List<DurabilityWaiter> waiters;
    synchronized (durabilityWaiters) {
      waiters = new ArrayList<>(durabilityWaiters);
      durabilityWaiters.clear();
    }
    waiters.forEach(DurabilityWaiter::runQuietly);
  }

  /**
   * How to compact the file when the store is closed, as the argument of {@linkplain MVStore#close(int)}: {@code -1}
   * rewrites the file with the live metadata, {@code 0} leaves it as it is.
   *
   * <p>Only a file that is mostly superseded chunks is rewritten, whatever its size, since nothing waits for the store
   * anymore: rewriting one that is mostly live costs as much and reclaims little. Neither is compacted in place for a
   * bounded time, as while the store runs: that moves the live chunks only once it has rewritten a partly live one, so
   * a file whose superseded chunks are whole, e.g. after a bulk load wrote every key again, keeps its size.
   *
   * @return {@code -1} to rewrite the file, {@code 0} for a store that is not open for writing, a file that is mostly
   *     live, or one that holds more than {@value #CLOSE_REWRITE_MAX_LIVE_BYTES} bytes of live metadata.
   */
  int closeCompactionTime() {
    if (store.isClosed() || store.isReadOnly()) {
      return 0;
    }
    return closeCompactionTime(liveFillRate(), store.getFileStore().size());
  }

  static int closeCompactionTime(int liveFillRate, long fileSize) {
    boolean rewrite = liveFillRate < COMPACTION_MAX_FILL_RATE
        && fileSize / 100 * liveFillRate <= CLOSE_REWRITE_MAX_LIVE_BYTES;
    return rewrite ? -1 : 0;
  }

  /**
   * An action of {@linkplain #whenDurable(Runnable)}, and the version of the store whose changes it waits for.
   */
  private record DurabilityWaiter(long version, Runnable action) {

    void runQuietly() {
      try {
        action.run();
      } catch (RuntimeException e) {
        log.warn("Failed to run an action after its change was written.", e);
      }
    }

  }

  /**
   * The thread that compacts the files of the stores open for writing, created when the first one is opened.
   */
  private static final class Compactor {

    private static final ScheduledExecutorService EXECUTOR = Executors.newSingleThreadScheduledExecutor(task -> {
      Thread thread = new Thread(task, "local-s3-store-compactor");
      thread.setDaemon(true);
      return thread;
    });

  }

}
