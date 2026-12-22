package com.robothy.s3.rest.assertions;


import com.robothy.s3.core.exception.S3ErrorCode;
import com.robothy.s3.core.exception.LocalS3RequestException;
import com.robothy.netty.http.RouterHttpRequest;
import com.robothy.s3.core.assertions.UploadAssertions;
import com.robothy.s3.core.exception.LocalS3InvalidArgumentException;
import com.robothy.s3.datatypes.Tagging;
import com.robothy.s3.rest.constants.AmzHeaderNames;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * HTTP requests related assertions.
 */
public class RequestAssertions {

  /**
   * Assert that the request provided the bucket name in path variable.
   *
   * @param request HTTP request.
   * @return the bucket name.
   */
  public static String assertBucketNameProvided(RouterHttpRequest request) {
    return request.parameter("bucket")
        .orElseThrow(() -> new LocalS3RequestException(S3ErrorCode.InvalidRequest, "Bucket name must be provided in request path. " +
            "You may need to make the Amazon S3 client using path style via 'AmazonS3ClientBuilder#withPathStyleAccessEnabled(true)' " +
            "or ClientConfiguration()#withDisableHostPrefixInjection(true)."));
  }

  /**
   * Assert that the object key in provided in the request.
   *
   * @param request HTTP request.
   * @return the object key.
   */
  public static String assertObjectKeyProvided(RouterHttpRequest request) {
    return request.parameter("key")
        .orElseThrow(() -> new LocalS3RequestException(S3ErrorCode.InvalidRequest, "The object key is required."));
  }

  /**
   * Fetch the user provided delimiter. An empty delimiter ({@code delimiter=}) means "no grouping"
   * in S3, so it is normalized to empty.
   *
   * @param request HTTP request.
   * @return fetched delimiter, or empty if absent or blank.
   */
  public static Optional<String> assertDelimiterIsValid(RouterHttpRequest request) {
    return request.parameter("delimiter").filter(delimiter -> !delimiter.isEmpty());
  }

  /**
   * Assert the value of encoding-type is "url".
   *
   * @param request HTTP request.
   * @return fetched encoding type or null.
   */
  public static Optional<String> assertEncodingTypeIsValid(RouterHttpRequest request) {
    return request.parameter("encoding-type").map(encodingType -> {
      if (!"url".equalsIgnoreCase(encodingType)) {
        throw new LocalS3InvalidArgumentException("encoding-type", encodingType, "Invalid Encoding Method specified in Request");
      }
      return encodingType;
    });
  }

  /**
   * The number of keys that a listing returns when {@code max-keys} isn't given, and the most it ever returns.
   */
  public static final int DEFAULT_MAX_KEYS = 1000;

  /**
   * Assert that {@code max-keys} is a number and not negative, and cap it at
   * {@linkplain #DEFAULT_MAX_KEYS}, the most keys that a listing of Amazon S3 returns. A larger value is
   * accepted and capped rather than rejected, like Amazon S3 does: a listing "might contain fewer keys, but
   * will never contain more".
   *
   * @param request HTTP request.
   * @return the number of keys to return at most; {@linkplain #DEFAULT_MAX_KEYS} if the request doesn't ask.
   * @throws LocalS3InvalidArgumentException if {@code max-keys} isn't a number, or is negative.
   */
  public static int assertMaxKeysIsValid(RouterHttpRequest request) {
    return assertListingLimitIsValid(request, "max-keys");
  }

  /**
   * Assert that {@code max-uploads} is a number and not negative, and cap it at {@linkplain #DEFAULT_MAX_KEYS},
   * like {@linkplain #assertMaxKeysIsValid(RouterHttpRequest)}.
   *
   * @param request HTTP request.
   * @return the number of uploads to return at most; {@linkplain #DEFAULT_MAX_KEYS} if the request doesn't ask.
   * @throws LocalS3InvalidArgumentException if {@code max-uploads} isn't a number, or is negative.
   */
  public static int assertMaxUploadsIsValid(RouterHttpRequest request) {
    return assertListingLimitIsValid(request, "max-uploads");
  }

  private static int assertListingLimitIsValid(RouterHttpRequest request, String name) {
    String limit = request.parameter(name).orElse(null);
    if (limit == null) {
      return DEFAULT_MAX_KEYS;
    }

    int value;
    try {
      value = Integer.parseInt(limit.trim());
    } catch (NumberFormatException _) {
      throw invalidListingLimit(name, limit);
    }
    if (value < 0) {
      throw invalidListingLimit(name, limit);
    }
    return Math.min(DEFAULT_MAX_KEYS, value);
  }

  private static LocalS3InvalidArgumentException invalidListingLimit(String name, String limit) {
    return new LocalS3InvalidArgumentException(name, limit,
        "Argument " + name + " must be an integer between 0 and " + Integer.MAX_VALUE);
  }

  /**
   * Assert the provided part number is valid. Between 1~10000.
   *
   * @param request HTTP request.
   * @return the fetched part number.
   */
  public static int assertPartNumberIsValid(RouterHttpRequest request) {
    String partNumber = request.parameter("partNumber").orElseThrow(
        () -> new LocalS3InvalidArgumentException("partNumber", null, "Part number is required."));
    int number;
    try {
      number = Integer.parseInt(partNumber.trim());
    } catch (NumberFormatException _) {
      throw new LocalS3InvalidArgumentException("partNumber", partNumber,
          "Part number must be an integer between " + UploadAssertions.MIN_PART_NUMBER + " and "
              + UploadAssertions.MAX_PART_NUMBER + ", inclusive.");
    }
    // The range is defined by the core services, which check it as well.
    return UploadAssertions.assertPartNumberIsValid(number);
  }

  /**
   * Assert that the {@code partNumber} query parameter, if the request carries one, is valid.
   *
   * @param request HTTP request.
   * @return the part number; {@code null} if the request carries none.
   */
  public static Integer assertPartNumberIsValidIfPresent(RouterHttpRequest request) {
    return request.parameter("partNumber").isPresent() ? assertPartNumberIsValid(request) : null;
  }

  /**
   * Assert that a read, GetObject or HeadObject, carries no {@code x-amz-server-side-encryption}: the header is for
   * writes only, and Amazon S3 rejects a read that sends it. A read of an object encrypted with SSE-S3 or SSE-KMS needs
   * no header at all; one encrypted with SSE-C sends the {@code x-amz-server-side-encryption-customer-*} ones.
   *
   * @param request HTTP request.
   */
  public static void assertNoServerSideEncryptionForRead(RouterHttpRequest request) {
    Optional<String> encryption = request.header(AmzHeaderNames.X_AMZ_SERVER_SIDE_ENCRYPTION);
    if (encryption.isPresent()) {
      throw new LocalS3InvalidArgumentException(AmzHeaderNames.X_AMZ_SERVER_SIDE_ENCRYPTION, encryption.get(),
          "x-amz-server-side-encryption header is not supported for this operation.");
    }
  }

  /**
   * Assert that the uploadId is in the query parameters.
   *
   * @param request HTTP request.
   * @return fetched upload ID.
   */
  public static String assertUploadIdIsProvided(RouterHttpRequest request) {
    return request.parameter("uploadId").orElseThrow(
        () -> new LocalS3InvalidArgumentException("uploadId", null, "Upload ID is required."));
  }

  /**
   * Assert that the user-defined metadata header is valid.
   *
   * @param userMetaHeaderName the user-defined object metadata header name.
   * @return the user-defined object metadata name without "x-amz-meta-" prefix.
   */
  public static String assertUserMetadataHeaderIsValid(String userMetaHeaderName) {
    if (!userMetaHeaderName.startsWith(AmzHeaderNames.X_AMZ_META_PREFIX)
        || userMetaHeaderName.length() == AmzHeaderNames.X_AMZ_META_PREFIX.length()) {
      throw new LocalS3InvalidArgumentException(userMetaHeaderName, null,
          "Invalid user-defined object metadata key: " + userMetaHeaderName + ".");
    }
    return userMetaHeaderName.substring(AmzHeaderNames.X_AMZ_META_PREFIX.length()).toLowerCase(Locale.ROOT);
  }

  /**
   * Assert that a {@code Tagging} document has a {@code TagSet}. An empty one removes the tags, so a document of another
   * kind, which is read as a {@code Tagging} without any, must not be taken for it.
   *
   * @param tagging the document; {@code null} for an empty root element.
   * @return the document.
   */
  public static Tagging assertTagSetProvided(Tagging tagging) {
    if (tagging == null || tagging.getTagSets() == null) {
      throw new LocalS3RequestException(S3ErrorCode.MalformedXML);
    }
    return tagging;
  }

  /**
   * Assert that the HTTP request doesn't have the parameter, or the parameter is integer.
   */
  public static Integer assertIntegerParameterOrNull(RouterHttpRequest request, String queryParam) {
    List<String> values = request.getParams().get(queryParam);
    if (null == values || values.isEmpty()) {
      return null;
    }

    try {
      return Integer.parseInt(values.getFirst());
    } catch (NumberFormatException _) {
      throw new LocalS3InvalidArgumentException(queryParam, values.getFirst(),
          "Provided " + queryParam + " not an integer or within integer range");
    }
  }
}
