package com.robothy.s3.core.service;

import com.robothy.s3.core.event.S3ChangePublisher;
import com.robothy.s3.core.exception.ChangeNotDurableException;
import com.robothy.s3.core.exception.LocalS3Exception;
import com.robothy.s3.core.exception.vectors.LocalS3VectorException;
import com.robothy.s3.core.model.internal.BucketChangeScope;
import com.robothy.s3.core.service.locks.BucketLock;
import com.robothy.s3.core.service.locks.ServiceLock;
import com.robothy.s3.core.storage.MetadataStore;
import com.robothy.s3.core.storage.StorageTransactions;
import java.util.Objects;
import java.util.concurrent.locks.Lock;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The {@linkplain BucketGuard} of the services of a LocalS3 service: locks the buckets with a {@linkplain BucketLock},
 * and, if the service persists its buckets, persists a changed bucket to its metadata store within a transaction of
 * its storage.
 *
 * @param <M> the type of the metadata of a bucket, e.g. the metadata of an S3 bucket or of a vector bucket.
 */
public final class DefaultBucketGuard<M> implements BucketGuard {

  private final BucketLock bucketLock;

  private final Function<String, M> bucketMetadataLoader;

  private final MetadataStore<M> bucketMetaStore;

  private final StorageTransactions storage;

  private final Consumer<String> bucketMetadataReloader;

  private final ChangeUndo changeUndo;

  /**
   * Held shared by every operation of a bucket, around the lock of the bucket, and exclusively by an
   * {@linkplain #exclusive} operation.
   */
  private final ServiceLock serviceLock = new ServiceLock();

  private final S3ChangePublisher changePublisher = new S3ChangePublisher();

  /**
   * Create a guard.
   *
   * @param bucketLock the bucket locks, shared by all services of the same LocalS3 service.
   * @param bucketMetadataLoader loads the in-memory metadata of a bucket, or {@code null} if the bucket doesn't exist;
   *     {@code null} if nothing is persisted.
   * @param bucketMetaStore persists bucket metadata; {@code null} to not persist.
   * @param storage the storage of the service, whose deletions wait for the bucket to be persisted; {@code null} if
   *     data is deleted immediately.
   * @param bucketMetadataReloader replaces the in-memory metadata of a bucket with the persisted one;
   *     {@code null} to keep the in-memory metadata when an operation fails.
   */
  public DefaultBucketGuard(BucketLock bucketLock, Function<String, M> bucketMetadataLoader,
                            MetadataStore<M> bucketMetaStore, StorageTransactions storage,
                            Consumer<String> bucketMetadataReloader) {
    this(bucketLock, bucketMetadataLoader, bucketMetaStore, storage, bucketMetadataReloader, null);
  }

  /**
   * Create a guard that undoes a failed change in memory.
   *
   * @param bucketLock the bucket locks, shared by all services of the same LocalS3 service.
   * @param bucketMetadataLoader loads the in-memory metadata of a bucket, or {@code null} if the bucket doesn't exist;
   *     {@code null} if nothing is persisted.
   * @param bucketMetaStore persists bucket metadata; {@code null} to not persist.
   * @param storage the storage of the service, whose deletions wait for the bucket to be persisted; {@code null} if
   *     data is deleted immediately.
   * @param bucketMetadataReloader replaces the in-memory metadata of a bucket with the persisted one;
   *     {@code null} to keep the in-memory metadata when an operation fails.
   * @param changeUndo undoes a failed change of a persisted bucket, whatever failed it; {@code null} for none.
   */
  public DefaultBucketGuard(BucketLock bucketLock, Function<String, M> bucketMetadataLoader,
                            MetadataStore<M> bucketMetaStore, StorageTransactions storage,
                            Consumer<String> bucketMetadataReloader, ChangeUndo changeUndo) {
    this.bucketLock = Objects.requireNonNull(bucketLock);
    if (bucketMetaStore != null && bucketMetadataLoader == null) {
      throw new IllegalArgumentException("A guard that persists buckets needs to load their metadata.");
    }
    this.bucketMetadataLoader = bucketMetadataLoader;
    this.bucketMetaStore = bucketMetaStore;
    this.storage = storage;
    this.bucketMetadataReloader = bucketMetadataReloader;
    this.changeUndo = changeUndo;
  }

  @Override
  public <T> T read(String bucketName, Supplier<T> operation) {
    return locked(bucketLock.readLock(bucketName), operation);
  }

  @Override
  public <T> T write(String bucketName, Supplier<T> operation) {
    return locked(bucketLock.writeLock(bucketName), operation);
  }

  @Override
  public <T> T change(String bucketName, Change change, Supplier<T> operation) {
    if (BucketChangeScope.isChanging(this, bucketName)) {
      // The outer change holds the write lock, and persists the bucket once it is done.
      return operation.get();
    }
    // The changes that the operation publishes are delivered once the write lock is released, and the change is
    // durable: outside the service lock, so that a listener may run an exclusive operation. The transaction is begun
    // and committed within it, so an exclusive operation that replaces the storage, e.g. a reset, can't come between.
    return changePublisher.withinChange(() -> serviceLock.shared(() -> {
      if (Objects.isNull(bucketMetaStore)) {
        return write(bucketName, () -> changing(bucketName, operation));
      }
      Transaction transaction = storage != null && storage.begin() ? new Transaction() : null;
      try {
        T result = write(bucketName,
            () -> changing(bucketName, () -> invokeAndPersist(bucketName, change, operation, transaction)));
        sync(bucketName, transaction);
        return result;
      } finally {
        if (transaction != null) {
          transaction.abandonIfOpen();
        }
      }
    }));
  }

  private <T> T changing(String bucketName, Supplier<T> operation) {
    // Within the scope, a change nested in this one runs within it, and the metadata of the bucket records the objects
    // it hands out as changed, so that the store only writes those. It spans the persistence too, which drains what the
    // operation recorded.
    return BucketChangeScope.change(this, bucketName, operation);
  }

  /**
   * Make the persisted change durable, then delete the data that the change deleted, so that the durable metadata
   * never references deleted data. A store that commits in the background deletes it once it has committed the
   * change, which may be after the request is answered.
   *
   * <p>It runs once the write lock of the bucket is released, so that the concurrent writers of a bucket share a
   * commit of the metadata store rather than commit one after the other: the lock serializes the changes of a
   * bucket, which would otherwise append a chunk each. The change is visible to other requests from the moment the
   * lock is released, and is made durable before its own request is answered.
   *
   * @param bucketName the bucket that the change changed.
   * @param transaction the transaction of the storage that the change began; {@code null} if there is no storage, or
   *     if a change that this one is nested in began it, which then syncs the store and ends the transaction.
   * @throws ChangeNotDurableException if the store fails to make the change durable.
   */
  private void sync(String bucketName, Transaction transaction) {
    if (storage != null && transaction == null) {
      return;
    }
    try {
      bucketMetaStore.sync();
    } catch (RuntimeException | Error e) {
      if (transaction != null) {
        // The metadata may or may not have reached the disk, and is what the service serves either way: keep both the
        // data it references and the data it no longer does.
        transaction.abandon();
      }
      // An Error too: the caller tells this failure from one that undid the change by its type, so that it keeps the
      // content it stored for the change, e.g. the body of a PutObject.
      throw new ChangeNotDurableException(bucketName, e);
    }
    if (transaction != null) {
      bucketMetaStore.whenDurable(transaction.commitLater());
    }
  }

  @Override
  public S3ChangePublisher changePublisher() {
    return changePublisher;
  }

  @Override
  public <T> T exclusive(Supplier<T> operation) {
    return serviceLock.exclusive(operation);
  }

  private <T> T locked(Lock lock, Supplier<T> operation) {
    return serviceLock.shared(() -> {
      lock.lock();
      try {
        return operation.get();
      } finally {
        lock.unlock();
      }
    });
  }

  /**
   * Run an operation that changes a bucket and persist the bucket. Objects that the operation deletes are only deleted
   * after the metadata is persisted and made durable, see {@linkplain #sync(String, Transaction)}. If the operation or
   * the persistence fails, the objects written by the operation are deleted.
   *
   * <p>A {@linkplain LocalS3Exception} or a {@linkplain LocalS3VectorException} thrown by the operation rejects the
   * request, which services do before they change the metadata, so the in-memory metadata is kept. After any other
   * failure, or if the persistence fails, the in-memory metadata of the bucket is reloaded from the store, dropping the
   * changes that were made in memory only. A {@linkplain ChangeUndo} undoes every failed change: recording costs it
   * little more than the change, so it doesn't trust the services to reject before they change anything.
   */
  private <T> T invokeAndPersist(String bucketName, Change change, Supplier<T> operation, Transaction transaction) {
    ChangeUndo.Recording recording = null;
    T result;
    try {
      if (Objects.nonNull(changeUndo)) {
        recording = changeUndo.record(bucketName);
      }
      result = operation.get();
    } catch (RuntimeException | Error e) {
      rollback(transaction, bucketName, e, !isRejection(e), recording);
      throw e;
    }

    try {
      persistBucket(bucketName, change);
    } catch (RuntimeException | Error e) {
      rollback(transaction, bucketName, e, true, recording);
      throw e;
    }
    if (Objects.nonNull(recording)) {
      recording.forget();
    }
    return result;
  }

  private static boolean isRejection(Throwable e) {
    return e instanceof LocalS3Exception || e instanceof LocalS3VectorException;
  }

  private void persistBucket(String bucketName, Change change) {
    switch (change) {
      case CREATE -> bucketMetaStore.store(bucketName, Objects.requireNonNull(bucketMetadataLoader.apply(bucketName),
          () -> "Bucket " + bucketName + " wasn't created."));
      case UPDATE -> {
        // An update may find the bucket deleted while it didn't hold the lock, e.g. a later batch of a lifecycle run,
        // and change nothing: the deletion persisted the bucket already.
        M bucketMetadata = bucketMetadataLoader.apply(bucketName);
        if (Objects.nonNull(bucketMetadata)) {
          bucketMetaStore.store(bucketName, bucketMetadata);
        }
      }
      case DELETE -> bucketMetaStore.delete(bucketName);
    }
  }

  private void rollback(Transaction transaction, String bucketName, Throwable cause, boolean reloadMetadata,
                        ChangeUndo.Recording recording) {
    if (transaction != null) {
      transaction.rollback();
    }
    if (Objects.nonNull(recording)) {
      try {
        recording.undo();
      } catch (RuntimeException e) {
        cause.addSuppressed(e);
      }
    }
    if (reloadMetadata && Objects.nonNull(bucketMetadataReloader) && Objects.nonNull(bucketName)) {
      try {
        bucketMetadataReloader.accept(bucketName);
      } catch (RuntimeException e) {
        cause.addSuppressed(e);
      }
    }
  }

  /**
   * The transaction of the storage that a change began, which the change ends once, however it fails: left on the
   * thread, every later change of the thread would take it for the transaction of an outer change, and neither sync
   * the store nor delete what it deleted.
   */
  private final class Transaction {

    private boolean open = true;

    void rollback() {
      open = false;
      storage.rollback();
    }

    void abandon() {
      open = false;
      storage.abandon();
    }

    Runnable commitLater() {
      open = false;
      return storage.commitLater();
    }

    /**
     * End the transaction if a failure that the change doesn't handle left it open, e.g. one of releasing a lock.
     * Abandoned rather than rolled back: the failure may come once the bucket is persisted, referencing what the change
     * wrote.
     */
    void abandonIfOpen() {
      if (open) {
        abandon();
      }
    }

  }

}
