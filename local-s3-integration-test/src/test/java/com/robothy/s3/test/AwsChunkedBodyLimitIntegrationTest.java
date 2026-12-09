package com.robothy.s3.test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.robothy.s3.rest.LocalS3;
import java.net.URI;
import java.util.Random;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Exception;

/**
 * Over plain HTTP, the AWS SDK sends {@code aws-chunked} bodies, whose chunk metadata makes them longer on the wire
 * than the object; the limit of the request body applies to the object, so an object as large as the limit uploads.
 */
class AwsChunkedBodyLimitIntegrationTest {

  private static final int LIMIT = 1024 * 1024;

  @Test
  void uploadsAnObjectAsLargeAsTheLimit() {
    LocalS3 localS3 = LocalS3.builder()
        .port(-1)
        .credentials("local", "local-secret")
        .buckets("bucket")
        // Small enough that both the heap and the body file receive an aws-chunked body.
        .netty(netty -> netty.maxRequestBodySize(LIMIT).requestBodyFileThreshold(64 * 1024))
        .build();
    localS3.start();
    try (S3Client s3 = S3Client.builder()
        .endpointOverride(URI.create("http://127.0.0.1:" + localS3.getPort()))
        .region(Region.US_EAST_1)
        .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local-secret")))
        .forcePathStyle(true)
        .build()) {
      for (int size : new int[] {1024, LIMIT}) {
        byte[] content = randomBytes(size);
        s3.putObject(b -> b.bucket("bucket").key("object-" + size), RequestBody.fromBytes(content));
        assertArrayEquals(content, s3.getObjectAsBytes(b -> b.bucket("bucket").key("object-" + size)).asByteArray());
      }

      String uploadId = s3.createMultipartUpload(b -> b.bucket("bucket").key("parts")).uploadId();
      s3.uploadPart(b -> b.bucket("bucket").key("parts").uploadId(uploadId).partNumber(1),
          RequestBody.fromBytes(randomBytes(LIMIT)));

      S3Exception tooLarge = assertThrows(S3Exception.class, () -> s3.putObject(
          b -> b.bucket("bucket").key("too-large"), RequestBody.fromBytes(randomBytes(LIMIT + 1))));
      assertEquals("EntityTooLarge", tooLarge.awsErrorDetails().errorCode());
    } finally {
      localS3.shutdown();
    }
  }

  private static byte[] randomBytes(int size) {
    byte[] bytes = new byte[size];
    new Random(size).nextBytes(bytes);
    return bytes;
  }

}
