package com.robothy.s3.core.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.robothy.s3.core.exception.DataPathLockedException;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.h2.mvstore.MVMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class LocalS3StoreTest {

  @Test
  void theHoldersOfADataDirectoryShareOneStore(@TempDir Path dataPath) {
    try (LocalS3Store first = LocalS3Store.persistent(dataPath);
         LocalS3Store second = LocalS3Store.persistent(dataPath)) {
      assertSame(first, second);
      // The store stays open while the other holder has it.
      second.close();
      assertFalse(first.store().isClosed());
    }
  }

  @Test
  void aReadOnlyHolderSharesTheWritableStoreOfADataDirectory(@TempDir Path dataPath) {
    try (LocalS3Store writable = LocalS3Store.persistent(dataPath);
         LocalS3Store readOnly = LocalS3Store.readOnly(dataPath)) {
      assertSame(writable, readOnly);
      assertFalse(readOnly.isReadOnly());
    }
  }

  @Test
  void openingADataDirectoryLockedByAnotherProcessIsRejected(@TempDir Path dataPath) throws IOException {
    Path file = dataPath.resolve(LocalS3Store.FILE_NAME);
    // Holds the lock of the file like the store of another process does.
    try (FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
         FileLock ignored = channel.lock()) {
      DataPathLockedException e = assertThrows(DataPathLockedException.class,
          () -> LocalS3Store.persistent(dataPath));
      assertEquals(dataPath.toAbsolutePath().normalize(), e.getDataPath());
    }

    // Once the other process has released it, the directory opens again.
    LocalS3Store.persistent(dataPath).close();
  }

  /**
   * A store that is being closed holds the lock of its file until it is, e.g. while it rewrites the file. That lock is
   * the one of this JVM, so opening the directory waits for it rather than blames another process.
   */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  @Timeout(60)
  void openingADataDirectoryWaitsForTheStoreThatIsBeingClosed(boolean readOnly, @TempDir Path dataPath)
      throws Exception {
    LocalS3Store closing = LocalS3Store.persistent(dataPath);
    closing.store().openMap("test").put("key", "value");
    CountDownLatch locked = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    // Holds the lock of MVStore, so that closing the store stops before it closes the file.
    Thread.startVirtualThread(() -> closing.store().executeFilestoreOperation(() -> {
      locked.countDown();
      awaitUninterruptibly(release);
    }));
    locked.await();

    assertOpeningWaitsForClosing(closing, dataPath, readOnly, release);
  }

  /**
   * What waits for a change to be written, e.g. deleting vectors from their file, runs after the file of the store is
   * closed, and mustn't run while the next service uses the directory.
   */
  @Test
  @Timeout(60)
  void openingADataDirectoryWaitsForWhatRunsWhenTheStoreIsClosed(@TempDir Path dataPath) throws Exception {
    LocalS3Store closing = LocalS3Store.persistent(dataPath, PersistencePolicy.FAST);
    // Only closing the store writes the change, so that the action runs then.
    closing.store().setAutoCommitDelay(0);
    closing.store().openMap("test").put("key", "value");
    CountDownLatch release = new CountDownLatch(1);
    closing.whenDurable(() -> awaitUninterruptibly(release));

    assertOpeningWaitsForClosing(closing, dataPath, false, release);
  }

  /**
   * Close a store on a thread that stops halfway until {@code release} is counted down, and open its directory
   * meanwhile.
   */
  private static void assertOpeningWaitsForClosing(LocalS3Store closing, Path dataPath, boolean readOnly,
      CountDownLatch release) throws Exception {
    FutureTask<Void> closed = new FutureTask<>(closing::close, null);
    FutureTask<LocalS3Store> opened = new FutureTask<>(
        () -> readOnly ? LocalS3Store.readOnly(dataPath) : LocalS3Store.persistent(dataPath));
    try {
      Thread closer = Thread.ofPlatform().daemon().start(closed);
      while (closer.getState() != Thread.State.WAITING) {
        assertFalse(closed.isDone(), "Nothing stopped the store from being closed.");
        Thread.sleep(1);
      }
      Thread.ofPlatform().daemon().start(opened);
      assertThrows(TimeoutException.class, () -> opened.get(200, TimeUnit.MILLISECONDS));
    } finally {
      release.countDown();
    }

    closed.get();
    try (LocalS3Store reopened = opened.get()) {
      assertNotSame(closing, reopened);
      assertEquals(readOnly, reopened.isReadOnly());
      assertEquals("value", reopened.store().openMap("test").get("key"));
    }
  }

  private static void awaitUninterruptibly(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * Services that start and stop over one directory at the same time share a store or open it anew, whatever the
   * timing, and what each of them wrote is there.
   */
  @Test
  @Timeout(60)
  void aDataDirectoryIsOpenedAndClosedConcurrently(@TempDir Path dataPath) throws Exception {
    int threads = 4;
    int rounds = 40;
    List<FutureTask<Void>> tasks = new ArrayList<>();
    for (int i = 0; i < threads; i++) {
      String thread = "thread-" + i;
      FutureTask<Void> task = new FutureTask<>(() -> {
        for (int round = 0; round < rounds; round++) {
          try (LocalS3Store store = LocalS3Store.persistent(dataPath)) {
            store.store().openMap("test").put(thread + "-" + round, "value");
            store.flush();
          }
        }
      }, null);
      tasks.add(task);
      Thread.ofPlatform().daemon().start(task);
    }
    for (FutureTask<Void> task : tasks) {
      task.get();
    }

    try (LocalS3Store store = LocalS3Store.persistent(dataPath)) {
      assertEquals(threads * rounds, store.store().openMap("test").size());
    }
  }

  @Test
  @Timeout(60)
  void aDataDirectoryOpensAgainAfterClosingItsStoreFailed(@TempDir Path dataPath) {
    LocalS3Store failing = LocalS3Store.persistent(dataPath, PersistencePolicy.FAST);
    failing.store().setAutoCommitDelay(0);
    failing.store().openMap("test").put("key", "value");
    failing.whenDurable(() -> {
      throw new StackOverflowError("thrown by a test");
    });
    assertThrows(StackOverflowError.class, failing::close);

    try (LocalS3Store reopened = LocalS3Store.persistent(dataPath)) {
      assertEquals("value", reopened.store().openMap("test").get("key"));
    }
  }

  /**
   * A store that was closed once too often is not the store of its directory anymore, and leaves alone the one that is.
   */
  @Test
  void closingAClosedStoreLeavesTheNextStoreOfItsDirectoryShared(@TempDir Path dataPath) {
    LocalS3Store closed = LocalS3Store.persistent(dataPath);
    closed.close();

    try (LocalS3Store next = LocalS3Store.persistent(dataPath)) {
      closed.close();
      try (LocalS3Store shared = LocalS3Store.persistent(dataPath)) {
        assertSame(next, shared);
      }
      assertFalse(next.store().isClosed());
    }
  }

  @Test
  void openingADataDirectoryForWritingWhileItIsOpenReadOnlyIsRejected(@TempDir Path dataPath) {
    // A store to read: readOnly() answers an in-memory one for a directory that holds no store yet.
    LocalS3Store.persistent(dataPath).close();

    try (LocalS3Store readOnly = LocalS3Store.readOnly(dataPath)) {
      assertTrue(readOnly.isReadOnly());

      IllegalStateException e = assertThrows(IllegalStateException.class,
          () -> LocalS3Store.persistent(dataPath));
      assertTrue(e.getMessage().contains(LocalS3Store.FILE_NAME), e.getMessage());

      // The rejected call took no hold of the store, so the read-only holder still closes it.
      assertFalse(readOnly.store().isClosed());
    }

    // Once the read-only holder has closed it, the directory opens for writing again.
    try (LocalS3Store writable = LocalS3Store.persistent(dataPath)) {
      assertFalse(writable.isReadOnly());
    }
  }

  @Test
  void openingADataDirectoryWithAnotherPersistencePolicyIsRejected(@TempDir Path dataPath) {
    try (LocalS3Store durable = LocalS3Store.persistent(dataPath, PersistencePolicy.DURABLE)) {
      assertTrue(durable.commitsEveryChange());

      IllegalStateException e = assertThrows(IllegalStateException.class,
          () -> LocalS3Store.persistent(dataPath, PersistencePolicy.FAST));
      assertTrue(e.getMessage().contains("DURABLE") && e.getMessage().contains("FAST"), e.getMessage());

      // The rejected call took no hold of the store, and the same policy still shares it.
      try (LocalS3Store shared = LocalS3Store.persistent(dataPath, PersistencePolicy.DURABLE)) {
        assertSame(durable, shared);
      }
      assertFalse(durable.store().isClosed());
    }

    try (LocalS3Store fast = LocalS3Store.persistent(dataPath, PersistencePolicy.FAST)) {
      assertFalse(fast.commitsEveryChange(), "The policy is free again once the store is closed.");
    }
  }

  /**
   * A reader of a data directory takes the store whatever policy it was opened with: the policy says when writes
   * reach the disk, which is nothing to a reader.
   */
  @Test
  void readingADataDirectoryIgnoresThePersistencePolicy(@TempDir Path dataPath) {
    try (LocalS3Store fast = LocalS3Store.persistent(dataPath, PersistencePolicy.FAST);
         LocalS3Store reader = LocalS3Store.readOnly(dataPath)) {
      assertSame(fast, reader);
    }
  }

  /**
   * A commit appends a chunk rather than replacing what it supersedes, so a store that is written a lot leaves a file
   * far larger than the data in it. Closing it compacts the file, small as it is, so a data directory rests at about
   * the size of what it holds.
   */
  @Test
  void compactsTheFileWhenTheLastHolderClosesIt(@TempDir Path dataPath) throws IOException {
    Path file = dataPath.resolve(LocalS3Store.FILE_NAME);
    long whileWriting;
    try (LocalS3Store store = LocalS3Store.persistent(dataPath)) {
      MVMap<String, String> map = store.store().openMap("objects/b");
      // One key, written again and again: every commit leaves a chunk, and only the last one holds live data.
      for (int i = 0; i < 2_000; i++) {
        map.put("the-key", "value-" + i);
        store.store().commit();
      }
      whileWriting = Files.size(file);
    }

    long atRest = Files.size(file);
    assertTrue(whileWriting > 8 * atRest,
        "The file was " + whileWriting + " bytes while writing and " + atRest + " at rest: it wasn't compacted.");

    // What it holds is still there.
    try (LocalS3Store reopened = LocalS3Store.persistent(dataPath)) {
      assertEquals("value-1999", reopened.store().openMap("objects/b").get("the-key"));
    }
  }

  /**
   * Closing a store rewrites none of a file that is mostly live metadata: a full rewrite costs that metadata, seconds for
   * a few hundred megabytes, on every shutdown, while reclaiming little. A rewrite writes a new file and renames it over
   * the old one, which gives it another file key.
   */
  @Test
  void closingAStoreWhoseFileIsMostlyLiveLeavesTheFileAsItIs(@TempDir Path dataPath) throws IOException {
    Path file = dataPath.resolve(LocalS3Store.FILE_NAME);
    Object fileKey;
    try (LocalS3Store store = LocalS3Store.persistent(dataPath)) {
      MVMap<String, String> map = store.store().openMap("objects/b");
      // Distinct keys, so that every chunk stays live.
      for (int i = 0; i < 2_000; i++) {
        map.put("key-" + i, "value-" + i);
      }
      store.store().commit();
      assertEquals(0, store.closeCompactionTime(), "Fill rate " + store.liveFillRate() + "%");
      fileKey = Files.readAttributes(file, BasicFileAttributes.class).fileKey();
    }
    assumeTrue(fileKey != null, "The file system has no file keys.");

    assertEquals(fileKey, Files.readAttributes(file, BasicFileAttributes.class).fileKey(), "The file was rewritten.");
    try (LocalS3Store reopened = LocalS3Store.persistent(dataPath)) {
      assertEquals("value-1999", reopened.store().openMap("objects/b").get("key-1999"));
    }
  }

  /**
   * Closing rewrites a file that is mostly superseded chunks, however small, unless the live metadata would take a
   * shutdown too long to rewrite; a store that can't be written isn't compacted.
   */
  @Test
  void onlyAWastefulFileOfBoundedLiveMetadataIsRewrittenOnClose(@TempDir Path dataPath) {
    try (LocalS3Store store = LocalS3Store.persistent(dataPath)) {
      MVMap<String, String> map = store.store().openMap("objects/b");
      for (int i = 0; i < 500; i++) {
        map.put("the-key", "value-" + i);
        store.store().commit();
      }
      assertTrue(store.store().getFileStore().size() < LocalS3Store.COMPACTION_MIN_FILE_SIZE);
      assertEquals(-1, store.closeCompactionTime(), "Fill rate " + store.liveFillRate() + "%");
    }
    try (LocalS3Store readOnly = LocalS3Store.readOnly(dataPath)) {
      assertEquals(0, readOnly.closeCompactionTime());
    }

    long megabyte = 1024 * 1024;
    assertEquals(-1, LocalS3Store.closeCompactionTime(49, 500 * megabyte), "245 MB of live metadata");
    assertEquals(0, LocalS3Store.closeCompactionTime(50, 8 * megabyte), "Half of the file is live");
    assertEquals(0, LocalS3Store.closeCompactionTime(40, 1024 * megabyte), "410 MB of live metadata");
  }

  /**
   * A service that runs for long, e.g. in an IDE, doesn't wait for its store to be closed to get back the room that
   * superseded chunks take.
   */
  @Test
  void compactsAWastefulFileWhileTheStoreIsOpen(@TempDir Path dataPath) throws IOException {
    Path file = dataPath.resolve(LocalS3Store.FILE_NAME);
    try (LocalS3Store store = LocalS3Store.persistent(dataPath)) {
      MVMap<String, String> map = store.store().openMap("objects/b");
      assertFalse(store.compactIfWasteful(), "A small file is left alone.");

      int retentionTime = store.store().getRetentionTime();
      for (int i = 0; i < 3_000; i++) {
        map.put("the-key", "value-" + i);
        store.store().commit();
      }
      long whileWriting = Files.size(file);
      assertTrue(whileWriting >= LocalS3Store.COMPACTION_MIN_FILE_SIZE, whileWriting + " bytes");

      assertTrue(store.compactIfWasteful());
      long compacted = Files.size(file);
      assertTrue(whileWriting > 8 * compacted,
          "The file was " + whileWriting + " bytes while writing and " + compacted + " once compacted.");
      assertEquals(retentionTime, store.store().getRetentionTime(), "Compacting keeps the retention time.");
      assertFalse(store.compactIfWasteful(), "A compacted file is left alone.");

      // The store is still written and read as before.
      map.put("the-key", "after");
      store.store().commit();
    }

    try (LocalS3Store reopened = LocalS3Store.persistent(dataPath)) {
      assertEquals("after", reopened.store().openMap("objects/b").get("the-key"));
    }
  }

  @Test
  void aStoreThatIsNotWrittenIsNotCompacted(@TempDir Path dataPath) {
    LocalS3Store.persistent(dataPath).close();
    try (LocalS3Store inMemory = LocalS3Store.inMemory(); LocalS3Store readOnly = LocalS3Store.readOnly(dataPath)) {
      assertFalse(inMemory.compactIfWasteful());
      assertFalse(readOnly.compactIfWasteful());
    }
  }

  @Test
  void aDataDirectoryWithoutAStoreIsReadAsAnEmptyInMemoryStore(@TempDir Path dataPath) {
    try (LocalS3Store readOnly = LocalS3Store.readOnly(dataPath);
         LocalS3Store another = LocalS3Store.readOnly(dataPath)) {
      // Nothing to share: each caller gets an in-memory store of its own, and neither locks the directory.
      assertNotSame(readOnly, another);
      assertFalse(readOnly.isReadOnly());
    }

    try (LocalS3Store writable = LocalS3Store.persistent(dataPath)) {
      assertFalse(writable.isReadOnly());
    }
  }

  /**
   * A FAST store leaves its changes to MVStore, so what follows a change, e.g. deleting the content it replaced, waits
   * until MVStore has written it; a DURABLE store committed it before, and runs it at once.
   */
  @Test
  void aFastStoreRunsWhatFollowsAChangeOnceTheChangeIsWritten(@TempDir Path dataPath) {
    AtomicInteger ran = new AtomicInteger();
    LocalS3Store fast = LocalS3Store.persistent(dataPath.resolve("fast"), PersistencePolicy.FAST);
    try {
      // Only the test commits, so that nothing is written behind its back.
      fast.store().setAutoCommitDelay(0);
      MVMap<String, String> map = fast.store().openMap("test");
      map.put("key", "v1");
      fast.whenDurable(ran::incrementAndGet);
      assertEquals(0, fast.runDurable());

      fast.flush();
      assertEquals(1, fast.runDurable());
      fast.whenDurable(ran::incrementAndGet);
      assertEquals(1, fast.runDurable(), "A change that wrote nothing has nothing to wait for.");

      map.put("key", "v2");
      fast.whenDurable(ran::incrementAndGet);
      assertEquals(0, fast.runDurable());
    } finally {
      fast.close();
    }
    assertEquals(3, ran.get(), "Closing the store writes every change, and runs what waits for one.");

    try (LocalS3Store durable = LocalS3Store.persistent(dataPath.resolve("durable"), PersistencePolicy.DURABLE)) {
      durable.store().openMap("test").put("key", "v1");
      durable.whenDurable(ran::incrementAndGet);
      assertEquals(4, ran.get());
    }
  }

}
