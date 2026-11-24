package com.robothy.s3.core.util;

import com.robothy.s3.core.exception.vectors.LocalS3VectorException;
import com.robothy.s3.core.exception.vectors.LocalS3VectorErrorType;

/**
 * Utility class for handling S3 Vectors ARNs.
 */
public class S3VectorsArnUtils {

  private static final String SERVICE = "s3vectors";

  private static final String BUCKET_RESOURCE = "bucket/";

  private static final String LEGACY_PREFIX = "arn:aws:s3vectors:::vector-bucket/";

  /**
   * Resolve vector bucket name from either bucketName or bucketArn.
   * Follows the priority: bucketName takes precedence over bucketArn.
   * 
   * @param bucketName the vector bucket name (optional)
   * @param bucketArn the vector bucket ARN (optional)
   * @return resolved bucket name
   * @throws LocalS3VectorException if both parameters are null/empty or ARN format is invalid
   */
  public static String resolveBucketName(String bucketName, String bucketArn) {
    if (bucketName != null && !bucketName.trim().isEmpty()) {
      return bucketName.trim();
    }
    
    if (bucketArn != null && !bucketArn.trim().isEmpty()) {
      return extractBucketNameFromArn(bucketArn);
    }
    
    throw new LocalS3VectorException(LocalS3VectorErrorType.INVALID_REQUEST, 
        "Either vectorBucketName or vectorBucketArn must be provided");
  }

  /**
   * Extract bucket name from vector bucket ARN, see {@code docs/apis.md#supported-amazon-s3-vectors-apis}.
   */
  public static String extractBucketNameFromArn(String arn) {
    String path = resourcePath(arn);
    if (path == null) {
      throw new LocalS3VectorException(LocalS3VectorErrorType.INVALID_REQUEST,
          "Invalid vector bucket ARN format");
    }
    return path;
  }

  /**
   * Extract bucket name and index name from index ARN, see {@code docs/apis.md#supported-amazon-s3-vectors-apis}.
   *
   * @return Array with [bucketName, indexName]
   */
  public static String[] extractFromIndexArn(String arn) {
    String path = resourcePath(arn);
    if (path == null) {
      throw new LocalS3VectorException(LocalS3VectorErrorType.INVALID_REQUEST,
          "Invalid index ARN format");
    }

    String[] parts = path.split("/index/");
    if (parts.length != 2) {
      throw new LocalS3VectorException(LocalS3VectorErrorType.INVALID_REQUEST,
          "Invalid index ARN format");
    }

    // Check for extra segments after the index name
    if (parts[1].contains("/")) {
      throw new LocalS3VectorException(LocalS3VectorErrorType.INVALID_REQUEST,
          "Invalid index ARN format");
    }

    return new String[]{parts[0], parts[1]};
  }

  /**
   * What follows {@code bucket/} in an ARN of the AWS shape, or {@code vector-bucket/} in one of the shape LocalS3 handed
   * out before 2.5, which clients may have kept; {@code null} if the ARN is neither. The partition, region and account
   * aren't checked, as for the ARNs of S3 Tables: a test double has no business rejecting a client over them.
   */
  private static String resourcePath(String arn) {
    if (arn == null) {
      return null;
    }
    if (arn.startsWith(LEGACY_PREFIX)) {
      return arn.substring(LEGACY_PREFIX.length());
    }
    String[] parts = arn.split(":", 6);
    if (parts.length != 6 || !"arn".equals(parts[0]) || !SERVICE.equals(parts[2])
        || !parts[5].startsWith(BUCKET_RESOURCE)) {
      return null;
    }
    return parts[5].substring(BUCKET_RESOURCE.length());
  }
}
