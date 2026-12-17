package com.robothy.s3.core.model.request;

import com.robothy.s3.core.model.internal.CustomerEncryption;
import com.robothy.s3.core.storage.HeapContent;
import com.robothy.s3.core.util.ContentDigests;
import java.io.InputStream;
import java.nio.file.Path;
import lombok.Builder;
import lombok.Getter;

@Getter
@Builder
public class UploadPartOptions {

  private long contentLength;

  private InputStream data;

  /**
   * A file that holds exactly the {@linkplain #data}, e.g. the file that a large request body was buffered in;
   * {@code null} if there is none. The storage may take the file over instead of copying the data, and the
   * caller must not rely on the file afterwards.
   */
  private Path dataFile;

  /**
   * The {@linkplain #data} received into the heap, e.g. a large request body of an {@code IN_MEMORY} service;
   * {@code null} if there is none. The storage it was received for takes it over instead of copying it; the caller
   * still releases it.
   */
  private HeapContent heapData;

  /**
   * The digests of the {@linkplain #dataFile} or the {@linkplain #heapData}, measured while it was received, which then
   * isn't read again to be stored; {@code null} if there are none.
   */
  private ContentDigests dataDigests;

  /**
   * The base64 encoded {@code Content-MD5} of the request; {@code null} for none.
   */
  private String contentMd5;

  /**
   * The checksum to upload the part with; {@code null} for the one of the upload, if it has one.
   */
  private RequestChecksum checksum;

  /**
   * The customer-provided key of the request, which must be the one the upload was created with; {@code null} for
   * none.
   */
  private CustomerEncryption customerEncryption;

}
