package com.robothy.s3.core.model.internal;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * An annotation of an object version, see {@code docs/semantics.md#object-annotations}.
 *
 * <p>The payload is stored in the {@linkplain com.robothy.s3.core.storage.Storage} rather than here: a version is
 * written and read whole, so a payload held here would be written again by every change of the version, e.g. of its
 * tags, and read by every listing of its key.
 *
 * <p>Never changed once it is held by a version: a put replaces it, and the map of the version that holds it.
 */
@Data
@Builder(toBuilder = true)
@NoArgsConstructor
@AllArgsConstructor
public class ObjectAnnotation {

  /**
   * The ID of the payload in the {@linkplain com.robothy.s3.core.storage.Storage}; owned by this annotation, so a copy
   * of it stores the payload again under an ID of its own.
   */
  private Long fileId;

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
