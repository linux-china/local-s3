package com.robothy.s3.rest.handler;

import com.robothy.netty.http.RouterHttpRequest;
import com.robothy.netty.http.RouterHttpResponse;
import com.robothy.s3.core.exception.LocalS3RequestException;
import com.robothy.s3.core.exception.S3ErrorCode;
import com.robothy.s3.core.service.BucketService;
import com.robothy.s3.datatypes.DefaultStorageClassConfiguration;
import com.robothy.s3.datatypes.enums.StorageClass;
import com.robothy.s3.rest.assertions.RequestAssertions;
import com.robothy.s3.rest.netty.RequestBodies;
import com.robothy.s3.rest.service.ServiceFactory;
import com.robothy.s3.rest.utils.RequestUtils;
import com.robothy.s3.rest.utils.ResponseUtils;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpResponseStatus;
import java.io.InputStream;
import java.util.Objects;
import tools.jackson.dataformat.xml.XmlMapper;

/**
 * See {@code docs/semantics.md#default-storage-class}.
 */
class BucketDefaultStorageClassController {

  private final BucketService bucketService;

  private final XmlMapper xmlMapper;

  BucketDefaultStorageClassController(ServiceFactory serviceFactory) {
    this.bucketService = serviceFactory.getInstance(BucketService.class);
    this.xmlMapper = serviceFactory.getInstance(XmlMapper.class);
  }

  void put(RouterHttpRequest request, RouterHttpResponse response) throws Exception {
    String bucketName = RequestAssertions.assertBucketNameProvided(request);
    DefaultStorageClassConfiguration configuration;
    try (InputStream body = RequestBodies.inputStream(request.getBody())) {
      configuration =
          xmlMapper.readValue(RequestUtils.readConfigurationBody(body), DefaultStorageClassConfiguration.class);
    }
    String value = Objects.isNull(configuration) ? null : configuration.getDefaultStorageClass();
    if (Objects.isNull(value) || value.isBlank()) {
      throw new LocalS3RequestException(S3ErrorCode.MalformedXML);
    }
    StorageClass storageClass;
    try {
      storageClass = StorageClass.valueOf(value.trim());
    } catch (IllegalArgumentException _) {
      throw new LocalS3RequestException(S3ErrorCode.InvalidStorageClass);
    }
    bucketService.putBucketDefaultStorageClass(bucketName, storageClass);
    ResponseUtils.addCommonHeaders(response)
        .status(HttpResponseStatus.OK);
  }

  void get(RouterHttpRequest request, RouterHttpResponse response) throws Exception {
    String bucketName = RequestAssertions.assertBucketNameProvided(request);
    StorageClass storageClass = bucketService.getBucketDefaultStorageClass(bucketName);
    ResponseUtils.addCommonHeaders(response)
        .status(HttpResponseStatus.OK)
        .putHeader(HttpHeaderNames.CONTENT_TYPE.toString(), HttpHeaderValues.APPLICATION_XML)
        .write(xmlMapper.writeValueAsString(new DefaultStorageClassConfiguration(storageClass.name())));
  }

}
