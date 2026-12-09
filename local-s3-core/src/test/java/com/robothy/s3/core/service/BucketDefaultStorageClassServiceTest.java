package com.robothy.s3.core.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.robothy.s3.core.exception.LocalS3RequestException;
import com.robothy.s3.core.exception.S3ErrorCode;
import com.robothy.s3.core.model.internal.SystemMetadata;
import com.robothy.s3.core.model.request.CompleteMultipartUploadPartOption;
import com.robothy.s3.core.model.request.CopyObjectOptions;
import com.robothy.s3.core.model.request.CreateMultipartUploadOptions;
import com.robothy.s3.core.model.request.GetObjectOptions;
import com.robothy.s3.core.model.request.PutObjectOptions;
import com.robothy.s3.core.model.request.UploadPartOptions;
import com.robothy.s3.core.service.manager.LocalS3Manager;
import com.robothy.s3.datatypes.enums.StorageClass;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

class BucketDefaultStorageClassServiceTest extends LocalS3ServiceTestBase {

  private static final String BUCKET = "my-bucket";

  @ParameterizedTest
  @MethodSource("localS3Services")
  void aBucketThatWasNeverConfiguredAnswersStandard(BucketService bucketService, ObjectService objectService) {
    bucketService.createBucket(BUCKET);
    assertEquals(StorageClass.STANDARD, bucketService.getBucketDefaultStorageClass(BUCKET));

    bucketService.putBucketDefaultStorageClass(BUCKET, StorageClass.INTELLIGENT_TIERING);
    assertEquals(StorageClass.INTELLIGENT_TIERING, bucketService.getBucketDefaultStorageClass(BUCKET));

    bucketService.putBucketDefaultStorageClass(BUCKET, StorageClass.STANDARD);
    assertEquals(StorageClass.STANDARD, bucketService.getBucketDefaultStorageClass(BUCKET));
  }

  @ParameterizedTest
  @MethodSource("localS3Services")
  void onlyStandardAndIntelligentTieringAreDefaults(BucketService bucketService, ObjectService objectService) {
    bucketService.createBucket(BUCKET);
    LocalS3RequestException exception = assertThrows(LocalS3RequestException.class,
        () -> bucketService.putBucketDefaultStorageClass(BUCKET, StorageClass.GLACIER));
    assertEquals(S3ErrorCode.InvalidStorageClass, exception.getS3ErrorCode());
    assertEquals(StorageClass.STANDARD, bucketService.getBucketDefaultStorageClass(BUCKET));
  }

  @ParameterizedTest
  @MethodSource("localS3Services")
  void aWriteWithoutAStorageClassTakesTheDefault(BucketService bucketService, ObjectService objectService) {
    bucketService.createBucket(BUCKET);
    put(objectService, "before.txt", null);
    bucketService.putBucketDefaultStorageClass(BUCKET, StorageClass.INTELLIGENT_TIERING);

    put(objectService, "default.txt", null);
    put(objectService, "standard.txt", StorageClass.STANDARD);
    put(objectService, "glacier.txt", StorageClass.GLACIER);

    assertEquals(StorageClass.STANDARD, storageClassOf(objectService, "before.txt"));
    assertEquals(StorageClass.INTELLIGENT_TIERING, storageClassOf(objectService, "default.txt"));
    // STANDARD is stored as no system-defined metadata, like an object of a bucket that was never configured.
    assertNull(objectService.headObject(BUCKET, "standard.txt", GetObjectOptions.builder().build())
        .getSystemMetadata());
    assertEquals(StorageClass.GLACIER, storageClassOf(objectService, "glacier.txt"));
  }

  @ParameterizedTest
  @MethodSource("localS3Services")
  void aCopyWithoutAStorageClassTakesTheDefaultOfTheDestination(BucketService bucketService,
                                                                ObjectService objectService) {
    bucketService.createBucket(BUCKET);
    bucketService.createBucket("destination");
    put(objectService, "source.txt", StorageClass.GLACIER);
    bucketService.putBucketDefaultStorageClass("destination", StorageClass.INTELLIGENT_TIERING);

    objectService.copyObject("destination", "default.txt", CopyObjectOptions.builder()
        .sourceBucket(BUCKET).sourceKey("source.txt").build());
    objectService.copyObject("destination", "standard.txt", CopyObjectOptions.builder()
        .sourceBucket(BUCKET).sourceKey("source.txt").storageClass(StorageClass.STANDARD).build());
    objectService.copyObject(BUCKET, "copy.txt", CopyObjectOptions.builder()
        .sourceBucket(BUCKET).sourceKey("source.txt").build());

    assertEquals(StorageClass.INTELLIGENT_TIERING, storageClassOf(objectService, "destination", "default.txt"));
    assertEquals(StorageClass.STANDARD, storageClassOf(objectService, "destination", "standard.txt"));
    assertEquals(StorageClass.STANDARD, storageClassOf(objectService, BUCKET, "copy.txt"));
  }

  @ParameterizedTest
  @MethodSource("localS3Services")
  void anUploadTakesTheDefaultWhenItIsCreated(BucketService bucketService, ObjectService objectService) {
    bucketService.createBucket(BUCKET);
    bucketService.putBucketDefaultStorageClass(BUCKET, StorageClass.INTELLIGENT_TIERING);
    String defaulted = objectService.createMultipartUpload(BUCKET, "default.txt",
        CreateMultipartUploadOptions.builder().build());
    String standard = objectService.createMultipartUpload(BUCKET, "standard.txt",
        CreateMultipartUploadOptions.builder()
            .systemMetadata(SystemMetadata.builder().storageClass(StorageClass.STANDARD).build()).build());
    // Changed before the uploads complete, which they don't see.
    bucketService.putBucketDefaultStorageClass(BUCKET, StorageClass.STANDARD);
    String later = objectService.createMultipartUpload(BUCKET, "later.txt",
        CreateMultipartUploadOptions.builder().build());
    bucketService.putBucketDefaultStorageClass(BUCKET, StorageClass.INTELLIGENT_TIERING);

    complete(objectService, "default.txt", defaulted);
    complete(objectService, "standard.txt", standard);
    complete(objectService, "later.txt", later);

    assertEquals(StorageClass.INTELLIGENT_TIERING, storageClassOf(objectService, "default.txt"));
    assertEquals(StorageClass.STANDARD, storageClassOf(objectService, "standard.txt"));
    assertEquals(StorageClass.STANDARD, storageClassOf(objectService, "later.txt"));
  }

  @Test
  void theDefaultIsPersisted(@TempDir Path dataPath) {
    LocalS3Manager manager = LocalS3Manager.createFileSystemS3Manager(dataPath);
    manager.bucketService().createBucket(BUCKET);
    manager.bucketService().putBucketDefaultStorageClass(BUCKET, StorageClass.INTELLIGENT_TIERING);

    LocalS3Manager reloaded = LocalS3Manager.createFileSystemS3Manager(dataPath);
    assertEquals(StorageClass.INTELLIGENT_TIERING, reloaded.bucketService().getBucketDefaultStorageClass(BUCKET));
  }

  private static void put(ObjectService objectService, String key, StorageClass storageClass) {
    byte[] content = "Hello".getBytes(StandardCharsets.UTF_8);
    objectService.putObject(BUCKET, key, PutObjectOptions.builder()
        .systemMetadata(storageClass == null ? null : SystemMetadata.builder().storageClass(storageClass).build())
        .size(content.length)
        .content(new ByteArrayInputStream(content))
        .build());
  }

  private static void complete(ObjectService objectService, String key, String uploadId) {
    objectService.uploadPart(BUCKET, key, uploadId, 1, UploadPartOptions.builder()
        .data(new ByteArrayInputStream("Hello".getBytes(StandardCharsets.UTF_8)))
        .contentLength(5)
        .build());
    objectService.completeMultipartUpload(BUCKET, key, uploadId,
        List.of(CompleteMultipartUploadPartOption.builder().partNumber(1).build()));
  }

  private static StorageClass storageClassOf(ObjectService objectService, String key) {
    return storageClassOf(objectService, BUCKET, key);
  }

  private static StorageClass storageClassOf(ObjectService objectService, String bucket, String key) {
    return SystemMetadata.storageClassOf(objectService.headObject(bucket, key, GetObjectOptions.builder().build())
        .getSystemMetadata());
  }

}
