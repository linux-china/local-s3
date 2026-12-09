package com.robothy.s3.core.service;

import com.robothy.s3.core.assertions.BucketAssertions;
import com.robothy.s3.core.assertions.UploadAssertions;
import com.robothy.s3.core.exception.LocalS3RequestException;
import com.robothy.s3.core.exception.S3ErrorCode;
import com.robothy.s3.core.exception.UploadNotExistException;
import com.robothy.s3.core.model.answers.GetPartAns;
import com.robothy.s3.core.model.internal.BucketMetadata;
import com.robothy.s3.core.model.internal.CustomerEncryption;
import com.robothy.s3.core.model.internal.ObjectChecksum;
import com.robothy.s3.core.model.internal.ObjectMetadata;
import com.robothy.s3.core.model.internal.ObjectPartMetadata;
import com.robothy.s3.core.model.internal.SystemMetadata;
import com.robothy.s3.core.model.internal.UploadMetadata;
import com.robothy.s3.core.model.internal.UploadPartMetadata;
import com.robothy.s3.core.model.internal.VersionedObjectMetadata;
import com.robothy.s3.core.model.request.Range;
import com.robothy.s3.core.util.ObjectContentUtils;
import com.robothy.s3.datatypes.enums.StorageClass;
import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * <a href="https://docs.aws.amazon.com/AmazonS3/latest/API/API_GetPart.html">GetPart</a>, see
 * {@code docs/semantics.md#reading-a-part-of-an-upload}.
 */
public interface GetPartService extends StorageApplicable, LocalS3MetadataApplicable {

  /**
   * Read a part of a multipart upload that is in progress or completed.
   *
   * @param bucket the bucket of the upload.
   * @param key the key of the upload.
   * @param uploadId the ID of the upload.
   * @param partNumber the number that the part was uploaded with.
   * @param range the range of the part to read; {@code null} for the whole part.
   * @return the part, with its content open.
   */
  default GetPartAns getPart(String bucket, String key, String uploadId, int partNumber, Range range) {
    UploadAssertions.assertPartNumberIsValid(partNumber);
    // The content is opened under the read lock, so that the part it reads can't be replaced or deleted in between.
    return withBucketReadLock(bucket, () -> {
      BucketMetadata bucketMetadata = BucketAssertions.assertBucketExists(localS3Metadata(), bucket);
      UploadMetadata upload = Optional.ofNullable(bucketMetadata.getUploads().get(key))
          .map(uploads -> uploads.get(uploadId))
          .orElse(null);
      if (Objects.nonNull(upload)) {
        return inProgressPart(upload, partNumber, range);
      }
      return completedPart(bucketMetadata, key, uploadId, partNumber, range);
    });
  }

  private GetPartAns inProgressPart(UploadMetadata upload, int partNumber, Range range) {
    assertNoCustomerEncryption(upload.getCustomerEncryption());
    UploadPartMetadata part = upload.getParts().get(partNumber);
    if (Objects.isNull(part)) {
      throw noSuchPart(partNumber);
    }
    // The bytes stored, which the length declared by the upload of the part may not match.
    long partSize = storage().size(part.getFileId());
    long[] region = region(range, partSize);
    long length = region[1] - region[0];
    InputStream content = region[0] == 0 && length == partSize
        ? storage().getInputStream(part.getFileId())
        : storage().getInputStream(part.getFileId(), region[0], length);
    return GetPartAns.builder()
        .content(content)
        .size(length)
        .contentRange(contentRange(range, region, partSize))
        .etag(part.getEtag())
        .completed(false)
        .checksum(partChecksum(part.getChecksum(), range))
        .storageClass(SystemMetadata.storageClassOf(upload.getSystemMetadata()))
        .serverSideEncryption(upload.getServerSideEncryption())
        .build();
  }

  private GetPartAns completedPart(BucketMetadata bucketMetadata, String key, String uploadId, int partNumber,
                                   Range range) {
    ObjectMetadata object = bucketMetadata.getObjectMetadata(key)
        .orElseThrow(() -> new UploadNotExistException(key, uploadId));
    Map.Entry<String, VersionedObjectMetadata> stored = object.getVersionedObjectMap().entrySet().stream()
        .filter(version -> !version.getValue().isDeleted() && uploadId.equals(version.getValue().getUploadId()))
        .findFirst()
        .orElseThrow(() -> new UploadNotExistException(key, uploadId));
    VersionedObjectMetadata version = stored.getValue();
    assertNoCustomerEncryption(version.getCustomerEncryption());
    StorageClass storageClass = SystemMetadata.storageClassOf(version.getSystemMetadata());
    // Amazon S3 doesn't read these parts even after a restore, unlike GetObject.
    if (Set.of(StorageClass.GLACIER, StorageClass.DEEP_ARCHIVE, StorageClass.INTELLIGENT_TIERING)
        .contains(storageClass)) {
      throw new LocalS3RequestException(S3ErrorCode.InvalidObjectState,
          "GetPart is not supported for objects in the " + storageClass + " storage class.");
    }

    // A completion may skip part numbers, so a part is found by its number rather than by its position.
    List<ObjectPartMetadata> parts = version.getParts().orElse(List.of());
    long start = 0;
    ObjectPartMetadata part = null;
    for (ObjectPartMetadata candidate : parts) {
      if (candidate.getPartNumber() == partNumber) {
        part = candidate;
        break;
      }
      start += candidate.getSize();
    }
    if (Objects.isNull(part)) {
      throw noSuchPart(partNumber);
    }

    long[] region = region(range, part.getSize());
    long length = region[1] - region[0];
    return GetPartAns.builder()
        .content(ObjectContentUtils.open(storage(), version, start + region[0], length))
        .size(length)
        .contentRange(contentRange(range, region, part.getSize()))
        .etag(part.getEtag())
        .completed(true)
        .versionId(CompleteMultipartUploadService.answeredVersionId(bucketMetadata, object, stored.getKey()))
        .checksum(partChecksum(part.getChecksum(), range))
        .storageClass(storageClass)
        .serverSideEncryption(version.getServerSideEncryption())
        .build();
  }

  /**
   * The {@code [from, to)} of the part to read.
   */
  private static long[] region(Range range, long partSize) {
    if (Objects.isNull(range)) {
      return new long[]{0, partSize};
    }
    long[] inclusive = range.resolve(partSize);
    return new long[]{inclusive[0], inclusive[1] + 1};
  }

  private static String contentRange(Range range, long[] region, long partSize) {
    return Objects.isNull(range) ? null : "bytes " + region[0] + "-" + (region[1] - 1) + "/" + partSize;
  }

  /**
   * Amazon S3 answers no checksum type for a part. A range has no checksum, since a client would verify the range
   * against the checksum of the whole part, like a range of {@code GetObject}.
   */
  private static ObjectChecksum partChecksum(ObjectChecksum checksum, Range range) {
    return Objects.isNull(checksum) || Objects.nonNull(range) ? null : new ObjectChecksum(checksum.getAlgorithm(), null, checksum.getValue());
  }

  private static void assertNoCustomerEncryption(CustomerEncryption customerEncryption) {
    if (Objects.nonNull(customerEncryption)) {
      throw new LocalS3RequestException(S3ErrorCode.InvalidRequest,
          "GetPart is not supported for multipart uploads encrypted with customer-provided keys.");
    }
  }

  private static LocalS3RequestException noSuchPart(int partNumber) {
    return new LocalS3RequestException(S3ErrorCode.NoSuchPart, "The specified part does not exist: partNumber="
        + partNumber + ".");
  }

}
