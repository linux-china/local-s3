package com.robothy.s3.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.robothy.s3.jupiter.LocalS3;
import com.robothy.s3.jupiter.LocalS3Endpoint;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.StorageClass;
import software.amazon.awssdk.services.s3.model.UploadPartResponse;

/**
 * {@code PutBucketDefaultStorageClass} and {@code GetBucketDefaultStorageClass}, which the AWS SDK for Java doesn't
 * model yet, are sent as raw requests; the objects are written with the SDK.
 */
class DefaultStorageClassIntegrationTest {

  private static final String CONFIGURATION = """
      <DefaultStorageClassConfiguration xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
        <DefaultStorageClass>%s</DefaultStorageClass>
      </DefaultStorageClassConfiguration>""";

  @Test
  @LocalS3
  void theDefaultIsPutAndAnswered(S3Client s3, LocalS3Endpoint endpoint) throws Exception {
    String bucket = "default-storage-class";
    s3.createBucket(b -> b.bucket(bucket));

    HttpResponse<String> never = send(endpoint, "GET", "/" + bucket + "?default-storage-class", null);
    assertEquals(200, never.statusCode(), never.body());
    assertTrue(never.body().contains("<DefaultStorageClass>STANDARD</DefaultStorageClass>"), never.body());

    HttpResponse<String> put = send(endpoint, "PUT", "/" + bucket + "?default-storage-class",
        CONFIGURATION.formatted("INTELLIGENT_TIERING"));
    assertEquals(200, put.statusCode(), put.body());
    HttpResponse<String> got = send(endpoint, "GET", "/" + bucket + "?default-storage-class", null);
    assertTrue(got.body().contains("<DefaultStorageClass>INTELLIGENT_TIERING</DefaultStorageClass>"), got.body());
    // Neither ListObjects nor CreateBucket answered it.
    assertTrue(got.body().contains("<DefaultStorageClassConfiguration"), got.body());
  }

  @Test
  @LocalS3
  void anInvalidDefaultIsRejectedAndAMissingBucketIsNotCreated(S3Client s3, LocalS3Endpoint endpoint)
      throws Exception {
    String bucket = "default-storage-class-invalid";
    s3.createBucket(b -> b.bucket(bucket));

    HttpResponse<String> glacier = send(endpoint, "PUT", "/" + bucket + "?default-storage-class",
        CONFIGURATION.formatted("GLACIER"));
    assertEquals(400, glacier.statusCode(), glacier.body());
    assertTrue(glacier.body().contains("<Code>InvalidStorageClass</Code>"), glacier.body());

    HttpResponse<String> empty = send(endpoint, "PUT", "/" + bucket + "?default-storage-class",
        "<DefaultStorageClassConfiguration/>");
    assertEquals(400, empty.statusCode(), empty.body());
    assertTrue(empty.body().contains("<Code>MalformedXML</Code>"), empty.body());

    HttpResponse<String> missing = send(endpoint, "PUT", "/absent-bucket?default-storage-class",
        CONFIGURATION.formatted("STANDARD"));
    assertEquals(404, missing.statusCode(), missing.body());
    assertEquals(404, send(endpoint, "HEAD", "/absent-bucket", null).statusCode());
  }

  @Test
  @LocalS3
  void writesWithoutAStorageClassTakeTheDefault(S3Client s3, LocalS3Endpoint endpoint) throws Exception {
    String bucket = "default-storage-class-writes";
    s3.createBucket(b -> b.bucket(bucket));
    s3.putObject(b -> b.bucket(bucket).key("source.txt").storageClass(StorageClass.GLACIER),
        RequestBody.fromString("Hello"));
    send(endpoint, "PUT", "/" + bucket + "?default-storage-class", CONFIGURATION.formatted("INTELLIGENT_TIERING"));

    s3.putObject(b -> b.bucket(bucket).key("put.txt"), RequestBody.fromString("Hello"));
    s3.putObject(b -> b.bucket(bucket).key("standard.txt").storageClass(StorageClass.STANDARD),
        RequestBody.fromString("Hello"));
    s3.copyObject(b -> b.sourceBucket(bucket).sourceKey("source.txt").destinationBucket(bucket)
        .destinationKey("copy.txt"));
    CreateMultipartUploadResponse created = s3.createMultipartUpload(b -> b.bucket(bucket).key("upload.txt"));
    UploadPartResponse part = s3.uploadPart(b -> b.bucket(bucket).key("upload.txt").uploadId(created.uploadId())
        .partNumber(1), RequestBody.fromString("Hello"));
    s3.completeMultipartUpload(b -> b.bucket(bucket).key("upload.txt").uploadId(created.uploadId())
        .multipartUpload(mu -> mu.parts(p -> p.partNumber(1).eTag(part.eTag()))));

    assertEquals(StorageClass.INTELLIGENT_TIERING, s3.headObject(b -> b.bucket(bucket).key("put.txt")).storageClass());
    assertNull(s3.headObject(b -> b.bucket(bucket).key("standard.txt")).storageClass());
    assertEquals(StorageClass.INTELLIGENT_TIERING,
        s3.headObject(b -> b.bucket(bucket).key("copy.txt")).storageClass());
    assertEquals(StorageClass.INTELLIGENT_TIERING,
        s3.headObject(b -> b.bucket(bucket).key("upload.txt")).storageClass());
    // Written before the default was set.
    assertEquals(StorageClass.GLACIER, s3.headObject(b -> b.bucket(bucket).key("source.txt")).storageClass());
  }

  private static HttpResponse<String> send(LocalS3Endpoint endpoint, String method, String path, String body)
      throws Exception {
    HttpRequest.BodyPublisher publisher = body == null ? HttpRequest.BodyPublishers.noBody()
        : HttpRequest.BodyPublishers.ofString(body);
    return HttpClient.newHttpClient().send(
        HttpRequest.newBuilder(URI.create(endpoint.endpoint() + path)).method(method, publisher).build(),
        HttpResponse.BodyHandlers.ofString());
  }

}
