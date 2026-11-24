package com.robothy.s3.datatypes.s3vectors;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.util.Optional;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;

/**
 * Represents an S3 Vector Bucket following AWS S3 Vectors API specification.
 * 
 * @see <a href="https://docs.aws.amazon.com/AmazonS3/latest/API/API_CreateVectorBucket.html">CreateVectorBucket API</a>
 */
@Data
@Builder
@AllArgsConstructor
@NoArgsConstructor
@EqualsAndHashCode
public class VectorBucket {

  /**
   * The region that the ARNs of the vector buckets and indexes name; the same one as the ARNs of the S3 Tables API.
   */
  public static final String ARN_REGION = "us-east-1";

  /**
   * The account that the ARNs of the vector buckets and indexes name; the same one as the ARNs of the S3 Tables API.
   */
  public static final String ARN_ACCOUNT_ID = "000000000000";

  /**
   * The prefix of the ARNs of the vector buckets, which the name of the bucket follows.
   */
  public static final String ARN_PREFIX = "arn:aws:s3vectors:" + ARN_REGION + ":" + ARN_ACCOUNT_ID + ":bucket/";

  /**
   * The name of the vector bucket.
   * Must follow S3 bucket naming conventions.
   */
  private String vectorBucketName;

  /**
   * The Amazon Resource Name (ARN) of the vector bucket.
   * See {@code docs/apis.md#supported-amazon-s3-vectors-apis}.
   */
  @JsonProperty("vectorBucketArn")
  private String arn;

  /**
   * The creation time of the vector bucket.
   */
  private Instant creationTime;

  /**
   * Optional encryption configuration for the vector bucket.
   * If null, the bucket uses default encryption settings.
   */
  private EncryptionConfiguration encryptionConfiguration;

  /**
   * Get the encryption configuration for this vector bucket.
   * 
   * @return Optional encryption configuration
   */
  public Optional<EncryptionConfiguration> getEncryptionConfiguration() {
    return Optional.ofNullable(encryptionConfiguration);
  }

  /**
   * Generate the ARN for a vector bucket name.
   * 
   * @param bucketName the name of the vector bucket
   * @return the ARN string
   */
  public static String generateArn(String bucketName) {
    return ARN_PREFIX + bucketName;
  }
}
