package com.robothy.s3.core.model.internal;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * An annotation of an object version, see {@code docs/semantics.md#object-annotations}.
 *
 * <p>Never changed once it is held by a version: a put replaces it, and the map of the version that holds it, so that a
 * copy, which takes the map of its source under the read lock and stores it later, can share the instances.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ObjectAnnotation {

  private String payload;

  /**
   * The hex encoded MD5 digest of the payload.
   */
  private String etag;

  /**
   * When the annotation was put, in epoch milliseconds.
   */
  private long lastModified;

  /**
   * The number of bytes of the payload in UTF-8.
   */
  private long size;

  private ObjectChecksum checksum;

}
