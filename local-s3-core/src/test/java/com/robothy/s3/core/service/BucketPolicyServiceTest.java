package com.robothy.s3.core.service;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import com.robothy.s3.core.exception.BucketNotExistException;
import com.robothy.s3.core.exception.BucketPolicyNotExistException;
import com.robothy.s3.core.exception.LocalS3RequestException;
import com.robothy.s3.core.exception.S3ErrorCode;
import com.robothy.s3.core.model.Bucket;
import com.robothy.s3.core.model.internal.LocalS3Metadata;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class BucketPolicyServiceTest extends LocalS3ServiceTestBase {

  @ParameterizedTest
  @MethodSource("bucketServices")
  void bucketPolicy(BucketService bucketService) {

    assertThrows(BucketNotExistException.class, () -> bucketService.getBucketPolicy("not-exist-bucket"));
    Bucket bucket = bucketService.createBucket("my-bucket");
    assertThrows(BucketPolicyNotExistException.class, () -> bucketService.getBucketPolicy(bucket.getName()));
    String policyJson = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":\"*\",\"Action\":\"s3:GetObject\",\"Resource\":\"arn:aws:s3:::my-bucket/*\"}]}";
    bucketService.putBucketPolicy(bucket.getName(), policyJson);
    String bucketPolicy = bucketService.getBucketPolicy(bucket.getName());
    assertEquals(policyJson, bucketPolicy);

    assertThrows(BucketNotExistException.class, () -> bucketService.deleteBucketPolicy("not-exist-policy"));
    assertDoesNotThrow(() -> bucketService.deleteBucketPolicy(bucket.getName()));
    assertThrows(BucketPolicyNotExistException.class, () -> bucketService.getBucketPolicy(bucket.getName()));
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "not json at all", "{\"Statement\": \"notalist\"", "[]", "{}",
      "{\"Statement\": \"notalist\"}", "{\"Statement\": null}"})
  void rejectsMalformedPolicy(String policyJson) {
    BucketService bucketService = DefaultBucketService.create(new LocalS3Metadata());
    bucketService.createBucket("my-bucket");
    LocalS3RequestException e = assertThrows(LocalS3RequestException.class,
        () -> bucketService.putBucketPolicy("my-bucket", policyJson));
    assertEquals(S3ErrorCode.MalformedPolicy, e.getS3ErrorCode());
    assertThrows(BucketPolicyNotExistException.class, () -> bucketService.getBucketPolicy("my-bucket"));
  }

}
