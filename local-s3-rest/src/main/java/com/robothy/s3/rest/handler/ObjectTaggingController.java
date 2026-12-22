package com.robothy.s3.rest.handler;

import com.robothy.netty.http.RouterHttpRequest;
import com.robothy.netty.http.RouterHttpResponse;
import com.robothy.s3.core.model.answers.GetObjectTaggingAns;
import com.robothy.s3.core.service.ObjectService;
import com.robothy.s3.core.service.ObjectTaggingService;
import com.robothy.s3.datatypes.Tagging;
import com.robothy.s3.rest.assertions.RequestAssertions;
import com.robothy.s3.rest.constants.AmzHeaderNames;
import com.robothy.s3.rest.service.ServiceFactory;
import com.robothy.s3.rest.utils.RequestUtils;
import com.robothy.s3.rest.utils.ResponseUtils;
import io.netty.handler.codec.http.HttpResponseStatus;

import java.io.InputStream;
import java.util.Objects;
import tools.jackson.dataformat.xml.XmlMapper;

class ObjectTaggingController {

  private final ObjectTaggingService objectTaggingService;

  private final XmlMapper xmlMapper;

  ObjectTaggingController(ServiceFactory serviceFactory) {
    this.objectTaggingService = serviceFactory.getInstance(ObjectService.class);
    this.xmlMapper = serviceFactory.getInstance(XmlMapper.class);
  }

  void put(RouterHttpRequest request, RouterHttpResponse response) throws Exception {
    String bucketName = RequestAssertions.assertBucketNameProvided(request);
    String key = RequestAssertions.assertObjectKeyProvided(request);
    String versionId = request.parameter("versionId").orElse(null);
    Tagging tagging;
    try (InputStream in = RequestUtils.getBody(request).getDecodedBody()) {
      tagging = RequestAssertions.assertTagSetProvided(
          xmlMapper.readValue(RequestUtils.readConfigurationBody(in), Tagging.class));
    }
    String returnedVersionId = objectTaggingService.putObjectTagging(bucketName, key, versionId, tagging.toArrays());

    ResponseUtils.addCommonHeaders(response)
        .status(HttpResponseStatus.OK);
    ResponseUtils.putHeaderIfPresent(response, AmzHeaderNames.X_AMZ_VERSION_ID, returnedVersionId);
  }

  void get(RouterHttpRequest request, RouterHttpResponse response) throws Exception {
    String bucketName = RequestAssertions.assertBucketNameProvided(request);
    String key = RequestAssertions.assertObjectKeyProvided(request);
    String versionId = request.parameter("versionId").orElse(null);
    GetObjectTaggingAns tags = objectTaggingService.getObjectTagging(bucketName, key, versionId);
    String body = xmlMapper.writeValueAsString(Tagging.fromArrays(tags.getTagging()));

    ResponseUtils.addCommonHeaders(response)
        .status(HttpResponseStatus.OK)
        .write(body);
    ResponseUtils.putHeaderIfPresent(response, AmzHeaderNames.X_AMZ_VERSION_ID, tags.getVersionId());
  }

  void delete(RouterHttpRequest request, RouterHttpResponse response) throws Exception {
    String bucketName = RequestAssertions.assertBucketNameProvided(request);
    String key = RequestAssertions.assertObjectKeyProvided(request);
    String versionId = request.parameter("versionId").orElse(null);
    objectTaggingService.deleteObjectTagging(bucketName, key, versionId);
    if (Objects.nonNull(versionId)) {
      response.putHeader(AmzHeaderNames.X_AMZ_VERSION_ID, versionId);
    }

    ResponseUtils.addCommonHeaders(response)
      .status(HttpResponseStatus.NO_CONTENT);
  }

}
