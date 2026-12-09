package com.robothy.s3.core.storage;

import com.robothy.s3.core.service.manager.LocalS3Manager;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CancellationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.h2.mvstore.MVMap;
import org.h2.mvstore.MVStore;

/**
 * Deletes the content files of a data directory that its metadata doesn't reference, and the temporary files that a
 * dead process left behind; see {@code docs/architecture.md#a-change} for when such files arise and when the sweep runs.
 *
 * <p>Why deleting is safe while the services use the directory: a file is deleted only if
 * <ul>
 *   <li>the snapshot of the metadata taken when the store was opened doesn't reference it. A change only references
 *   content it stores or content that was referenced already, so an unreferenced file never becomes referenced;</li>
 *   <li>and it was last modified {@value #MODIFIED_BEFORE_OPEN_MINUTES} minute before the store was opened, which
 *   tolerates coarse modification times and a clock set back. A renamed request body is touched for this reason, see
 *   {@linkplain LocalFileSystemStorage#put(Long, Path)}.</li>
 * </ul>
 * Temporary files ({@code .storage/.<id>.<uuid>.tmp}, {@code .storage/}{@value LocalS3Manager#REQUEST_BODY_DIRECTORY}
 * {@code /*.tmp}) are swept here rather than when a storage starts, because only here does no service of the JVM hold
 * the store, i.e. none can be writing them.
 *
 * <p>What isn't certain is kept: nothing is deleted if the metadata can't be read or holds no objects and no uploads,
 * e.g. a replaced store; or in a directory of a LocalS3 before 2.5, whose metadata isn't read; and files of the flat
 * layout are never considered.
 */
final class UnreferencedContentSweeper {

  private static final Logger log = LoggerFactory.getLogger(UnreferencedContentSweeper.class);

  /**
   * The directory of the content of a data directory; see
   * {@linkplain com.robothy.s3.core.service.manager.LocalS3Manager#STORAGE_DIRECTORY}.
   */
  static final String CONTENT_DIRECTORY = LocalS3Manager.STORAGE_DIRECTORY;

  static final long MODIFIED_BEFORE_OPEN_MINUTES = 1;

  static final String THREAD_NAME = "locals3-content-sweeper";

  private static final String LEGACY_BUCKET_METADATA_SUFFIX = ".bucket.meta";

  /**
   * What a sweep deleted.
   *
   * @param files the number of unreferenced content files deleted.
   * @param bytes the number of bytes of the content files deleted.
   * @param temporaryFiles the number of temporary files deleted, which the other counts leave out.
   */
  record Result(long files, long bytes, long temporaryFiles) {

    static final Result NONE = new Result(0, 0, 0);
  }

  private final MVStore store;

  private final MVStore.TxCounter snapshotUsage;

  private final List<MVMap<String, String>> snapshot;

  private final Path dataDirectory;

  private final Instant modifiedBefore;

  private final Thread thread;

  private volatile boolean cancelled;

  private volatile Result result = Result.NONE;

  private UnreferencedContentSweeper(MVStore store, Path dataDirectory, Instant openedAt) {
    this.store = store;
    this.dataDirectory = dataDirectory;
    this.modifiedBefore = openedAt.minus(Duration.ofMinutes(MODIFIED_BEFORE_OPEN_MINUTES));
    // Keeps the version of the snapshot, and the pages it reads, from being dropped while the sweep reads it.
    this.snapshotUsage = store.registerVersionUsage();
    try {
      this.snapshot = MVStoreBucketMetadataStore.contentReferencingMaps(store);
    } catch (RuntimeException e) {
      releaseVersionUsage(store, snapshotUsage);
      throw e;
    }
    this.thread = new Thread(this::run, THREAD_NAME);
    this.thread.setDaemon(true);
  }

  /**
   * Start a sweep of a data directory in the background. Takes the snapshot of the metadata that the sweep reads before
   * it returns, so the caller starts it before the store is changed. Never fails: a failure is logged, and leaves the
   * files that the sweep didn't get to.
   *
   * @param store the MVStore of the data directory, just opened for writing, which no service uses yet.
   * @param dataDirectory the data directory.
   * @param openedAt when the store was opened.
   * @return the sweep, which the owner of the store {@linkplain #cancel() cancels} before closing it; {@code null} if
   *     it couldn't be started.
   */
  static UnreferencedContentSweeper start(MVStore store, Path dataDirectory, Instant openedAt) {
    UnreferencedContentSweeper sweeper = null;
    try {
      sweeper = new UnreferencedContentSweeper(store, dataDirectory, openedAt);
      sweeper.thread.start();
      return sweeper;
    } catch (RuntimeException | OutOfMemoryError e) {
      if (sweeper != null) {
        releaseVersionUsage(sweeper.store, sweeper.snapshotUsage);
      }
      log.warn("Failed to start deleting the unreferenced content files of {}; they are kept.", dataDirectory, e);
      return null;
    }
  }

  /**
   * Stop the sweep, and wait for it to stop, so that the store can be closed and the directory isn't touched anymore.
   */
  void cancel() {
    cancelled = true;
    if (Thread.currentThread() == thread) {
      return;
    }
    boolean interrupted = false;
    while (thread.isAlive()) {
      try {
        thread.join();
      } catch (InterruptedException _) {
        interrupted = true;
      }
    }
    if (interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  /**
   * Wait for the sweep to end; for tests.
   *
   * @return what the sweep deleted.
   */
  Result await() throws InterruptedException {
    thread.join();
    return result;
  }

  private void run() {
    Path contentDirectory = dataDirectory.resolve(CONTENT_DIRECTORY);
    long start = System.nanoTime();
    try {
      if (!Files.isDirectory(contentDirectory)) {
        return;
      }
      long temporaryFiles = deleteTemporaryFiles(contentDirectory);
      if (temporaryFiles > 0) {
        result = new Result(0, 0, temporaryFiles);
        log.info("Deleted {} temporary files that a process which died left behind in {}.", temporaryFiles,
            contentDirectory);
      }
      if (hasLegacyBucketMetadata()) {
        log.warn("Kept the content files of {}: it holds bucket metadata of a LocalS3 before 2.5, which isn't read, so"
            + " the files it references can't be told apart from unreferenced ones.", dataDirectory);
        return;
      }
      long[] referenced = MVStoreBucketMetadataStore.referencedContentIds(snapshot, () -> cancelled);
      if (referenced.length == 0) {
        log.debug("Kept the content files of {}: its metadata references no content.", dataDirectory);
        return;
      }
      Result unreferenced = deleteUnreferenced(contentDirectory, referenced);
      result = new Result(unreferenced.files(), unreferenced.bytes(), temporaryFiles);
      if (result.files() > 0) {
        log.info("Deleted {} unreferenced content files ({} bytes) of {} in {} ms.", result.files(), result.bytes(),
            contentDirectory, (System.nanoTime() - start) / 1_000_000);
      }
    } catch (CancellationException _) {
      log.debug("Stopped deleting the unreferenced content files of {}.", contentDirectory);
    } catch (IOException | RuntimeException e) {
      if (!cancelled) {
        log.warn("Failed to delete the unreferenced content files of {}; they are kept.", contentDirectory, e);
      }
    } finally {
      releaseVersionUsage(store, snapshotUsage);
    }
  }

  /**
   * Release a usage of a version of a store, and drop the versions that nothing uses anymore.
   *
   * <p>Why under the lock of the store: {@linkplain MVStore#deregisterVersionUsage(MVStore.TxCounter)} drops them only
   * if it gets that lock at once, so released while a commit runs, they stay until a commit that changes something; a
   * store closed before such a commit fails the assertion that no old version is kept ({@code -ea}, on in tests).
   */
  static void releaseVersionUsage(MVStore store, MVStore.TxCounter usage) {
    boolean[] released = {false};
    try {
      if (!store.isClosed()) {
        store.executeFilestoreOperation(() -> {
          released[0] = true;
          store.deregisterVersionUsage(usage);
        });
      }
    } catch (RuntimeException e) {
      log.debug("Released a version of the store without its lock.", e);
    } finally {
      if (!released[0]) {
        store.deregisterVersionUsage(usage);
      }
    }
  }

  private boolean hasLegacyBucketMetadata() throws IOException {
    try (DirectoryStream<Path> legacy = Files.newDirectoryStream(dataDirectory,
        "*" + LEGACY_BUCKET_METADATA_SUFFIX)) {
      return legacy.iterator().hasNext();
    }
  }

  /**
   * Delete the temporary files of the writes of the storage in the content directory, and of the request bodies in its
   * {@value LocalS3Manager#REQUEST_BODY_DIRECTORY} directory, that were last modified before
   * {@linkplain #modifiedBefore}.
   *
   * @return the number of files deleted.
   */
  private long deleteTemporaryFiles(Path contentDirectory) throws IOException {
    long deleted = deleteTemporaryFiles(contentDirectory, ".*" + LocalFileSystemStorage.TEMP_FILE_SUFFIX);
    Path requestBodies = contentDirectory.resolve(LocalS3Manager.REQUEST_BODY_DIRECTORY);
    if (Files.isDirectory(requestBodies)) {
      deleted += deleteTemporaryFiles(requestBodies, "*" + LocalFileSystemStorage.TEMP_FILE_SUFFIX);
    }
    return deleted;
  }

  private long deleteTemporaryFiles(Path directory, String glob) throws IOException {
    long deleted = 0;
    try (DirectoryStream<Path> files = Files.newDirectoryStream(directory, glob)) {
      for (Path file : files) {
        if (cancelled) {
          throw new CancellationException();
        }
        if (Files.isRegularFile(file) && deleteIfModifiedBefore(file) >= 0) {
          deleted++;
        }
      }
    }
    return deleted;
  }

  /**
   * Walk the subdirectories {@code ab/cd/} of the content directory, and delete the files named by an ID that isn't
   * referenced.
   */
  private Result deleteUnreferenced(Path contentDirectory, long[] referenced) throws IOException {
    long files = 0;
    long bytes = 0;
    try (DirectoryStream<Path> firstLevel = Files.newDirectoryStream(contentDirectory,
        UnreferencedContentSweeper::isShardDirectory)) {
      for (Path first : firstLevel) {
        try (DirectoryStream<Path> secondLevel = Files.newDirectoryStream(first,
            UnreferencedContentSweeper::isShardDirectory)) {
          for (Path second : secondLevel) {
            try (DirectoryStream<Path> contents = Files.newDirectoryStream(second, ShardedFileLayout::isIdFile)) {
              for (Path file : contents) {
                if (cancelled) {
                  throw new CancellationException();
                }
                long id = Long.parseLong(file.getFileName().toString());
                if (Arrays.binarySearch(referenced, id) >= 0) {
                  continue;
                }
                long size = deleteIfModifiedBefore(file);
                if (size >= 0) {
                  files++;
                  bytes += size;
                }
              }
            }
          }
        }
      }
    }
    return new Result(files, bytes, 0);
  }

  /**
   * Delete a file if it was last modified before {@linkplain #modifiedBefore}, checked right before it is deleted.
   *
   * @return the size of the deleted file; {@code -1} if it was kept.
   */
  private long deleteIfModifiedBefore(Path file) {
    try {
      if (!Files.getLastModifiedTime(file).toInstant().isBefore(modifiedBefore)) {
        return -1;
      }
      long size = Files.size(file);
      return Files.deleteIfExists(file) ? size : -1;
    } catch (IOException e) {
      log.warn("Failed to delete the file {}, which nothing references.", file, e);
      return -1;
    }
  }

  /**
   * Whether a path is a subdirectory of the sharded layout, named by two lowercase hex digits; see
   * {@linkplain ShardedFileLayout#shardedPath(Path, long)}.
   */
  private static boolean isShardDirectory(Path path) {
    String name = path.getFileName().toString();
    return name.length() == 2 && isLowerHex(name.charAt(0)) && isLowerHex(name.charAt(1)) && Files.isDirectory(path);
  }

  private static boolean isLowerHex(char c) {
    return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
  }

}
