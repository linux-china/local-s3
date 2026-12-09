package com.robothy.s3.core.model.request;

import lombok.Builder;
import lombok.Getter;

/**
 * The request of {@code PutObjectAnnotation}.
 */
@Builder
@Getter
public class PutObjectAnnotationOptions {

  /**
   * The version to annotate; {@code null} for the current one.
   */
  private String versionId;

  private String name;

  private byte[] payload;

  /**
   * The base64 encoded {@code Content-MD5} of the request; {@code null} if it has none.
   */
  private String contentMd5;

  /**
   * The checksum to store the annotation with; {@code null} for the default one.
   */
  private RequestChecksum checksum;

  /**
   * The {@code x-amz-object-if-match} of the request, compared with the entity tag of the object; {@code null} if it
   * has none.
   */
  private String objectIfMatch;

}
