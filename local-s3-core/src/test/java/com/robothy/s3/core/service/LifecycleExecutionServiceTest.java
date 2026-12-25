package com.robothy.s3.core.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import com.robothy.s3.core.event.S3ChangeListener;
import com.robothy.s3.core.event.S3ChangePublisher;
import com.robothy.s3.core.model.BucketLifecycleConfiguration;
import com.robothy.s3.core.model.answers.LifecycleActionAns;
import com.robothy.s3.core.model.internal.BucketMetadata;
import com.robothy.s3.core.model.internal.LocalS3Metadata;
import com.robothy.s3.core.model.request.CreateMultipartUploadOptions;
import com.robothy.s3.core.model.request.GetObjectOptions;
import com.robothy.s3.core.model.request.PutObjectOptions;
import com.robothy.s3.core.service.manager.LocalS3Manager;
import com.robothy.s3.core.storage.Storage;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A run on a bucket with more keys than a batch holds the write lock of the bucket once per batch.
 */
class LifecycleExecutionServiceTest {

  private static final String BUCKET = "bucket";

  private static final String CONFIGURATION = """
      <LifecycleConfiguration>
        <Rule><ID>expire</ID><Status>Enabled</Status><Filter><Prefix>tmp/</Prefix></Filter>
          <Expiration><Days>1</Days></Expiration>
          <AbortIncompleteMultipartUpload><DaysAfterInitiation>1</DaysAfterInitiation></AbortIncompleteMultipartUpload>
        </Rule>
      </LifecycleConfiguration>
      """;

  private static final int EXPIRING = LifecycleExecutionService.LIFECYCLE_BATCH_SIZE * 2 + 500;

  private LocalS3Metadata metadata;

  private CountingBucketGuard guard;

  private BucketService bucketService;

  private ObjectService objectService;

  @BeforeEach
  void setUp() {
    metadata = new LocalS3Metadata();
    guard = new CountingBucketGuard();
    Storage storage = Storage.createInMemory();
    bucketService = DefaultBucketService.create(metadata, storage, guard);
    objectService = DefaultObjectService.create(metadata, storage, guard);
    bucketService.createBucket(BUCKET);
    for (int i = 0; i < EXPIRING; i++) {
      put("tmp/" + i);
    }
    put("keep");
    objectService.createMultipartUpload(BUCKET, "tmp/upload", CreateMultipartUploadOptions.builder().build());
    bucketService.putBucketLifecycleConfiguration(BUCKET, CONFIGURATION, null);
  }

  @Test
  void appliesTheRulesInBatches() {
    guard.changes = 0;
    List<LifecycleActionAns> actions = objectService.applyLifecycle(BUCKET, Instant.now().plus(Duration.ofDays(3)));

    // tmp/0 ... tmp/2499 and keep: three batches, the last one also aborts the upload.
    assertEquals(3, guard.changes);
    assertEquals(EXPIRING, actions.stream().filter(a -> a.type() == LifecycleActionAns.Type.OBJECT_EXPIRED).count());
    assertEquals(List.of("tmp/upload"), actions.stream()
        .filter(a -> a.type() == LifecycleActionAns.Type.MULTIPART_UPLOAD_ABORTED).map(LifecycleActionAns::key).toList());
    assertEquals(List.of("keep"), List.copyOf(bucket().getObjectMap().keySet()));
    assertTrue(bucket().getUploads().isEmpty());
  }

  @Test
  void stopsOnceTheConfigurationIsDeletedBetweenBatches() {
    guard.afterChange = () -> bucketService.deleteBucketLifecycle(BUCKET);
    List<LifecycleActionAns> actions = objectService.applyLifecycle(BUCKET, Instant.now().plus(Duration.ofDays(3)));

    // The first batch is keep, which no rule selects, and the first expiring keys.
    int expired = LifecycleExecutionService.LIFECYCLE_BATCH_SIZE - 1;
    assertEquals(expired, actions.size());
    assertTrue(actions.stream().allMatch(a -> a.type() == LifecycleActionAns.Type.OBJECT_EXPIRED));
    assertEquals(EXPIRING - expired + 1, bucket().getObjectMap().size());
    assertFalse(bucket().getUploads().isEmpty());
  }

  /**
   * The guard of a manager persists the bucket after each batch, which the in-memory guard of the other tests doesn't.
   */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void stopsOnceTheBucketIsDeletedBetweenBatches(boolean persistent, @TempDir Path dataPath) {
    LocalS3Manager manager = persistent
        ? LocalS3Manager.createFileSystemS3Manager(dataPath)
        : LocalS3Manager.createInMemoryS3Manager();
    try {
      BucketService buckets = manager.bucketService();
      ObjectService objects = manager.objectService();
      buckets.createBucket(BUCKET);
      // A full first batch, which empties the bucket, so that the bucket can be deleted before the next one.
      for (int i = 0; i < LifecycleExecutionService.LIFECYCLE_BATCH_SIZE; i++) {
        byte[] content = {1};
        objects.putObject(BUCKET, "tmp/" + i, PutObjectOptions.builder()
            .content(new ByteArrayInputStream(content)).size(content.length).build());
      }
      buckets.putBucketLifecycleConfiguration(BUCKET, CONFIGURATION, null);
      AtomicBoolean deleted = new AtomicBoolean();
      S3ChangeListener deleteBucket = change -> {
        if (deleted.compareAndSet(false, true)) {
          buckets.deleteBucket(BUCKET);
        }
      };
      manager.addChangeListener(deleteBucket);

      List<LifecycleActionAns> actions = objects.applyLifecycle(BUCKET, Instant.now().plus(Duration.ofDays(3)));

      assertTrue(deleted.get());
      assertEquals(LifecycleExecutionService.LIFECYCLE_BATCH_SIZE, actions.size());
      assertTrue(manager.bucketService().listBuckets().isEmpty());
    } finally {
      manager.close();
    }
  }

  @Test
  void aStoredTagFilterDoesNotRemoveExpiredDeleteMarkers() {
    bucketService.setVersioningEnabled(BUCKET, true);
    objectService.deleteObject(BUCKET, "gone");
    // Put is refused now, but a configuration stored before that may still have the combination.
    bucket().setLifecycle(new BucketLifecycleConfiguration("""
        <LifecycleConfiguration>
          <Rule><ID>tagged</ID><Status>Enabled</Status><Filter><Tag><Key>k</Key><Value>v</Value></Tag></Filter>
            <Expiration><ExpiredObjectDeleteMarker>true</ExpiredObjectDeleteMarker></Expiration>
          </Rule>
        </LifecycleConfiguration>
        """, "all_storage_classes_128K"));

    objectService.applyLifecycle(BUCKET, Instant.now().plus(Duration.ofDays(3)));
    assertTrue(bucket().getObjectMap().containsKey("gone"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"<Days>2</Days>", "<Date>2100-01-01T00:00:00Z</Date>"})
  void anExpirationRuleRemovesADeleteMarkerThatIsLeftAloneOnceItIsDue(String expiration) {
    deleteInVersionedBucket(expiration, "<Prefix></Prefix>");
    Instant notDue = Instant.now().plus(Duration.ofDays(1));
    Instant due = expiration.contains("Days") ? Instant.now().plus(Duration.ofDays(3))
        : Instant.parse("2100-01-01T00:00:00Z");

    objectService.applyLifecycle(BUCKET, notDue);
    assertTrue(bucket().getObjectMap().containsKey("gone"));

    String marker = bucket().getObjectMetadata("gone").orElseThrow().getLatestVersion();
    List<LifecycleActionAns> actions = objectService.applyLifecycle(BUCKET, due);
    assertTrue(actions.contains(new LifecycleActionAns(BUCKET, "expire",
        LifecycleActionAns.Type.EXPIRED_DELETE_MARKER_REMOVED, "gone", marker, null)));
    assertFalse(bucket().getObjectMap().containsKey("gone"));
    // The marker of a key that still has a version is what hides the version.
    assertTrue(bucket().getObjectMetadata("hidden").orElseThrow().getLatest().isDeleted());
  }

  /** A delete marker has no tags and no size. */
  @ParameterizedTest
  @ValueSource(strings = {"<Tag><Key>k</Key><Value>v</Value></Tag>",
      "<ObjectSizeGreaterThan>0</ObjectSizeGreaterThan>", "<Prefix>other/</Prefix>"})
  void anExpirationRuleLeavesADeleteMarkerThatItsFilterDoesNotSelect(String filter) {
    deleteInVersionedBucket("<Days>1</Days>", filter);

    objectService.applyLifecycle(BUCKET, Instant.now().plus(Duration.ofDays(3)));
    assertTrue(bucket().getObjectMap().containsKey("gone"));
  }

  private void deleteInVersionedBucket(String expiration, String filter) {
    bucketService.setVersioningEnabled(BUCKET, true);
    objectService.deleteObject(BUCKET, "gone");
    put("hidden");
    objectService.deleteObject(BUCKET, "hidden");
    bucketService.putBucketLifecycleConfiguration(BUCKET, ("<LifecycleConfiguration><Rule><ID>expire</ID>"
        + "<Status>Enabled</Status><Filter>%s</Filter><Expiration>%s</Expiration></Rule></LifecycleConfiguration>")
        .formatted(filter, expiration), null);
  }

  @Test
  void aStoredConfigurationThatCantBeReadHasNoRules() {
    // Put refuses it now, but a data path of an older version may still have it.
    bucket().setLifecycle(new BucketLifecycleConfiguration("""
        <LifecycleConfiguration>
          <Rule><ID>broken</ID><Status>Enabled</Status><Expiration><Days>abc</Days></Expiration></Rule>
        </LifecycleConfiguration>
        """, "all_storage_classes_128K"));
    String healthy = "healthy";
    bucketService.createBucket(healthy);
    byte[] content = "x".getBytes(StandardCharsets.UTF_8);
    objectService.putObject(healthy, "tmp/a", PutObjectOptions.builder()
        .content(new ByteArrayInputStream(content)).size(content.length).build());
    bucketService.putBucketLifecycleConfiguration(healthy, CONFIGURATION, null);

    // Requests to the bucket keep working, without x-amz-expiration.
    assertNull(objectService.headObject(BUCKET, "keep", GetObjectOptions.builder().build()).getExpiration());
    put("tmp/new");
    assertTrue(bucket().getObjectMap().containsKey("tmp/new"));

    // The run applies the other buckets, and nothing of the broken one.
    List<LifecycleActionAns> actions = objectService.applyLifecycle(Instant.now().plus(Duration.ofDays(3)));
    assertTrue(actions.stream().allMatch(a -> healthy.equals(a.bucket())));
    assertTrue(actions.stream().anyMatch(a -> "tmp/a".equals(a.key())));
    assertTrue(bucket().getObjectMap().containsKey("tmp/0"));
  }

  private BucketMetadata bucket() {
    return metadata.getBucketMetadata(BUCKET).orElseThrow();
  }

  private void put(String key) {
    byte[] content = key.getBytes(StandardCharsets.UTF_8);
    objectService.putObject(BUCKET, key, PutObjectOptions.builder()
        .content(new ByteArrayInputStream(content)).size(content.length).build());
  }

  /**
   * Counts the outermost changes of the bucket, and runs {@code afterChange} once after the first one, outside the lock.
   */
  private static final class CountingBucketGuard implements BucketGuard {

    private final BucketGuard delegate = BucketGuard.inMemory();

    private final ThreadLocal<Integer> depth = ThreadLocal.withInitial(() -> 0);

    private int changes;

    private Runnable afterChange;

    @Override
    public <T> T read(String bucketName, Supplier<T> operation) {
      return delegate.read(bucketName, operation);
    }

    @Override
    public <T> T write(String bucketName, Supplier<T> operation) {
      return delegate.write(bucketName, operation);
    }

    @Override
    public <T> T change(String bucketName, Change change, Supplier<T> operation) {
      depth.set(depth.get() + 1);
      try {
        return delegate.change(bucketName, change, operation);
      } finally {
        depth.set(depth.get() - 1);
        if (depth.get() == 0) {
          changes++;
          Runnable hook = afterChange;
          afterChange = null;
          if (hook != null) {
            hook.run();
          }
        }
      }
    }

    @Override
    public <T> T exclusive(Supplier<T> operation) {
      return delegate.exclusive(operation);
    }

    @Override
    public S3ChangePublisher changePublisher() {
      return delegate.changePublisher();
    }
  }

}
