package com.robothy.s3.rest.handler;

import com.robothy.netty.http.RouterHttpRequest;
import com.robothy.netty.http.RouterHttpRequestHandler;
import com.robothy.netty.http.RouterHttpResponse;
import com.robothy.s3.core.exception.LocalS3InvalidArgumentException;
import com.robothy.s3.core.model.answers.GetPartAns;
import com.robothy.s3.core.model.request.Range;
import com.robothy.s3.core.service.ObjectService;
import com.robothy.s3.datatypes.enums.StorageClass;
import com.robothy.s3.rest.assertions.RequestAssertions;
import com.robothy.s3.rest.constants.AmzHeaderNames;
import com.robothy.s3.rest.netty.StreamingRouterHttpResponse;
import com.robothy.s3.rest.service.ServiceFactory;
import com.robothy.s3.rest.utils.ByteBufUtils;
import com.robothy.s3.rest.utils.ChecksumHeaders;
import com.robothy.s3.rest.utils.ResponseUtils;
import com.robothy.s3.rest.utils.ServerSideEncryptionHeaders;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpResponseStatus;
import java.util.Objects;

/**
 * <a href="https://docs.aws.amazon.com/AmazonS3/latest/API/API_GetPart.html">GetPart</a>, see
 * {@code docs/semantics.md#reading-a-part-of-an-upload}.
 */
class GetPartController implements RouterHttpRequestHandler {

  private final ObjectService objectService;

  GetPartController(ServiceFactory serviceFactory) {
    this.objectService = serviceFactory.getInstance(ObjectService.class);
  }

  @Override
  public void handle(RouterHttpRequest request, RouterHttpResponse response) throws Exception {
    String bucket = RequestAssertions.assertBucketNameProvided(request);
    String key = RequestAssertions.assertObjectKeyProvided(request);
    String uploadId = RequestAssertions.assertUploadIdIsProvided(request);
    Integer partNumber = RequestAssertions.assertPartNumberIsValidIfPresent(request);
    if (Objects.isNull(partNumber)) {
      throw new LocalS3InvalidArgumentException("partNumber", null, "Part number is required.");
    }
    RequestAssertions.assertNoServerSideEncryptionForRead(request);
    Range range = request.header(HttpHeaderNames.RANGE.toString()).flatMap(Range::tryParse).orElse(null);

    GetPartAns part = objectService.getPart(bucket, key, uploadId, partNumber, range);

    if (response instanceof StreamingRouterHttpResponse streamingResponse) {
      streamingResponse.stream(part.getContent());
    } else {
      response.write(ByteBufUtils.fromInputStream(part.getContent()));
    }
    if (Objects.nonNull(part.getContentRange())) {
      response.status(HttpResponseStatus.PARTIAL_CONTENT)
          .putHeader(HttpHeaderNames.CONTENT_RANGE.toString(), part.getContentRange());
    } else {
      response.status(HttpResponseStatus.OK);
    }
    response.putHeader(HttpHeaderNames.CONTENT_LENGTH.toString(), part.getSize())
        .putHeader(HttpHeaderNames.ACCEPT_RANGES.toString(), "bytes")
        .putHeader(AmzHeaderNames.X_AMZ_MULTIPART_UPLOAD_STATUS, part.isCompleted() ? "COMPLETED" : "IN_PROGRESS");
    if (Objects.nonNull(part.getEtag())) {
      ResponseUtils.addETag(response, part.getEtag());
    }
    ResponseUtils.putHeaderIfPresent(response, AmzHeaderNames.X_AMZ_VERSION_ID, part.getVersionId());
    // Answered only for a storage class other than STANDARD, like GetObject.
    if (part.getStorageClass() != StorageClass.STANDARD) {
      ResponseUtils.putHeaderIfPresent(response, AmzHeaderNames.X_AMZ_STORAGE_CLASS, part.getStorageClass());
    }
    ServerSideEncryptionHeaders.addHeaders(response, part.getServerSideEncryption(), false);
    if (ChecksumHeaders.isChecksumModeEnabled(request)) {
      ChecksumHeaders.addHeaders(response, part.getChecksum());
    }
    ResponseUtils.addCommonHeaders(response);
  }

}
