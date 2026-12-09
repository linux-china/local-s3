package com.robothy.s3.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import com.robothy.s3.jupiter.LocalS3;
import com.robothy.s3.rest.bootstrap.LocalS3Mode;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.BucketVersioningStatus;
import software.amazon.awssdk.services.s3.model.ChecksumAlgorithm;
import software.amazon.awssdk.services.s3.model.ChecksumMode;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.CompletedPart;
import software.amazon.awssdk.services.s3.model.GetPartResponse;
import software.amazon.awssdk.services.s3.model.InvalidObjectStateException;
import software.amazon.awssdk.services.s3.model.MultipartUploadStatus;
import software.amazon.awssdk.services.s3.model.NoSuchPartException;
import software.amazon.awssdk.services.s3.model.NoSuchUploadException;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.StorageClass;
import software.amazon.awssdk.services.s3.model.UploadPartResponse;

/**
 * {@code docs/semantics.md#reading-a-part-of-an-upload}.
 */
class GetPartIntegrationTest {

  private static final String BUCKET = "get-part";

  private static final String KEY = "a/b.txt";

  @Test
  @LocalS3(buckets = BUCKET)
  void readsThePartsOfAnUploadInProgress(S3Client s3) {
    String uploadId = s3.createMultipartUpload(b -> b.bucket(BUCKET).key(KEY)
        .checksumAlgorithm(ChecksumAlgorithm.CRC32)).uploadId();
    UploadPartResponse part1 = uploadPart(s3, uploadId, 1, "Hello", ChecksumAlgorithm.CRC32);

    ResponseBytes<GetPartResponse> read = s3.getPartAsBytes(b -> b.bucket(BUCKET).key(KEY).uploadId(uploadId)
        .partNumber(1).checksumMode(ChecksumMode.ENABLED));
    assertEquals("Hello", read.asUtf8String());
    GetPartResponse response = read.response();
    assertEquals(MultipartUploadStatus.IN_PROGRESS, response.multipartUploadStatus());
    assertEquals(part1.eTag(), response.eTag());
    assertEquals(5L, response.contentLength());
    assertEquals("bytes", response.acceptRanges());
    assertEquals(part1.checksumCRC32(), response.checksumCRC32());
    assertNull(response.contentRange());
    assertNull(response.versionId());

    ResponseBytes<GetPartResponse> range = s3.getPartAsBytes(b -> b.bucket(BUCKET).key(KEY).uploadId(uploadId)
        .partNumber(1).range("bytes=1-3").checksumMode(ChecksumMode.ENABLED));
    assertEquals("ell", range.asUtf8String());
    assertEquals("bytes 1-3/5", range.response().contentRange());
    assertNull(range.response().checksumCRC32());

    // A part uploaded again is read as it is now.
    UploadPartResponse again = uploadPart(s3, uploadId, 1, "Bye", ChecksumAlgorithm.CRC32);
    ResponseBytes<GetPartResponse> replaced = s3.getPartAsBytes(b -> b.bucket(BUCKET).key(KEY).uploadId(uploadId)
        .partNumber(1));
    assertEquals("Bye", replaced.asUtf8String());
    assertEquals(again.eTag(), replaced.response().eTag());

    NoSuchPartException noSuchPart = assertThrows(NoSuchPartException.class, () -> s3.getPartAsBytes(b ->
        b.bucket(BUCKET).key(KEY).uploadId(uploadId).partNumber(2)));
    assertEquals(404, noSuchPart.statusCode());
    assertEquals("NoSuchPart", noSuchPart.awsErrorDetails().errorCode());

    S3Exception invalidRange = assertThrows(S3Exception.class, () -> s3.getPartAsBytes(b ->
        b.bucket(BUCKET).key(KEY).uploadId(uploadId).partNumber(1).range("bytes=10-20")));
    assertEquals(416, invalidRange.statusCode());

    // ListParts is still answered by its own route.
    assertEquals(1, s3.listParts(b -> b.bucket(BUCKET).key(KEY).uploadId(uploadId)).parts().size());

    s3.abortMultipartUpload(b -> b.bucket(BUCKET).key(KEY).uploadId(uploadId));
    assertThrows(NoSuchUploadException.class, () -> s3.getPartAsBytes(b ->
        b.bucket(BUCKET).key(KEY).uploadId(uploadId).partNumber(1)));
    assertThrows(NoSuchUploadException.class, () -> s3.getPartAsBytes(b ->
        b.bucket(BUCKET).key(KEY).uploadId("no-such-upload").partNumber(1)));
  }

  @Test
  @LocalS3(buckets = BUCKET)
  void readsThePartsThatCompletedAnUpload(S3Client s3) {
    String uploadId = s3.createMultipartUpload(b -> b.bucket(BUCKET).key(KEY)).uploadId();
    UploadPartResponse part1 = uploadPart(s3, uploadId, 1, Parts.large("first"), null);
    uploadPart(s3, uploadId, 2, Parts.large("second"), null);
    UploadPartResponse part3 = uploadPart(s3, uploadId, 3, "third", null);
    // Part 2 isn't completed, so the part numbers of the object have a gap.
    complete(s3, uploadId, CompletedPart.builder().partNumber(1).eTag(part1.eTag()).build(),
        CompletedPart.builder().partNumber(3).eTag(part3.eTag()).build());

    ResponseBytes<GetPartResponse> first = s3.getPartAsBytes(b -> b.bucket(BUCKET).key(KEY).uploadId(uploadId)
        .partNumber(1));
    assertEquals(Parts.large("first"), first.asUtf8String());
    assertEquals(MultipartUploadStatus.COMPLETED, first.response().multipartUploadStatus());
    assertEquals(part1.eTag(), first.response().eTag());
    assertNull(first.response().versionId());

    ResponseBytes<GetPartResponse> third = s3.getPartAsBytes(b -> b.bucket(BUCKET).key(KEY).uploadId(uploadId)
        .partNumber(3).range("bytes=-3"));
    assertEquals("ird", third.asUtf8String());
    assertEquals("bytes 2-4/5", third.response().contentRange());

    assertThrows(NoSuchPartException.class, () -> s3.getPartAsBytes(b ->
        b.bucket(BUCKET).key(KEY).uploadId(uploadId).partNumber(2)));

    // Overwritten without versioning, the version that the upload stored is gone.
    s3.putObject(b -> b.bucket(BUCKET).key(KEY), RequestBody.fromString("other"));
    assertThrows(NoSuchUploadException.class, () -> s3.getPartAsBytes(b ->
        b.bucket(BUCKET).key(KEY).uploadId(uploadId).partNumber(1)));
  }

  @Test
  @LocalS3(versionedBuckets = BUCKET)
  void answersTheVersionThatTheUploadStored(S3Client s3) {
    String uploadId = s3.createMultipartUpload(b -> b.bucket(BUCKET).key(KEY)).uploadId();
    UploadPartResponse part1 = uploadPart(s3, uploadId, 1, "content", null);
    CompleteMultipartUploadResponse completed =
        complete(s3, uploadId, CompletedPart.builder().partNumber(1).eTag(part1.eTag()).build());
    s3.deleteObject(b -> b.bucket(BUCKET).key(KEY));

    // A version under a delete marker is still read.
    ResponseBytes<GetPartResponse> read = s3.getPartAsBytes(b -> b.bucket(BUCKET).key(KEY).uploadId(uploadId)
        .partNumber(1));
    assertEquals("content", read.asUtf8String());
    assertEquals(completed.versionId(), read.response().versionId());

    s3.deleteObject(b -> b.bucket(BUCKET).key(KEY).versionId(completed.versionId()));
    assertThrows(NoSuchUploadException.class, () -> s3.getPartAsBytes(b ->
        b.bucket(BUCKET).key(KEY).uploadId(uploadId).partNumber(1)));
  }

  @Test
  @LocalS3(buckets = BUCKET)
  void doesNotReadTheCompletedPartsOfAnArchivedObject(S3Client s3) {
    String uploadId = s3.createMultipartUpload(b -> b.bucket(BUCKET).key(KEY)
        .storageClass(StorageClass.GLACIER)).uploadId();
    UploadPartResponse part1 = uploadPart(s3, uploadId, 1, "cold", null);

    GetPartResponse inProgress = s3.getPartAsBytes(b -> b.bucket(BUCKET).key(KEY).uploadId(uploadId)
        .partNumber(1)).response();
    assertEquals(StorageClass.GLACIER, inProgress.storageClass());

    complete(s3, uploadId, CompletedPart.builder().partNumber(1).eTag(part1.eTag()).build());
    InvalidObjectStateException e = assertThrows(InvalidObjectStateException.class, () -> s3.getPartAsBytes(b ->
        b.bucket(BUCKET).key(KEY).uploadId(uploadId).partNumber(1)));
    assertEquals(403, e.statusCode());
  }

  @Test
  @LocalS3(mode = LocalS3Mode.PERSISTENCE, dataPathSupplier = ObjectIntegrationTest.TempDataPathSupplier.class, buckets = BUCKET)
  void readsThePartsOfAPersistedUpload(S3Client s3) {
    String uploadId = s3.createMultipartUpload(b -> b.bucket(BUCKET).key(KEY)).uploadId();
    UploadPartResponse part1 = uploadPart(s3, uploadId, 1, Parts.large("persisted"), null);
    UploadPartResponse part2 = uploadPart(s3, uploadId, 2, "tail", null);
    assertEquals("tail", s3.getPartAsBytes(b -> b.bucket(BUCKET).key(KEY).uploadId(uploadId).partNumber(2))
        .asUtf8String());

    complete(s3, uploadId, CompletedPart.builder().partNumber(1).eTag(part1.eTag()).build(),
        CompletedPart.builder().partNumber(2).eTag(part2.eTag()).build());
    ResponseBytes<GetPartResponse> read = s3.getPartAsBytes(b -> b.bucket(BUCKET).key(KEY).uploadId(uploadId)
        .partNumber(2));
    assertEquals("tail", read.asUtf8String());
    assertEquals(part2.eTag(), read.response().eTag());
  }

  private static UploadPartResponse uploadPart(S3Client s3, String uploadId, int partNumber, String content,
                                               ChecksumAlgorithm algorithm) {
    return s3.uploadPart(b -> b.bucket(BUCKET).key(KEY).uploadId(uploadId).partNumber(partNumber)
        .checksumAlgorithm(algorithm), RequestBody.fromString(content));
  }

  private static CompleteMultipartUploadResponse complete(S3Client s3, String uploadId, CompletedPart... parts) {
    return s3.completeMultipartUpload(b -> b.bucket(BUCKET).key(KEY).uploadId(uploadId)
        .multipartUpload(m -> m.parts(parts)));
  }

}
