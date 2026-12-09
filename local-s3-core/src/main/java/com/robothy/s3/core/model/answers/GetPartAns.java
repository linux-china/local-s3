package com.robothy.s3.core.model.answers;

import com.robothy.s3.core.model.internal.ObjectChecksum;
import com.robothy.s3.core.model.internal.ServerSideEncryption;
import com.robothy.s3.datatypes.enums.StorageClass;
import java.io.InputStream;
import lombok.Builder;
import lombok.Data;

/**
 * A part of a multipart upload that {@code GetPart} read, see {@code docs/semantics.md#reading-a-part-of-an-upload}.
 */
@Builder
@Data
public class GetPartAns {

  /**
   * The content of the part, or of its range; the caller closes it.
   */
  private InputStream content;

  /**
   * The number of bytes of {@linkplain #content}.
   */
  private long size;

  /**
   * {@code bytes <first>-<last>/<part size>} for a read of a range; {@code null} for the whole part.
   */
  private String contentRange;

  /**
   * {@code null} for a part of an upload that a LocalS3 before {@code GetPart} completed.
   */
  private String etag;

  private boolean completed;

  /**
   * The version that the completed upload stored; {@code null} for an upload in progress, or one completed into a
   * bucket that was never versioned.
   */
  private String versionId;

  private ObjectChecksum checksum;

  private StorageClass storageClass;

  private ServerSideEncryption serverSideEncryption;

}
