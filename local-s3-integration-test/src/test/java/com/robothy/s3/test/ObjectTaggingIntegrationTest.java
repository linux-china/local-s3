package com.robothy.s3.test;

import com.robothy.s3.jupiter.LocalS3;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.*;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.core.sync.ResponseTransformer;


import java.util.List;
import java.util.stream.Collectors;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectTaggingRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectTaggingRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.Tag;
import software.amazon.awssdk.core.ResponseBytes;

import static org.junit.jupiter.api.Assertions.*;

public class ObjectTaggingIntegrationTest {

  @LocalS3
  @Test
  void testPutObjectTagging(S3Client s3) {
    String bucketName = "my-bucket";
    String key = "key1";

    s3.createBucket(CreateBucketRequest.builder().bucket(bucketName).build());
    s3.putObject(PutObjectRequest.builder()
                .bucket(bucketName)
                .key(key)
                .build(),
              RequestBody.fromString("Hello"));

    assertDoesNotThrow(() -> s3.getObjectTagging(GetObjectTaggingRequest.builder().bucket(bucketName).key(key).build()));
    PutObjectTaggingResponse setObjectTaggingResult = s3.putObjectTagging(
      PutObjectTaggingRequest.builder().bucket(bucketName).key(key)
        .tagging(Tagging.builder().tagSet(List.of(Tag.builder().key("K1").value("V1").build(), Tag.builder().key("K2").value("V2").build())).build()).build());
    // The bucket was never versioned, so the tagging applies to an object without a version.
    assertNull(setObjectTaggingResult.versionId());

    GetObjectTaggingResponse objectTagging1 = s3.getObjectTagging(GetObjectTaggingRequest.builder().bucket(bucketName).key(key).build());
    assertEquals(2, objectTagging1.tagSet().size());
    Tag tag1 = objectTagging1.tagSet().get(0);
    Tag tag2 = objectTagging1.tagSet().get(1);
    assertEquals("K1", tag1.key());
    assertEquals("V1", tag1.value());
    assertEquals("K2", tag2.key());
    assertEquals("V2", tag2.value());

    s3.putBucketVersioning(PutBucketVersioningRequest.builder().bucket(bucketName)
      .versioningConfiguration(VersioningConfiguration.builder().status(BucketVersioningStatus.ENABLED).build()).build());

    PutObjectResponse putObjectResult1 = s3.putObject(PutObjectRequest.builder().bucket(bucketName).key(key).build(), RequestBody.fromString("World"));
    assertDoesNotThrow(() -> s3.getObjectTagging(GetObjectTaggingRequest.builder().bucket(bucketName).key(key).build()));

    PutObjectTaggingResponse setObjectTaggingResult1 = s3.putObjectTagging(
      PutObjectTaggingRequest.builder().bucket(bucketName).key(key).versionId(putObjectResult1.versionId())
        .tagging(Tagging.builder().tagSet(List.of(Tag.builder().key("K3").value("V3").build())).build()).build());
    assertEquals(putObjectResult1.versionId(), setObjectTaggingResult1.versionId());

    assertDoesNotThrow(() -> s3.deleteObjectTagging(DeleteObjectTaggingRequest.builder().bucket(bucketName).key(key).build()));
  }

  /**
   * An empty tag set is how a caller that sets the tags to a computed list removes the last one.
   */
  @LocalS3(buckets = "my-bucket")
  @Test
  void anEmptyTagSetRemovesTheTagsOfAnObjectAndOfABucket(S3Client s3) {
    Tagging tagging = Tagging.builder().tagSet(Tag.builder().key("K1").value("V1").build()).build();
    Tagging empty = Tagging.builder().tagSet(List.of()).build();
    s3.putObject(b -> b.bucket("my-bucket").key("a").tagging(tagging), RequestBody.fromString("Hello"));
    s3.putBucketTagging(b -> b.bucket("my-bucket").tagging(tagging));

    s3.putObjectTagging(b -> b.bucket("my-bucket").key("a").tagging(empty));
    s3.putBucketTagging(b -> b.bucket("my-bucket").tagging(empty));

    assertTrue(s3.getObjectTagging(b -> b.bucket("my-bucket").key("a")).tagSet().isEmpty());
    assertNull(s3.getObject(b -> b.bucket("my-bucket").key("a")).response().tagCount());
    assertTrue(s3.getBucketTagging(b -> b.bucket("my-bucket")).tagSet().isEmpty());
  }

  @LocalS3
  @Test
  void testPutObjectWithTagging(S3Client s3) throws Exception {

    String bucketName = "my-bucket";
    s3.createBucket(CreateBucketRequest.builder().bucket(bucketName).build());
    s3.putObject(PutObjectRequest.builder()
                .bucket(bucketName)
                .key("key1")
                .tagging("K1=V1&K2=V2")
                .build(),
              RequestBody.fromString("Hello"));

    GetObjectTaggingResponse key1Tags = s3.getObjectTagging(GetObjectTaggingRequest.builder().bucket(bucketName).key("key1").build());
    assertEquals(2, key1Tags.tagSet().size());
    assertEquals("K1", key1Tags.tagSet().get(0).key());
    assertEquals("V1", key1Tags.tagSet().get(0).value());
    assertEquals("K2", key1Tags.tagSet().get(1).key());
    assertEquals("V2", key1Tags.tagSet().get(1).value());
  }

  @LocalS3
  @Test
  void testPutObjectWithoutTagging(S3Client s3) {
    String bucketName = "my-bucket";
    s3.createBucket(CreateBucketRequest.builder().bucket(bucketName).build());
    s3.putObject(PutObjectRequest.builder()
                .bucket(bucketName)
                .key("key1")
                .build(),
              RequestBody.fromString("Hello"));
    GetObjectTaggingResponse objectTagging = s3.getObjectTagging(GetObjectTaggingRequest.builder().bucket(bucketName).key("key1").build());
    assertEquals(0, objectTagging.tagSet().size());

    ResponseBytes<GetObjectResponse> object = s3.getObject(
      GetObjectRequest.builder().bucket(bucketName).key("key1").build(),
      ResponseTransformer.toBytes()
    );
    assertNull(object.response().tagCount());
  }

  @LocalS3
  @Test
  void testDeleteObjectTagging(S3Client s3) {
    String bucketName = "my-bucket";
    String key = "key1";

    s3.createBucket(CreateBucketRequest.builder().bucket(bucketName).build());
    s3.putObject(PutObjectRequest.builder().bucket(bucketName).key(key).build(), RequestBody.fromString("Hello"));
    s3.putObjectTagging(PutObjectTaggingRequest.builder().bucket(bucketName).key(key)
      .tagging(Tagging.builder().tagSet(List.of(Tag.builder().key("K1").value("V1").build())).build()).build());

    GetObjectTaggingResponse objectTagging = s3.getObjectTagging(GetObjectTaggingRequest.builder().bucket(bucketName).key(key).build());
    assertEquals(1, objectTagging.tagSet().size());

    DeleteObjectTaggingResponse deleteObjectTaggingResult = s3.deleteObjectTagging(DeleteObjectTaggingRequest.builder().bucket(bucketName).key(key).build());
    assertNull(deleteObjectTaggingResult.versionId());

    objectTagging = s3.getObjectTagging(GetObjectTaggingRequest.builder().bucket(bucketName).key(key).build());
    assertEquals(0, objectTagging.tagSet().size());

    ResponseBytes<GetObjectResponse> object = s3.getObject(
      GetObjectRequest.builder().bucket(bucketName).key(key).build(),
      ResponseTransformer.toBytes()
    );
    assertNull(object.response().tagCount());

    s3.putBucketVersioning(PutBucketVersioningRequest.builder().bucket(bucketName)
      .versioningConfiguration(VersioningConfiguration.builder().status(BucketVersioningStatus.ENABLED).build()).build());
    PutObjectResponse putObjectResult = s3.putObject(PutObjectRequest.builder().bucket(bucketName).key(key).build(), RequestBody.fromString("World"));
    s3.putObjectTagging(PutObjectTaggingRequest.builder().bucket(bucketName).key(key).versionId(putObjectResult.versionId())
      .tagging(Tagging.builder().tagSet(List.of(Tag.builder().key("K1").value("V1").build())).build()).build());
    s3.deleteObjectTagging(DeleteObjectTaggingRequest.builder().bucket(bucketName).key(key).versionId(putObjectResult.versionId()).build());
    objectTagging = s3.getObjectTagging(GetObjectTaggingRequest.builder().bucket(bucketName).key(key).build());
    assertEquals(0, objectTagging.tagSet().size());
    assertEquals(putObjectResult.versionId(), objectTagging.versionId());

    ResponseBytes<GetObjectResponse> object1 = s3.getObject(
      GetObjectRequest.builder().bucket(bucketName).key(key).build(),
      ResponseTransformer.toBytes()
    );
    assertNull(object1.response().tagCount());
  }

  /**
   * Tags beyond the limits of Amazon S3, 10 tags with keys of at most 128 characters and values of at most 256, are
   * refused with {@code InvalidTag}, and the object keeps the tags it has.
   */
  @LocalS3
  @Test
  void refusesTagsBeyondTheLimits(S3Client s3) {
    String bucketName = "tag-limits-bucket";
    String key = "a.txt";
    s3.createBucket(b -> b.bucket(bucketName));
    s3.putObject(b -> b.bucket(bucketName).key(key), RequestBody.fromString("Hello"));

    List<Tag> tooMany = new java.util.ArrayList<>();
    for (int i = 0; i < 11; i++) {
      tooMany.add(Tag.builder().key("k" + i).value("v").build());
    }
    List<List<Tag>> invalid = List.of(tooMany,
        List.of(Tag.builder().key("k".repeat(129)).value("v").build()),
        List.of(Tag.builder().key("k").value("v".repeat(257)).build()),
        List.of(Tag.builder().key("k").value("1").build(), Tag.builder().key("k").value("2").build()));
    for (List<Tag> tags : invalid) {
      S3Exception e = assertThrows(S3Exception.class, () -> s3.putObjectTagging(b -> b.bucket(bucketName).key(key)
          .tagging(t -> t.tagSet(tags))));
      assertEquals(400, e.statusCode());
      assertEquals("InvalidTag", e.awsErrorDetails().errorCode());
    }
    assertEquals(0, s3.getObjectTagging(b -> b.bucket(bucketName).key(key)).tagSet().size());

    List<Tag> atTheLimits = new java.util.ArrayList<>();
    for (int i = 0; i < 10; i++) {
      atTheLimits.add(Tag.builder().key(i + "k".repeat(127)).value("v".repeat(256)).build());
    }
    s3.putObjectTagging(b -> b.bucket(bucketName).key(key).tagging(t -> t.tagSet(atTheLimits)));
    assertEquals(10, s3.getObjectTagging(b -> b.bucket(bucketName).key(key)).tagSet().size());
  }

  /**
   * The tags of an {@code x-amz-tagging} header are answered in the order of their keys, those of a {@code TagSet} in
   * its order, see {@code docs/semantics.md#request-validation}.
   */
  @LocalS3
  @Test
  void answersTheTagsOfAHeaderInTheOrderOfTheirKeys(S3Client s3) {
    String bucketName = "tag-order-bucket";
    s3.createBucket(b -> b.bucket(bucketName));

    // The tags of test_put_obj_with_tags of ceph/s3-tests.
    s3.putObject(b -> b.bucket(bucketName).key("put").tagging("foo=bar&bar"), RequestBody.fromString("Hello"));
    assertEquals("bar=&foo=bar", tagsOf(s3, bucketName, "put"));

    String uploadId = s3.createMultipartUpload(b -> b.bucket(bucketName).key("upload").tagging("z=1&a=2")).uploadId();
    String etag = s3.uploadPart(b -> b.bucket(bucketName).key("upload").uploadId(uploadId).partNumber(1),
        RequestBody.fromString("Hello")).eTag();
    s3.completeMultipartUpload(b -> b.bucket(bucketName).key("upload").uploadId(uploadId)
        .multipartUpload(u -> u.parts(CompletedPart.builder().partNumber(1).eTag(etag).build())));
    assertEquals("a=2&z=1", tagsOf(s3, bucketName, "upload"));

    s3.copyObject(b -> b.sourceBucket(bucketName).sourceKey("put").destinationBucket(bucketName)
        .destinationKey("copy").taggingDirective(TaggingDirective.REPLACE).tagging("y=1&x=2"));
    assertEquals("x=2&y=1", tagsOf(s3, bucketName, "copy"));

    s3.putObjectTagging(b -> b.bucket(bucketName).key("put").tagging(t -> t.tagSet(
        Tag.builder().key("foo").value("bar").build(), Tag.builder().key("bar").value("").build())));
    assertEquals("foo=bar&bar=", tagsOf(s3, bucketName, "put"));
  }

  private static String tagsOf(S3Client s3, String bucketName, String key) {
    return s3.getObjectTagging(b -> b.bucket(bucketName).key(key)).tagSet().stream()
        .map(tag -> tag.key() + "=" + tag.value())
        .collect(Collectors.joining("&"));
  }
}
