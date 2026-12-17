package com.robothy.s3.core.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.robothy.s3.core.TestFiles;
import com.robothy.s3.core.exception.ChangeNotDurableException;
import com.robothy.s3.core.model.internal.BucketMetadata;
import com.robothy.s3.core.model.internal.LocalS3Metadata;
import com.robothy.s3.core.model.request.CompleteMultipartUploadPartOption;
import com.robothy.s3.core.model.request.CopyObjectOptions;
import com.robothy.s3.core.model.request.CreateMultipartUploadOptions;
import com.robothy.s3.core.model.request.GetObjectOptions;
import com.robothy.s3.core.model.request.PutObjectAnnotationOptions;
import com.robothy.s3.core.model.request.PutObjectOptions;
import com.robothy.s3.core.model.request.UploadPartOptions;
import com.robothy.s3.core.service.loader.FileSystemS3MetadataLoader;
import com.robothy.s3.core.service.locks.BucketLock;
import com.robothy.s3.core.service.manager.LocalS3Manager;
import com.robothy.s3.core.storage.LocalS3Store;
import com.robothy.s3.core.storage.MVStoreBucketMetadataStore;
import com.robothy.s3.core.storage.MetadataStore;
import com.robothy.s3.core.storage.PersistencePolicy;
import com.robothy.s3.core.storage.Storage;
import com.robothy.s3.core.storage.TransactionalStorage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A change whose commit fails is served, and may be on the disk: the content that the operation stored before it took
 * the lock of the bucket is kept, both for the service that keeps running and for the one that opens the data
 * directory next. The store fails its commit without writing anything, and the store writes the change when it is
 * closed, as if the commit had reached the disk after all.
 */
class FailedSyncKeepsStoredContentTest {

  private static final String BUCKET = "my-bucket";

  private Path dataPath;

  private LocalS3Store localS3Store;

  private FailingSyncStore metaStore;

  private ObjectService objects;

  private LocalS3Manager restarted;

  @BeforeEach
  void setUp() throws IOException {
    dataPath = Files.createTempDirectory("local-s3");
    // Like FileSystemLocalS3Manager, with a metadata store whose commit can be made to fail.
    localS3Store = LocalS3Store.persistent(dataPath, PersistencePolicy.DURABLE);
    metaStore = new FailingSyncStore(MVStoreBucketMetadataStore.create(localS3Store));
    LocalS3Metadata s3Metadata = FileSystemS3MetadataLoader.create().load(metaStore);
    TransactionalStorage storage = new TransactionalStorage(
        Storage.createPersistent(dataPath.resolve(LocalS3Manager.STORAGE_DIRECTORY)));
    DefaultBucketGuard<BucketMetadata> guard = new DefaultBucketGuard<>(BucketLock.create(),
        bucketName -> s3Metadata.getBucketMetadata(bucketName).orElse(null), metaStore, storage,
        bucketName -> s3Metadata.getBucketMetadataMap().put(bucketName, metaStore.fetch(bucketName)));
    DefaultBucketService.create(s3Metadata, storage, guard).createBucket(BUCKET);
    objects = DefaultObjectService.create(s3Metadata, storage, guard);
  }

  @AfterEach
  void tearDown() throws IOException {
    if (restarted != null) {
      restarted.close();
    } else {
      localS3Store.close();
    }
    TestFiles.deleteDirectory(dataPath);
  }

  @Test
  void putObject() {
    metaStore.failNextSync();
    assertThrows(ChangeNotDurableException.class, () -> put(objects, "a.txt", "content"));

    assertEquals("content", get(objects, "a.txt"));
    assertEquals("content", get(restart(), "a.txt"));
  }

  @Test
  void appendObject() {
    put(objects, "a.txt", "Hello");
    metaStore.failNextSync();
    assertThrows(ChangeNotDurableException.class, () -> objects.putObject(BUCKET, "a.txt", PutObjectOptions.builder()
        .content(stream(", world")).writeOffsetBytes(5L).build()));

    assertEquals("Hello, world", get(objects, "a.txt"));
    assertEquals("Hello, world", get(restart(), "a.txt"));
  }

  /**
   * The part is completed by the service that failed to commit it, and by the one that opens the data directory next.
   */
  @Test
  void uploadPart() {
    String keptUpload = objects.createMultipartUpload(BUCKET, "kept.txt", CreateMultipartUploadOptions.builder().build());
    String completedUpload = objects.createMultipartUpload(BUCKET, "completed.txt",
        CreateMultipartUploadOptions.builder().build());
    metaStore.failNextSync();
    assertThrows(ChangeNotDurableException.class, () -> uploadPart(keptUpload, "kept.txt", "kept part"));
    metaStore.failNextSync();
    assertThrows(ChangeNotDurableException.class, () -> uploadPart(completedUpload, "completed.txt", "completed part"));

    objects.completeMultipartUpload(BUCKET, "completed.txt", completedUpload,
        List.of(CompleteMultipartUploadPartOption.builder().partNumber(1).build()));
    assertEquals("completed part", get(objects, "completed.txt"));

    ObjectService restartedObjects = restart();
    assertEquals("completed part", get(restartedObjects, "completed.txt"));
    restartedObjects.completeMultipartUpload(BUCKET, "kept.txt", keptUpload,
        List.of(CompleteMultipartUploadPartOption.builder().partNumber(1).build()));
    assertEquals("kept part", get(restartedObjects, "kept.txt"));
  }

  @Test
  void putObjectAnnotation() {
    put(objects, "a.txt", "content");
    metaStore.failNextSync();
    assertThrows(ChangeNotDurableException.class, () -> objects.putObjectAnnotation(BUCKET, "a.txt", annotation("v")));

    assertEquals("v", annotationPayload(objects, "a.txt"));
    assertEquals("v", annotationPayload(restart(), "a.txt"));
  }

  /**
   * A copy stores the content and the payloads of the annotations of the source again, which the copy references.
   */
  @Test
  void copyObject() {
    put(objects, "src.txt", "content");
    objects.putObjectAnnotation(BUCKET, "src.txt", annotation("v"));
    metaStore.failNextSync();
    assertThrows(ChangeNotDurableException.class, () -> objects.copyObject(BUCKET, "copy.txt",
        CopyObjectOptions.builder().sourceBucket(BUCKET).sourceKey("src.txt").build()));
    objects.deleteObject(BUCKET, "src.txt");

    assertEquals("content", get(objects, "copy.txt"));
    assertEquals("v", annotationPayload(objects, "copy.txt"));
    ObjectService restartedObjects = restart();
    assertEquals("content", get(restartedObjects, "copy.txt"));
    assertEquals("v", annotationPayload(restartedObjects, "copy.txt"));
  }

  /**
   * Close the store, which writes what the failed commits left, and open the data directory again.
   */
  private ObjectService restart() {
    localS3Store.close();
    restarted = LocalS3Manager.createFileSystemS3Manager(dataPath);
    return restarted.objectService();
  }

  private void uploadPart(String uploadId, String key, String data) {
    byte[] bytes = data.getBytes(StandardCharsets.UTF_8);
    objects.uploadPart(BUCKET, key, uploadId, 1, UploadPartOptions.builder()
        .contentLength(bytes.length).data(new ByteArrayInputStream(bytes)).build());
  }

  private static void put(ObjectService objectService, String key, String content) {
    byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
    objectService.putObject(BUCKET, key, PutObjectOptions.builder()
        .content(new ByteArrayInputStream(bytes)).contentType("text/plain").size((long) bytes.length).build());
  }

  private static String get(ObjectService objectService, String key) {
    try (InputStream content = objectService.getObject(BUCKET, key, GetObjectOptions.builder().build()).getContent()) {
      return new String(content.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static InputStream stream(String content) {
    return new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8));
  }

  private static PutObjectAnnotationOptions annotation(String payload) {
    return PutObjectAnnotationOptions.builder().name("n").payload(payload.getBytes(StandardCharsets.UTF_8)).build();
  }

  private static String annotationPayload(ObjectService objectService, String key) {
    return new String(objectService.getObjectAnnotation(BUCKET, key, null, "n").getPayload(), StandardCharsets.UTF_8);
  }

  /**
   * Fails the next commit without committing, e.g. like a full disk.
   */
  private static final class FailingSyncStore implements MetadataStore<BucketMetadata> {

    private final MetadataStore<BucketMetadata> delegate;

    private boolean failNextSync;

    private FailingSyncStore(MetadataStore<BucketMetadata> delegate) {
      this.delegate = delegate;
    }

    void failNextSync() {
      failNextSync = true;
    }

    @Override
    public BucketMetadata fetch(String name) {
      return delegate.fetch(name);
    }

    @Override
    public String store(String name, BucketMetadata metadataObject) {
      return delegate.store(name, metadataObject);
    }

    @Override
    public boolean exists(String name) {
      return delegate.exists(name);
    }

    @Override
    public void delete(String name) {
      delegate.delete(name);
    }

    @Override
    public void sync() {
      if (failNextSync) {
        failNextSync = false;
        throw new IllegalStateException("The disk is full.");
      }
      delegate.sync();
    }

    @Override
    public void whenDurable(Runnable action) {
      delegate.whenDurable(action);
    }

    @Override
    public List<BucketMetadata> fetchAll() {
      return delegate.fetchAll();
    }

  }

}
