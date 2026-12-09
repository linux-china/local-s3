package com.robothy.s3.core.service;

import com.robothy.s3.core.assertions.BucketAssertions;
import com.robothy.s3.core.exception.LocalS3RequestException;
import com.robothy.s3.core.exception.S3ErrorCode;
import com.robothy.s3.core.model.internal.BucketMetadata;
import com.robothy.s3.datatypes.enums.StorageClass;
import java.util.Objects;
import java.util.Set;

/**
 * See {@code docs/semantics.md#default-storage-class}.
 */
public interface BucketDefaultStorageClassService extends LocalS3MetadataApplicable {

  Set<StorageClass> DEFAULT_STORAGE_CLASSES = Set.of(StorageClass.STANDARD, StorageClass.INTELLIGENT_TIERING);

  default void putBucketDefaultStorageClass(String bucketName, StorageClass storageClass) {
    if (!DEFAULT_STORAGE_CLASSES.contains(storageClass)) {
      throw new LocalS3RequestException(S3ErrorCode.InvalidStorageClass);
    }
    changeBucket(bucketName, () -> {
      BucketMetadata bucketMetadata = BucketAssertions.assertBucketExists(localS3Metadata(), bucketName);
      // STANDARD is kept as none, like a bucket that was never configured.
      bucketMetadata.setDefaultStorageClass(storageClass == StorageClass.STANDARD ? null : storageClass);
    });
  }

  default StorageClass getBucketDefaultStorageClass(String bucketName) {
    return withBucketReadLock(bucketName, () -> {
      StorageClass storageClass = BucketAssertions.assertBucketExists(localS3Metadata(), bucketName)
          .getDefaultStorageClass();
      return Objects.isNull(storageClass) ? StorageClass.STANDARD : storageClass;
    });
  }

}
