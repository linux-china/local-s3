package com.robothy.s3.rest.handler;

import com.robothy.netty.http.RouterHttpRequest;
import com.robothy.netty.http.RouterHttpResponse;
import com.robothy.s3.core.constants.ServiceConstants;
import com.robothy.s3.core.exception.BucketAlreadyOwnedByYouException;
import com.robothy.s3.datatypes.request.CreateBucketConfiguration;
import com.robothy.s3.datatypes.response.CreateBucketResult;
import com.robothy.s3.rest.assertions.RequestAssertions;
import com.robothy.s3.rest.constants.AmzHeaderNames;
import com.robothy.s3.rest.constants.LocalS3Constants;
import com.robothy.s3.rest.service.BucketNameValidator;
import com.robothy.s3.rest.service.ServiceFactory;
import com.robothy.s3.rest.utils.RequestUtils;
import com.robothy.s3.rest.utils.ResponseUtils;
import com.robothy.s3.rest.netty.RequestBodies;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import java.io.InputStream;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

class CreateBucketController extends BucketHttpRequestHandler {

  private static final Logger log = LoggerFactory.getLogger(CreateBucketController.class);

  private final BucketNameValidator bucketNameValidator;

  CreateBucketController(ServiceFactory serviceFactory) {
    super(serviceFactory);
    this.bucketNameValidator = serviceFactory.containsInstance(BucketNameValidator.class)
        ? serviceFactory.getInstance(BucketNameValidator.class)
        : new BucketNameValidator();
  }

  @Override
  public void handle(RouterHttpRequest request, RouterHttpResponse response) throws Exception {
    String locationConstraint = LocalS3Constants.DEFAULT_LOCATION_CONSTRAINT;
    Collection<Map<String, String>> tagging = null;
    if (RequestBodies.length(request.getBody()) != 0) {
      CreateBucketConfiguration createBucketConfig;
      try (InputStream in = RequestBodies.inputStream(request.getBody())) {
        createBucketConfig =
            xmlMapper.readValue(RequestUtils.readConfigurationBody(in), CreateBucketConfiguration.class);
      }
      locationConstraint = createBucketConfig.getLocationConstraint();
      if (createBucketConfig.getTags() != null && !createBucketConfig.getTags().isEmpty()) {
        Map<String, String> tags = new LinkedHashMap<>();
        createBucketConfig.getTags().forEach(tag -> tags.put(tag.getKey(), tag.getValue()));
        tagging = List.of(tags);
      }
    }

    String bucketName = RequestAssertions.assertBucketNameProvided(request);
    bucketNameValidator.validate(bucketName);
    boolean objectLockEnabled = request.header(AmzHeaderNames.X_AMZ_BUCKET_OBJECT_LOCK_ENABLED)
        .map(value -> "true".equalsIgnoreCase(value.trim()))
        .orElse(false);
    try {
      bucketService.createBucket(bucketName, locationConstraint, objectLockEnabled, tagging);
    } catch (BucketAlreadyOwnedByYouException e) {
      // Amazon S3 answers the re-creation of a bucket that the requester owns in us-east-1 with 200 OK, for legacy
      // compatibility, and leaves the bucket and its objects as they are; in every other region it answers 409.
      if (!ServiceConstants.DEFAULT_REGION.equals(ServiceConstants.effectiveRegion(locationConstraint))
          || !ServiceConstants.DEFAULT_REGION.equals(bucketService.getBucket(bucketName).regionOrDefault())) {
        throw e;
      }
    }
    String bucketArn = "arn:aws:s3:::" + bucketName;
    CreateBucketResult createBucketResult = new CreateBucketResult(bucketArn);
    response.putHeader("Location", "/" + bucketName)
        .putHeader(AmzHeaderNames.X_AMZ_BUCKET_ARN, bucketArn)
        .putHeader(HttpHeaderNames.CONTENT_TYPE.toString(), HttpHeaderValues.APPLICATION_XML)
        .write(xmlMapper.writeValueAsString(createBucketResult));
    ResponseUtils.addDateHeader(response);
    ResponseUtils.addAmzRequestId(response);
  }

}
