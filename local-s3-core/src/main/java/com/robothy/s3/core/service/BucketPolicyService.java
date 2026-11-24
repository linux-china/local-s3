package com.robothy.s3.core.service;

import com.robothy.s3.core.assertions.BucketAssertions;
import com.robothy.s3.core.exception.LocalS3RequestException;
import com.robothy.s3.core.exception.S3ErrorCode;
import com.robothy.s3.core.model.internal.BucketMetadata;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * See {@code docs/semantics.md#stored-not-applied}.
 */
public interface BucketPolicyService extends LocalS3MetadataApplicable {

  default String getBucketPolicy(String bucketName) {
    return withBucketReadLock(bucketName, () -> {
      return BucketAssertions.assertBucketPolicyExist(localS3Metadata(), bucketName);
    });
  }

  default void putBucketPolicy(String bucketName, String policyJson) {
    assertWellFormedPolicy(policyJson);
    changeBucket(bucketName, () -> {
      BucketMetadata bucketMetadata = BucketAssertions.assertBucketExists(localS3Metadata(), bucketName);
      bucketMetadata.setPolicy(policyJson);
    });
  }

  default void deleteBucketPolicy(String bucketName) {
    changeBucket(bucketName, () -> {
      BucketMetadata bucketMetadata = BucketAssertions.assertBucketExists(localS3Metadata(), bucketName);
      bucketMetadata.setPolicy(null);
    });
  }

  /**
   * Only the shape is checked, so that a broken policy fails like on Amazon S3; the statements themselves aren't
   * validated because LocalS3 doesn't enforce them.
   */
  private static void assertWellFormedPolicy(String policyJson) {
    JsonNode policy;
    try {
      policy = policyJson == null ? null : PolicyJson.MAPPER.readTree(policyJson);
    } catch (JacksonException e) {
      throw new LocalS3RequestException(S3ErrorCode.MalformedPolicy);
    }
    JsonNode statement = policy == null || !policy.isObject() ? null : policy.get("Statement");
    if (statement == null || !(statement.isObject() || statement.isArray())) {
      throw new LocalS3RequestException(S3ErrorCode.MalformedPolicy);
    }
  }

  final class PolicyJson {
    private static final JsonMapper MAPPER = JsonMapper.builderWithJackson2Defaults().build();

    private PolicyJson() {
    }
  }

}
