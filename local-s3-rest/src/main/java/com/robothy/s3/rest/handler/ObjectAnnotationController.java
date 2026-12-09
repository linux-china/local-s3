package com.robothy.s3.rest.handler;

import com.robothy.netty.http.RouterHttpRequest;
import com.robothy.netty.http.RouterHttpResponse;
import com.robothy.s3.core.model.answers.ListObjectAnnotationsAns;
import com.robothy.s3.core.model.answers.ObjectAnnotationAns;
import com.robothy.s3.core.model.internal.ObjectAnnotation;
import com.robothy.s3.core.model.request.ListObjectAnnotationsOptions;
import com.robothy.s3.core.model.request.PutObjectAnnotationOptions;
import com.robothy.s3.core.service.ObjectAnnotationService;
import com.robothy.s3.core.service.ObjectService;
import com.robothy.s3.rest.assertions.RequestAssertions;
import com.robothy.s3.rest.constants.AmzHeaderNames;
import com.robothy.s3.rest.model.request.DecodedAmzRequestBody;
import com.robothy.s3.rest.model.response.ListObjectAnnotationsOutput;
import com.robothy.s3.rest.model.response.PutObjectAnnotationOutput;
import com.robothy.s3.rest.service.ServiceFactory;
import com.robothy.s3.rest.utils.ChecksumHeaders;
import com.robothy.s3.rest.utils.RequestUtils;
import com.robothy.s3.rest.utils.ResponseUtils;
import com.robothy.s3.rest.utils.XmlUtils;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * The object annotation operations; see {@code docs/semantics.md#object-annotations}.
 */
class ObjectAnnotationController {

  private static final String ANNOTATION_NAME = "annotationName";

  private final ObjectAnnotationService annotationService;

  ObjectAnnotationController(ServiceFactory serviceFactory) {
    this.annotationService = serviceFactory.getInstance(ObjectService.class);
  }

  void put(RouterHttpRequest request, RouterHttpResponse response) throws Exception {
    String bucketName = RequestAssertions.assertBucketNameProvided(request);
    String key = RequestAssertions.assertObjectKeyProvided(request);
    DecodedAmzRequestBody body = RequestUtils.getBody(request);
    byte[] payload;
    try (InputStream in = body.getDecodedBody()) {
      // One byte more than an annotation may have is enough to reject a larger one without buffering all of it.
      payload = in.readNBytes(ObjectAnnotationService.MAX_PAYLOAD_BYTES + 1);
      // Read to its end, so that the trailing checksum of an aws-chunked body is known; a payload that is too large is
      // rejected before its checksum is verified, so it needn't be.
      if (payload.length <= ObjectAnnotationService.MAX_PAYLOAD_BYTES) {
        in.transferTo(OutputStream.nullOutputStream());
      }
    }

    ObjectAnnotationAns ans = annotationService.putObjectAnnotation(bucketName, key,
        PutObjectAnnotationOptions.builder()
            .versionId(request.parameter("versionId").orElse(null))
            .name(request.parameter(ANNOTATION_NAME).orElse(null))
            .payload(payload)
            .contentMd5(RequestUtils.contentMd5(request))
            .checksum(ChecksumHeaders.fromRequest(request, body))
            .objectIfMatch(request.header(AmzHeaderNames.X_AMZ_OBJECT_IF_MATCH).orElse(null))
            .build());

    ObjectAnnotation annotation = ans.getAnnotation();
    ResponseUtils.addCommonHeaders(response)
        .status(HttpResponseStatus.OK)
        .write(XmlUtils.toXml(PutObjectAnnotationOutput.builder()
            .key(key)
            .annotationName(ans.getName())
            .build()));
    ResponseUtils.addETag(response, annotation.getEtag());
    ChecksumHeaders.addHeaders(response, annotation.getChecksum());
    ResponseUtils.putHeaderIfPresent(response, AmzHeaderNames.X_AMZ_OBJECT_VERSION_ID, ans.getVersionId());
    response.putHeader(AmzHeaderNames.X_AMZ_SERVER_SIDE_ENCRYPTION, ans.getServerSideEncryption());
  }

  /**
   * Whether the head of a request is of a {@code PutObjectAnnotation} that declares a payload larger than an annotation
   * may have, which is rejected before its body is received; see {@code docs/semantics.md#object-annotations}.
   */
  static boolean declaresTooLargePayload(RouterHttpRequest head) {
    if (!HttpMethod.PUT.equals(head.getMethod()) || head.parameter("annotation").isEmpty()) {
      return false;
    }
    boolean awsChunked = head.header(AmzHeaderNames.X_AMZ_CONTENT_SHA256).orElse("").trim().startsWith("STREAMING-");
    String length = head.header(awsChunked ? AmzHeaderNames.X_AMZ_DECODED_CONTENT_LENGTH
        : HttpHeaderNames.CONTENT_LENGTH.toString()).orElse(null);
    try {
      return Objects.nonNull(length) && Long.parseLong(length.trim()) > ObjectAnnotationService.MAX_PAYLOAD_BYTES;
    } catch (NumberFormatException _) {
      // An invalid length is rejected where the request is decoded or handled.
      return false;
    }
  }

  void get(RouterHttpRequest request, RouterHttpResponse response) {
    String bucketName = RequestAssertions.assertBucketNameProvided(request);
    String key = RequestAssertions.assertObjectKeyProvided(request);
    ObjectAnnotationAns ans = annotationService.getObjectAnnotation(bucketName, key,
        request.parameter("versionId").orElse(null), request.parameter(ANNOTATION_NAME).orElse(null));

    ObjectAnnotation annotation = ans.getAnnotation();
    ResponseUtils.addCommonHeaders(response)
        .status(HttpResponseStatus.OK)
        .write(ans.getPayload());
    response.putHeader(HttpHeaderNames.CONTENT_TYPE.toString(), "text/plain; charset=utf-8");
    response.putHeader(HttpHeaderNames.LAST_MODIFIED.toString(),
        ResponseUtils.toRfc1123DateTime(annotation.getLastModified()));
    ResponseUtils.addETag(response, annotation.getEtag());
    if (ChecksumHeaders.isChecksumModeEnabled(request)) {
      ChecksumHeaders.addHeaders(response, annotation.getChecksum());
    }
    ResponseUtils.putHeaderIfPresent(response, AmzHeaderNames.X_AMZ_OBJECT_VERSION_ID, ans.getVersionId());
    response.putHeader(AmzHeaderNames.X_AMZ_SERVER_SIDE_ENCRYPTION, ans.getServerSideEncryption());
  }

  void list(RouterHttpRequest request, RouterHttpResponse response) {
    String bucketName = RequestAssertions.assertBucketNameProvided(request);
    String key = RequestAssertions.assertObjectKeyProvided(request);
    String prefix = request.parameter("annotation-prefix").orElse(null);
    Integer maxResults = RequestAssertions.assertIntegerParameterOrNull(request, "max-annotation-results");
    String continuationToken = request.parameter("continuation-token").orElse(null);
    ListObjectAnnotationsAns ans = annotationService.listObjectAnnotations(bucketName, key,
        ListObjectAnnotationsOptions.builder()
            .versionId(request.parameter("versionId").orElse(null))
            .prefix(prefix)
            .maxResults(maxResults)
            .continuationToken(continuationToken)
            .build());

    List<ListObjectAnnotationsOutput.AnnotationEntry> entries = ans.getAnnotations().stream()
        .map(entry -> ListObjectAnnotationsOutput.AnnotationEntry.builder()
            .annotationName(entry.name())
            .lastModified(Instant.ofEpochMilli(entry.annotation().getLastModified()))
            .etag(ResponseUtils.quoteEtag(entry.annotation().getEtag()))
            .checksumAlgorithm(Objects.isNull(entry.annotation().getChecksum()) ? null
                : List.of(entry.annotation().getChecksum().getAlgorithm()))
            .size(entry.annotation().getSize())
            .build())
        .toList();
    ListObjectAnnotationsOutput output = ListObjectAnnotationsOutput.builder()
        .annotations(entries)
        .bucket(bucketName)
        .key(key)
        .annotationPrefix(prefix)
        .maxAnnotationResults(Objects.requireNonNullElse(maxResults, ObjectAnnotationService.MAX_ANNOTATIONS))
        .annotationCount(entries.size())
        .continuationToken(continuationToken)
        .nextContinuationToken(ans.getNextContinuationToken())
        .build();
    ResponseUtils.addCommonHeaders(response)
        .status(HttpResponseStatus.OK)
        .write(XmlUtils.toXml(output));
    ResponseUtils.putHeaderIfPresent(response, AmzHeaderNames.X_AMZ_OBJECT_VERSION_ID, ans.getVersionId());
  }

  void delete(RouterHttpRequest request, RouterHttpResponse response) {
    String bucketName = RequestAssertions.assertBucketNameProvided(request);
    String key = RequestAssertions.assertObjectKeyProvided(request);
    String versionId = annotationService.deleteObjectAnnotation(bucketName, key,
        request.parameter("versionId").orElse(null), request.parameter(ANNOTATION_NAME).orElse(null),
        request.header(AmzHeaderNames.X_AMZ_OBJECT_IF_MATCH).orElse(null),
        RequestUtils.isBypassGovernanceRetention(request));

    ResponseUtils.addCommonHeaders(response)
        .status(HttpResponseStatus.NO_CONTENT);
    ResponseUtils.putHeaderIfPresent(response, AmzHeaderNames.X_AMZ_OBJECT_VERSION_ID, versionId);
  }

}
