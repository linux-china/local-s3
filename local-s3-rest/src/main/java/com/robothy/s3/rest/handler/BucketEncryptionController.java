package com.robothy.s3.rest.handler;

import com.robothy.netty.http.RouterHttpRequest;
import com.robothy.netty.http.RouterHttpResponse;
import com.robothy.s3.core.service.BucketEncryptionService;
import com.robothy.s3.core.service.BucketService;
import com.robothy.s3.rest.assertions.RequestAssertions;
import com.robothy.s3.rest.service.ServiceFactory;
import com.robothy.s3.rest.utils.RequestUtils;
import com.robothy.s3.rest.utils.ResponseUtils;
import com.robothy.s3.rest.netty.RequestBodies;
import io.netty.handler.codec.http.HttpResponseStatus;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;


class BucketEncryptionController {

  private final BucketEncryptionService encryptionService;

  BucketEncryptionController(ServiceFactory serviceFactory) {
    this.encryptionService = serviceFactory.getInstance(BucketService.class);
  }

  void put(RouterHttpRequest request, RouterHttpResponse response) throws Exception {
    String bucketName = RequestAssertions.assertBucketNameProvided(request);
    try(InputStream in = RequestBodies.inputStream(request.getBody())) {
      this.encryptionService.putBucketEncryption(bucketName,
          new String(RequestUtils.readConfigurationBody(in), StandardCharsets.UTF_8));
    }
    ResponseUtils.addCommonHeaders(response)
        .status(HttpResponseStatus.OK);
  }

  void get(RouterHttpRequest request, RouterHttpResponse response) {
    String bucketName = RequestAssertions.assertBucketNameProvided(request);
    String encryption = this.encryptionService.getBucketEncryption(bucketName);
    ResponseUtils.addCommonHeaders(response)
        .write(encryption)
        .status(HttpResponseStatus.OK);
  }

  void delete(RouterHttpRequest request, RouterHttpResponse response) {
    String bucketName = RequestAssertions.assertBucketNameProvided(request);
    this.encryptionService.deleteBucketEncryption(bucketName);
    ResponseUtils.addCommonHeaders(response)
        .status(HttpResponseStatus.NO_CONTENT);
  }

}
