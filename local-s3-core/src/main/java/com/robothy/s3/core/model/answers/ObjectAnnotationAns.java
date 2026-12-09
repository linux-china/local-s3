package com.robothy.s3.core.model.answers;

import com.robothy.s3.core.model.internal.ObjectAnnotation;
import lombok.Builder;
import lombok.Getter;

/**
 * An annotation that {@code PutObjectAnnotation} stored or {@code GetObjectAnnotation} read.
 */
@Builder
@Getter
public class ObjectAnnotationAns {

  /**
   * The version that holds the annotation; {@code null} if the bucket was never versioned.
   */
  private String versionId;

  private String name;

  private ObjectAnnotation annotation;

  /**
   * The payload that {@code GetObjectAnnotation} read; {@code null} for {@code PutObjectAnnotation}.
   */
  private byte[] payload;

  /**
   * The {@code x-amz-server-side-encryption} that the annotation is answered with: the one of its object.
   */
  private String serverSideEncryption;

}
