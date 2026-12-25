package com.robothy.s3.rest.handler;

import com.robothy.s3.rest.utils.ChecksumHeaders;
import com.robothy.s3.rest.model.response.ChecksumElements;
import com.robothy.s3.core.model.request.RequestChecksum;
import com.robothy.s3.datatypes.enums.CheckSumAlgorithm;
import com.robothy.s3.datatypes.enums.ChecksumType;
import com.robothy.s3.core.exception.LocalS3InvalidArgumentException;
import com.robothy.s3.core.exception.LocalS3RequestException;
import com.robothy.s3.core.exception.S3ErrorCode;
import com.robothy.s3.rest.model.request.CompletedPart;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import com.robothy.netty.http.RouterHttpRequest;
import com.robothy.netty.http.RouterHttpResponse;
import com.robothy.s3.core.model.answers.CompleteMultipartUploadAns;
import com.robothy.s3.core.model.request.CompleteMultipartUploadPartOption;
import com.robothy.s3.core.service.CompleteMultipartUploadService;
import com.robothy.s3.core.service.ObjectService;
import com.robothy.s3.rest.assertions.RequestAssertions;
import com.robothy.s3.rest.constants.AmzHeaderNames;
import com.robothy.s3.rest.model.request.CompleteMultipartUpload;
import com.robothy.s3.rest.LocalS3Config;
import com.robothy.s3.rest.model.response.CompleteMultipartUploadResult;
import com.robothy.s3.rest.netty.ConnectionSchemes;
import com.robothy.s3.rest.service.MultipartUploadPolicy;
import com.robothy.s3.rest.service.ServiceFactory;
import com.robothy.s3.rest.utils.RequestUtils;
import com.robothy.s3.rest.utils.ResponseUtils;
import com.robothy.s3.rest.utils.ServerSideEncryptionHeaders;
import com.robothy.s3.rest.netty.RequestBodies;
import io.netty.handler.codec.http.HttpResponseStatus;
import java.io.InputStream;
import java.util.List;

class CompleteMultipartUploadController extends ObjectHttpRequestHandler {

  private final CompleteMultipartUploadService uploadService;

  private final MultipartUploadPolicy multipartUploadPolicy;

  // A port that answers both HTTP and HTTPS is told by the request, see ConnectionSchemes.
  private final String defaultScheme;

  CompleteMultipartUploadController(ServiceFactory serviceFactory) {
    super(serviceFactory);
    this.uploadService = serviceFactory.getInstance(ObjectService.class);
    // A router built from a bare service factory, e.g. in a test, applies the default policy.
    this.multipartUploadPolicy = serviceFactory.containsInstance(MultipartUploadPolicy.class)
        ? serviceFactory.getInstance(MultipartUploadPolicy.class)
        : MultipartUploadPolicy.of(true);
    this.defaultScheme = serviceFactory.containsInstance(LocalS3Config.class)
        && serviceFactory.getInstance(LocalS3Config.class).tlsEnabled()
        ? ConnectionSchemes.HTTPS : ConnectionSchemes.HTTP;
  }

  @Override
  public void handle(RouterHttpRequest request, RouterHttpResponse response) throws Exception {
    String bucket = RequestAssertions.assertBucketNameProvided(request);
    String key = RequestAssertions.assertObjectKeyProvided(request);
    String uploadId = RequestAssertions.assertUploadIdIsProvided(request);

    RequestChecksum expectedChecksum = ChecksumHeaders.fromHeaders(request);
    ChecksumType expectedChecksumType = ChecksumHeaders.type(request);
    Long expectedObjectSize = expectedObjectSize(request);
    CompleteMultipartUploadAns completeMultipartUploadAns;
    try(InputStream in = RequestBodies.inputStream(request.getBody())) {
      CompleteMultipartUpload completeMultipartUpload = xmlMapper.readValue(in, CompleteMultipartUpload.class);
      // S3 rejects a request that lists no part, or a part without its number, as malformed XML.
      if (completeMultipartUpload == null || completeMultipartUpload.getParts() == null
          || completeMultipartUpload.getParts().isEmpty()
          || completeMultipartUpload.getParts().stream()
          .anyMatch(part -> part == null || part.getPartNumber() == null)) {
        throw new LocalS3RequestException(S3ErrorCode.MalformedXML);
      }
      List<CompleteMultipartUploadPartOption> parts = completeMultipartUpload.getParts().stream().map(part -> CompleteMultipartUploadPartOption.builder()
                  .etag(part.getEtag())
                  .partNumber(part.getPartNumber())
                  .checksums(partChecksums(part))
                  .build())
              .toList();
      completeMultipartUploadAns = uploadService.completeMultipartUpload(bucket, key, uploadId, parts,
          multipartUploadPolicy.minimumPartSize(), multipartUploadPolicy.compositeEtags(),
          RequestUtils.extractPreconditions(request), expectedChecksum, expectedChecksumType, expectedObjectSize);
    }

    CompleteMultipartUploadResult result = CompleteMultipartUploadResult.builder()
        .bucket(bucket)
        .key(key)
        .etag(ResponseUtils.quoteEtag(completeMultipartUploadAns.getEtag()))
        .location(ResponseUtils.objectUrl(request, defaultScheme, bucket, key, isPathStyle(request, key)))
        .checksum(ChecksumElements.of(completeMultipartUploadAns.getChecksum()))
        .build();
    response.status(HttpResponseStatus.OK)
        .write(xmlMapper.writeValueAsString(result));
    ResponseUtils.putWrittenVersionId(response, completeMultipartUploadAns.getVersionId());
    ResponseUtils.putExpiration(response, completeMultipartUploadAns.getExpiration());
    ServerSideEncryptionHeaders.addHeaders(response, completeMultipartUploadAns.getServerSideEncryption(), false);

    ResponseUtils.addDateHeader(response);
    ResponseUtils.addAmzRequestId(response);
    ResponseUtils.addServerHeader(response);
  }

  // The router takes the key of a virtual-hosted request as its whole path, so only that request has a path of
  // "/" + key; a path-style one has the bucket before it.
  private static boolean isPathStyle(RouterHttpRequest request, String key) {
    return !Objects.toString(request.getPath(), "").equals("/" + key);
  }

  private static Long expectedObjectSize(RouterHttpRequest request) {
    String value = request.header(AmzHeaderNames.X_AMZ_MP_OBJECT_SIZE).orElse(null);
    if (Objects.isNull(value)) {
      return null;
    }
    long size;
    try {
      size = Long.parseLong(value.trim());
    } catch (NumberFormatException _) {
      size = -1;
    }
    if (size < 0) {
      throw new LocalS3InvalidArgumentException(AmzHeaderNames.X_AMZ_MP_OBJECT_SIZE, value,
          "The object size must be a non-negative number of bytes.");
    }
    return size;
  }

  private static Map<CheckSumAlgorithm, String> partChecksums(CompletedPart part) {
    Map<CheckSumAlgorithm, String> checksums = new EnumMap<>(CheckSumAlgorithm.class);
    putIfPresent(checksums, CheckSumAlgorithm.CRC32, part.getChecksumCRC32());
    putIfPresent(checksums, CheckSumAlgorithm.CRC32C, part.getChecksumCRC32C());
    putIfPresent(checksums, CheckSumAlgorithm.CRC64NVME, part.getChecksumCRC64NVME());
    putIfPresent(checksums, CheckSumAlgorithm.SHA1, part.getChecksumSHA1());
    putIfPresent(checksums, CheckSumAlgorithm.SHA256, part.getChecksumSHA256());
    return checksums;
  }

  private static void putIfPresent(Map<CheckSumAlgorithm, String> checksums, CheckSumAlgorithm algorithm,
                                   String value) {
    if (Objects.nonNull(value) && !value.isBlank()) {
      checksums.put(algorithm, value);
    }
  }

}
