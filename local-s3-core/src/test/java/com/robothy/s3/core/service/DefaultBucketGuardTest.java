package com.robothy.s3.core.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.robothy.s3.core.event.S3Change;
import com.robothy.s3.core.event.S3ChangePublisher;
import com.robothy.s3.core.event.S3ChangeType;
import com.robothy.s3.core.exception.BucketNotExistException;
import com.robothy.s3.core.exception.ChangeNotDurableException;
import com.robothy.s3.core.service.locks.BucketLock;
import com.robothy.s3.core.storage.MetadataStore;
import com.robothy.s3.core.storage.Storage;
import com.robothy.s3.core.storage.TransactionalStorage;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;

class DefaultBucketGuardTest {

  private final RecordingStore store = new RecordingStore();

  private final TransactionalStorage storage = new TransactionalStorage(Storage.createInMemory());

  private final List<String> reloaded = new ArrayList<>();

  private final DefaultBucketGuard<String> guard = new DefaultBucketGuard<>(BucketLock.create(),
      bucketName -> "metadata of " + bucketName, store, storage, reloaded::add);

  /**
   * An exclusive operation waits for the operations of the buckets in progress, and the operations that start
   * meanwhile wait for it.
   */
  @Test
  void anExclusiveOperationWaitsForTheOperationsOfEveryBucket() throws Exception {
    ExecutorService executor = Executors.newFixedThreadPool(3);
    try {
      CountDownLatch reading = new CountDownLatch(1);
      CountDownLatch finishReading = new CountDownLatch(1);
      List<String> events = Collections.synchronizedList(new ArrayList<>());
      Future<?> read = executor.submit(() -> guard.read("a", () -> {
        reading.countDown();
        await(finishReading);
        events.add("read a");
        return null;
      }));
      assertTrue(reading.await(5, TimeUnit.SECONDS));

      CountDownLatch exclusiveRunning = new CountDownLatch(1);
      Future<?> exclusive = executor.submit(() -> guard.exclusive(() -> {
        exclusiveRunning.countDown();
        events.add("exclusive");
        return null;
      }));
      assertFalse(exclusiveRunning.await(200, TimeUnit.MILLISECONDS), "The exclusive operation waits for the read.");
      // A nested operation of the thread that is running doesn't wait for the waiting exclusive operation.
      assertEquals("nested", guard.read("b", () -> guard.write("c", () -> "nested")));

      finishReading.countDown();
      read.get(5, TimeUnit.SECONDS);
      exclusive.get(5, TimeUnit.SECONDS);
      assertEquals(List.of("read a", "exclusive"), events);
      assertEquals("after", executor.submit(() -> guard.write("b", () -> "after")).get(5, TimeUnit.SECONDS));
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  void anExclusiveOperationCantRunWithinAnOperationOfABucket() {
    assertThrows(IllegalStateException.class,
        () -> guard.read("bucket", () -> guard.exclusive(() -> "never")));
    assertEquals("exclusive", guard.exclusive(() -> "exclusive"));
  }


  @Test
  void persistsAChangedBucketOnce() {
    String result = guard.change("bucket", BucketGuard.Change.UPDATE,
        () -> guard.change("bucket", BucketGuard.Change.UPDATE, () -> "done"));

    assertEquals("done", result);
    assertEquals(List.of("store bucket", "sync"), store.operations,
        "A nested change of the same bucket is persisted once.");

    guard.change("bucket", BucketGuard.Change.DELETE, () -> null);
    assertEquals(List.of("store bucket", "sync", "delete bucket", "sync"), store.operations);
  }

  @Test
  void anUpdateThatFindsTheBucketDeletedPersistsNothing() {
    DefaultBucketGuard<String> deleted = new DefaultBucketGuard<>(BucketLock.create(), bucketName -> null, store,
        storage, reloaded::add);

    assertEquals("done", deleted.change("bucket", BucketGuard.Change.UPDATE, () -> "done"));
    assertEquals(List.of("sync"), store.operations);
    assertTrue(reloaded.isEmpty());
    assertThrows(NullPointerException.class, () -> deleted.change("bucket", BucketGuard.Change.CREATE, () -> null),
        "A created bucket exists.");
  }

  @Test
  void deletesObjectsOnlyOnceTheBucketIsPersisted() {
    Long id = storage.put("Hello".getBytes());
    guard.change("bucket", BucketGuard.Change.UPDATE, () -> {
      storage.delete(id);
      assertTrue(storage.isExist(id), "The deletion waits for the bucket to be persisted.");
      return null;
    });
    assertFalse(storage.isExist(id));
  }

  @Test
  void rollsBackAFailedChange() {
    Long kept = storage.put("Kept".getBytes());
    List<Long> written = new ArrayList<>();
    IllegalStateException thrown = assertThrows(IllegalStateException.class,
        () -> guard.change("bucket", BucketGuard.Change.UPDATE, () -> {
          written.add(storage.put("Written".getBytes()));
          storage.delete(kept);
          throw new IllegalStateException("broken");
        }));

    assertEquals("broken", thrown.getMessage());
    assertFalse(storage.isExist(written.get(0)), "The objects written by the failed change are deleted.");
    assertTrue(storage.isExist(kept), "The objects deleted by the failed change are kept.");
    assertEquals(List.of("bucket"), reloaded, "The in-memory metadata is restored from the store.");
    assertEquals(List.of(), store.operations);
  }

  /**
   * A rejected request is rejected before the service changes the metadata, so the metadata isn't reloaded.
   */
  @Test
  void keepsTheMetadataOfARejectedChange() {
    assertThrows(BucketNotExistException.class, () -> guard.change("bucket", BucketGuard.Change.UPDATE, () -> {
      throw new BucketNotExistException("bucket");
    }));
    assertEquals(List.of(), reloaded);
  }

  @Test
  void rollsBackAChangeWhosePersistenceFails() {
    store.failing = true;
    List<Long> written = new ArrayList<>();
    assertThrows(IllegalStateException.class, () -> guard.change("bucket", BucketGuard.Change.UPDATE,
        () -> written.add(storage.put("Written".getBytes()))));

    assertFalse(storage.isExist(written.get(0)));
    assertEquals(List.of("bucket"), reloaded);

    // The failed change doesn't count as an outer change of the next one, which persists the bucket again.
    store.failing = false;
    guard.change("bucket", BucketGuard.Change.UPDATE, () -> null);
    assertEquals(List.of("store bucket", "sync"), store.operations);
  }

  @Test
  void aWriterWaitsForTheReaders() throws Exception {
    BucketGuard lockOnly = BucketGuard.inMemory();
    CountDownLatch reading = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      Future<String> reader = executor.submit(() -> lockOnly.read("bucket", () -> {
        reading.countDown();
        await(release);
        return "read";
      }));
      assertTrue(reading.await(5, TimeUnit.SECONDS));
      assertEquals("nested read", lockOnly.read("bucket", () -> "nested read"), "Reads don't exclude each other.");

      Future<String> writer = executor.submit(() -> lockOnly.write("bucket", () -> "written"));
      assertThrows(TimeoutException.class, () -> writer.get(200, TimeUnit.MILLISECONDS));
      assertEquals("other bucket", lockOnly.write("another-bucket", () -> "other bucket"));

      release.countDown();
      assertEquals("read", reader.get(5, TimeUnit.SECONDS));
      assertEquals("written", writer.get(5, TimeUnit.SECONDS));
    } finally {
      release.countDown();
      executor.shutdownNow();
    }
  }

  @Test
  void aGuardWithoutAStoreOnlyLocks() {
    BucketGuard lockOnly = BucketGuard.inMemory();
    Object result = new Object();
    assertSame(result, lockOnly.change("bucket", BucketGuard.Change.CREATE, () -> result));
  }

  /**
   * A change is delivered once it is persisted and the lock of its bucket is released, so that a listener can change
   * the bucket again, even from another thread.
   */
  @Test
  void deliversAChangeOnceTheBucketIsPersistedAndUnlocked() throws Exception {
    List<String> delivered = new ArrayList<>();
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      guard.changePublisher().addListener(change -> {
        // The publisher logs what a listener throws, so the outcome is recorded rather than asserted here.
        Future<?> otherWriter = executor.submit(() -> guard.write("bucket", () -> null));
        try {
          otherWriter.get(5, TimeUnit.SECONDS);
          delivered.add(change.key() + " after " + store.operations + ", unlocked");
        } catch (Exception e) {
          delivered.add(change.key() + " while locked");
        }
      });

      guard.change("bucket", BucketGuard.Change.UPDATE, () -> {
        guard.changePublisher().publish(objectCreated("PutObject", "a.txt"));
        assertEquals(List.of(), delivered, "Nothing is delivered while the change runs.");
        return null;
      });

      assertEquals(List.of("a.txt after [store bucket, sync], unlocked"), delivered);
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  void dropsTheChangesOfAFailedChange() {
    List<S3Change> delivered = new ArrayList<>();
    guard.changePublisher().addListener(delivered::add);

    assertThrows(BucketNotExistException.class, () -> guard.change("bucket", BucketGuard.Change.UPDATE, () -> {
      guard.changePublisher().publish(objectCreated("PutObject", "rejected.txt"));
      throw new BucketNotExistException("bucket");
    }));
    store.failing = true;
    assertThrows(IllegalStateException.class, () -> guard.change("bucket", BucketGuard.Change.UPDATE, () -> {
      guard.changePublisher().publish(objectCreated("PutObject", "unpersisted.txt"));
      return null;
    }));

    assertEquals(List.of(), delivered);
  }

  /**
   * A change of another bucket nested in a change has been persisted on its own, so it is delivered even if the outer
   * change fails, but only once the outer change has released its lock.
   */
  @Test
  void deliversANestedChangeOfAnotherBucketThatSucceeded() {
    List<String> delivered = new ArrayList<>();
    guard.changePublisher().addListener(change -> delivered.add(change.bucketName()));

    assertThrows(IllegalStateException.class, () -> guard.change("outer", BucketGuard.Change.UPDATE, () -> {
      guard.change("inner", BucketGuard.Change.UPDATE, () -> {
        guard.changePublisher().publish(S3Change.bucketCreated("CreateBucket", "inner", null));
        return null;
      });
      assertEquals(List.of(), delivered);
      guard.changePublisher().publish(S3Change.bucketCreated("CreateBucket", "outer", null));
      throw new IllegalStateException("broken");
    }));

    assertEquals(List.of("inner"), delivered);
  }

  @Test
  void namesTheOutermostOperation() {
    List<String> delivered = new ArrayList<>();
    guard.changePublisher().addListener(change -> delivered.add(change.operation()));
    S3ChangePublisher publisher = guard.changePublisher();

    publisher.asOperation("DeleteObjects", () -> publisher.asOperation("DeleteObject",
        () -> guard.change("bucket", BucketGuard.Change.UPDATE, () -> {
          publisher.publish(objectCreated("DeleteObject", "a.txt"));
          return null;
        })));
    publisher.publish(objectCreated("PutObject", "b.txt"));

    assertEquals(List.of("DeleteObjects", "PutObject"), delivered, "Outside a change, a change is delivered at once.");
  }

  @Test
  void aFailingListenerDoesntFailTheChangeNorTheOtherListeners() {
    List<S3Change> delivered = new ArrayList<>();
    guard.changePublisher().addListener(change -> {
      throw new IllegalStateException("listener failed");
    });
    guard.changePublisher().addListener(delivered::add);

    assertEquals("done", guard.change("bucket", BucketGuard.Change.UPDATE, () -> {
      guard.changePublisher().publish(objectCreated("PutObject", "a.txt"));
      return "done";
    }));
    assertEquals(1, delivered.size());
  }

  /**
   * The listeners run on the executor of the publisher, which lets a slow listener run apart from the operation that
   * made the change.
   */
  @Test
  void theListenersRunOnTheExecutorOfThePublisher() throws Exception {
    ExecutorService listenerExecutor = Executors.newSingleThreadExecutor(
        runnable -> new Thread(runnable, "change-listener"));
    List<String> threads = Collections.synchronizedList(new ArrayList<>());
    CountDownLatch delivered = new CountDownLatch(2);
    guard.changePublisher().executor(listenerExecutor);
    guard.changePublisher().addListener(change -> {
      threads.add(Thread.currentThread().getName());
      delivered.countDown();
    });

    try {
      guard.change("bucket", BucketGuard.Change.UPDATE, () -> {
        guard.changePublisher().publish(objectCreated("PutObject", "a.txt"));
        guard.changePublisher().publish(objectCreated("PutObject", "b.txt"));
        return null;
      });

      assertTrue(delivered.await(5, TimeUnit.SECONDS));
      assertEquals(List.of("change-listener", "change-listener"), threads);
    } finally {
      listenerExecutor.shutdownNow();
    }
  }

  /**
   * The metadata is made durable once the write lock of the bucket is released, so that the concurrent writers of a
   * bucket share a commit, and before the content that the change deleted is deleted, so that durable metadata never
   * references deleted content.
   */
  @Test
  void syncsTheMetadataOutsideTheLockOfTheBucketAndBeforeDeletingContent() throws Exception {
    storage.put(1L, "content".getBytes());
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      List<Boolean> observed = new ArrayList<>();
      store.onSync = () -> {
        try {
          observed.add(executor.submit(() -> guard.write("bucket", () -> true)).get(5, TimeUnit.SECONDS));
        } catch (Exception e) {
          throw new AssertionError("The write lock of the bucket is still held.", e);
        }
        observed.add(storage.isExist(1L));
      };

      guard.change("bucket", BucketGuard.Change.UPDATE, () -> storage.delete(1L));

      assertEquals(List.of(true, true), observed, "The lock is released, and the content not deleted yet.");
      assertEquals(List.of("store bucket", "sync"), store.operations);
      assertFalse(storage.isExist(1L));
    } finally {
      executor.shutdownNow();
    }
  }

  /**
   * The S3 and the vector buckets of a service are guarded apart, and may share a name: a change of a bucket nested in a
   * change of the bucket of the same name of another guard persists its bucket itself.
   */
  @Test
  void aChangeOfAnotherGuardIsntRunWithinTheOuterChangeOfTheSameBucketName() {
    RecordingStore otherStore = new RecordingStore();
    DefaultBucketGuard<String> other = new DefaultBucketGuard<>(BucketLock.create(),
        bucketName -> "metadata of " + bucketName, otherStore, null, reloaded::add);

    guard.change("same", BucketGuard.Change.UPDATE,
        () -> other.change("same", BucketGuard.Change.UPDATE, () -> null));

    assertEquals(List.of("store same", "sync"), otherStore.operations);
    assertEquals(List.of("store same", "sync"), store.operations);
  }

  /**
   * A listener runs once the change has ended, so a change that it makes on the thread that delivers it is a change of
   * its own, delivered too, and named by its own operation.
   */
  @Test
  void aChangeMadeByAListenerIsAChangeOfItsOwn() {
    List<String> delivered = new ArrayList<>();
    S3ChangePublisher publisher = guard.changePublisher();
    publisher.addListener(change -> {
      delivered.add(change.operation() + " " + change.key());
      if ("a.txt".equals(change.key())) {
        guard.change("bucket", BucketGuard.Change.UPDATE, () -> {
          publisher.publish(objectCreated("PutObject", "b.txt"));
          return null;
        });
      }
    });

    guard.change("bucket", BucketGuard.Change.UPDATE, () -> {
      publisher.publish(objectCreated("CopyObject", "a.txt"));
      return null;
    });

    assertEquals(List.of("CopyObject a.txt", "PutObject b.txt"), delivered);
    assertEquals(List.of("store bucket", "sync", "store bucket", "sync"), store.operations);
  }

  @Test
  void aChangeNestedInAnotherOneIsSyncedByTheOuterOne() {
    guard.change("a", BucketGuard.Change.UPDATE,
        () -> guard.change("b", BucketGuard.Change.UPDATE, () -> null));

    assertEquals(List.of("store b", "store a", "sync"), store.operations);
  }

  /**
   * If the metadata can't be made durable, it isn't known whether it reached the disk, and the service serves it
   * either way: the content it references and the content it doesn't reference anymore are both kept, and the failure
   * tells the caller to keep what it stored for the change as well.
   */
  @Test
  void aFailedSyncKeepsTheContent() {
    storage.put(1L, "old".getBytes());
    IllegalStateException diskFull = new IllegalStateException("The disk is full.");
    store.onSync = () -> {
      throw diskFull;
    };

    ChangeNotDurableException thrown = assertThrows(ChangeNotDurableException.class,
        () -> guard.change("bucket", BucketGuard.Change.UPDATE, () -> {
          storage.put(2L, "new".getBytes());
          return storage.delete(1L);
        }));

    assertSame(diskFull, thrown.getCause());
    assertTrue(storage.isExist(1L));
    assertTrue(storage.isExist(2L));
    assertEquals(List.of(), reloaded, "The change is served, so the metadata isn't reloaded.");
    // The transaction was ended: the next change of the thread starts one of its own, and deletes what it deletes.
    store.onSync = () -> { };
    guard.change("bucket", BucketGuard.Change.UPDATE, () -> storage.delete(1L));
    assertFalse(storage.isExist(1L));
  }

  /**
   * Whatever fails the sync, an {@linkplain Error} too, and whether or not the guard has a storage, the caller is told
   * that the change wasn't undone.
   */
  @Test
  void anyFailureOfTheSyncIsReportedAsAChangeThatIsntDurable() {
    StackOverflowError error = new StackOverflowError();
    store.onSync = () -> {
      throw error;
    };
    assertSame(error, assertThrows(ChangeNotDurableException.class,
        () -> guard.change("bucket", BucketGuard.Change.UPDATE, () -> null)).getCause());

    RecordingStore otherStore = new RecordingStore();
    IllegalStateException diskFull = new IllegalStateException("The disk is full.");
    otherStore.onSync = () -> {
      throw diskFull;
    };
    DefaultBucketGuard<String> withoutStorage = new DefaultBucketGuard<>(BucketLock.create(),
        bucketName -> "metadata of " + bucketName, otherStore, null, reloaded::add);
    assertSame(diskFull, assertThrows(ChangeNotDurableException.class,
        () -> withoutStorage.change("bucket", BucketGuard.Change.UPDATE, () -> null)).getCause());
    assertEquals(List.of(), reloaded);
  }

  /**
   * A change that fails before its operation runs, e.g. while it is recorded, ends its transaction like any other
   * failed change: left on the thread, every later change of the thread would take it for the transaction of an outer
   * change, and neither sync the store nor delete what it deleted.
   */
  @Test
  void aChangeThatFailsBeforeItsOperationRunsEndsItsTransaction() {
    IllegalStateException recorded = new IllegalStateException("A change of bucket bucket is recorded already.");
    DefaultBucketGuard<String> unrecordable = new DefaultBucketGuard<>(BucketLock.create(),
        bucketName -> "metadata of " + bucketName, store, storage, reloaded::add, bucketName -> {
          throw recorded;
        });

    assertSame(recorded, assertThrows(IllegalStateException.class,
        () -> unrecordable.change("bucket", BucketGuard.Change.UPDATE, () -> {
          throw new AssertionError("The operation doesn't run.");
        })));

    Long id = storage.put("content".getBytes());
    guard.change("bucket", BucketGuard.Change.UPDATE, () -> storage.delete(id));
    assertFalse(storage.isExist(id), "The next change of the thread begins a transaction of its own, and commits it.");
    assertEquals(List.of("store bucket", "sync"), store.operations);
  }

  /**
   * A change that fails once its bucket is persisted ends its transaction too, but deletes nothing: the persisted
   * bucket may reference what the change wrote.
   */
  @Test
  void aChangeThatFailsOnceItsBucketIsPersistedEndsItsTransactionAndKeepsTheContent() {
    IllegalStateException broken = new IllegalStateException("broken");
    DefaultBucketGuard<String> unforgettable = new DefaultBucketGuard<>(BucketLock.create(),
        bucketName -> "metadata of " + bucketName, store, storage, reloaded::add,
        bucketName -> new ChangeUndo.Recording() {
          @Override
          public void undo() {
            throw new AssertionError("A persisted change isn't undone.");
          }

          @Override
          public void forget() {
            throw broken;
          }
        });
    Long kept = storage.put("old".getBytes());
    List<Long> written = new ArrayList<>();

    assertSame(broken, assertThrows(IllegalStateException.class,
        () -> unforgettable.change("bucket", BucketGuard.Change.UPDATE, () -> {
          written.add(storage.put("new".getBytes()));
          return storage.delete(kept);
        })));

    assertEquals(List.of("store bucket"), store.operations);
    assertEquals(List.of(), reloaded);
    assertTrue(storage.isExist(written.get(0)), "The persisted bucket may reference what the change wrote.");
    assertTrue(storage.isExist(kept), "Nothing is deleted.");
    assertTrue(storage.begin(), "The transaction of the change was ended.");
    storage.abandon();
  }

  private static S3Change objectCreated(String operation, String key) {
    return S3Change.objectVersion(S3ChangeType.OBJECT_CREATED, operation, "bucket", key, null, 0, "etag");
  }

  private static void await(CountDownLatch latch) {
    try {
      latch.await(5, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private static final class RecordingStore implements MetadataStore<String> {

    private final List<String> operations = new ArrayList<>();

    private final Map<String, String> stored = new ConcurrentHashMap<>();

    private boolean failing;

    private Runnable onSync = () -> { };

    @Override
    public String fetch(String bucketName) {
      return stored.get(bucketName);
    }

    @Override
    public boolean exists(String bucketName) {
      return stored.containsKey(bucketName);
    }

    @Override
    public String store(String bucketName, String metadata) {
      if (failing) {
        throw new IllegalStateException("The disk is full.");
      }
      operations.add("store " + bucketName);
      stored.put(bucketName, metadata);
      return bucketName;
    }

    @Override
    public void delete(String bucketName) {
      operations.add("delete " + bucketName);
      stored.remove(bucketName);
    }

    @Override
    public void sync() {
      operations.add("sync");
      onSync.run();
    }

    @Override
    public List<String> fetchAll() {
      return List.copyOf(stored.values());
    }
  }

}
