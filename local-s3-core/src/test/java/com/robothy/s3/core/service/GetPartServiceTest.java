package com.robothy.s3.core.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import com.robothy.s3.core.exception.InvalidRangeException;
import com.robothy.s3.core.exception.LocalS3RequestException;
import com.robothy.s3.core.exception.S3ErrorCode;
import com.robothy.s3.core.exception.UploadNotExistException;
import com.robothy.s3.core.model.answers.GetPartAns;
import com.robothy.s3.core.model.internal.CustomerEncryption;
import com.robothy.s3.core.model.request.CompleteMultipartUploadPartOption;
import com.robothy.s3.core.model.request.CreateMultipartUploadOptions;
import com.robothy.s3.core.model.request.Range;
import com.robothy.s3.core.model.request.UploadPartOptions;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

class GetPartServiceTest extends LocalS3ServiceTestBase {

  private static final String KEY = "a.txt";

  @MethodSource("localS3Services")
  @ParameterizedTest
  void readsAPartBeforeAndAfterTheUploadIsCompleted(BucketService bucketService, ObjectService objectService)
      throws IOException {
    String bucket = "get-part";
    bucketService.createBucket(bucket);
    String uploadId = objectService.createMultipartUpload(bucket, KEY, CreateMultipartUploadOptions.builder().build());
    String etag1 = uploadPart(objectService, bucket, uploadId, 1, "Hello", null);
    uploadPart(objectService, bucket, uploadId, 2, "unused", null);
    String etag3 = uploadPart(objectService, bucket, uploadId, 3, "World", null);

    GetPartAns inProgress = objectService.getPart(bucket, KEY, uploadId, 3, null);
    assertEquals("World", read(inProgress));
    assertFalse(inProgress.isCompleted());
    assertEquals(etag3, inProgress.getEtag());
    assertNull(inProgress.getContentRange());
    assertLocalS3Error(S3ErrorCode.NoSuchPart, () -> objectService.getPart(bucket, KEY, uploadId, 4, null));

    objectService.completeMultipartUpload(bucket, KEY, uploadId, List.of(
        CompleteMultipartUploadPartOption.builder().partNumber(1).etag(etag1).build(),
        CompleteMultipartUploadPartOption.builder().partNumber(3).etag(etag3).build()));

    GetPartAns completed = objectService.getPart(bucket, KEY, uploadId, 3, Range.of(1, 2));
    assertEquals("or", read(completed));
    assertTrue(completed.isCompleted());
    assertEquals(etag3, completed.getEtag());
    assertEquals("bytes 1-2/5", completed.getContentRange());
    assertEquals(2, completed.getSize());
    assertEquals("Hello", read(objectService.getPart(bucket, KEY, uploadId, 1, null)));
    assertLocalS3Error(S3ErrorCode.NoSuchPart, () -> objectService.getPart(bucket, KEY, uploadId, 2, null));
    assertThrows(InvalidRangeException.class, () -> objectService.getPart(bucket, KEY, uploadId, 1, Range.of(5, 9)));
    assertThrows(UploadNotExistException.class, () -> objectService.getPart(bucket, KEY, "missing", 1, null));
  }

  @MethodSource("localS3Services")
  @ParameterizedTest
  void doesNotReadAPartEncryptedWithACustomerKey(BucketService bucketService, ObjectService objectService) {
    String bucket = "get-part-sse-c";
    bucketService.createBucket(bucket);
    CustomerEncryption encryption = new CustomerEncryption(CustomerEncryption.AES256, "a2V5LW1kNQ==");
    String uploadId = objectService.createMultipartUpload(bucket, KEY, CreateMultipartUploadOptions.builder()
        .customerEncryption(encryption)
        .build());
    uploadPart(objectService, bucket, uploadId, 1, "secret", encryption);
    assertLocalS3Error(S3ErrorCode.InvalidRequest, () -> objectService.getPart(bucket, KEY, uploadId, 1, null));
  }

  private static String uploadPart(ObjectService objectService, String bucket, String uploadId, int partNumber,
                                   String content, CustomerEncryption encryption) {
    byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
    return objectService.uploadPart(bucket, KEY, uploadId, partNumber, UploadPartOptions.builder()
        .data(new ByteArrayInputStream(bytes))
        .contentLength(bytes.length)
        .customerEncryption(encryption)
        .build()).getEtag();
  }

  private static String read(GetPartAns part) throws IOException {
    try (InputStream content = part.getContent()) {
      return new String(content.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  private static void assertLocalS3Error(S3ErrorCode code, Runnable call) {
    LocalS3RequestException e = assertThrows(LocalS3RequestException.class, call::run);
    assertEquals(code, e.getS3ErrorCode());
  }

}
