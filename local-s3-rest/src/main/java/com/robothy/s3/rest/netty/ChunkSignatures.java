package com.robothy.s3.rest.netty;

import io.netty.buffer.ByteBuf;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * Verifies the signatures of an {@code aws-chunked} body while it is received, chunk by chunk, see
 * {@linkplain AwsChunkedBodyDecoder}, or once it is, see {@linkplain #verifyBody}. The signature of a chunk is chained
 * to the one of the chunk before it, so an instance verifies the chunks of one body, in order.
 */
public interface ChunkSignatures {

  /**
   * Verify the signatures of a whole {@code aws-chunked} body, e.g. of a request that is verified once its body is
   * received, whose body was received encoded rather than decoded while it was.
   *
   * @param signatures verifies the chunks of the body; used for this body alone.
   * @param body hands the pieces of the body, in order, to the consumer it is given; a piece may be released once the
   *     consumer returns.
   * @return whether the body is well formed, and its chunks and its trailer have the signatures they carry.
   */
  static boolean verifyBody(ChunkSignatures signatures, Consumer<Consumer<ByteBuf>> body) {
    // The decoder of the bodies that are decoded while they are received, so that one parser reads every body; what
    // it decodes is discarded. No decoded length: only the signatures are verified here.
    AwsChunkedBodyDecoder decoder = new AwsChunkedBodyDecoder(signatures, -1);
    List<ByteBuf> decoded = new ArrayList<>();
    try {
      body.accept(piece -> {
        try {
          decoder.decode(piece, decoded);
        } finally {
          decoded.forEach(ByteBuf::release);
          decoded.clear();
        }
      });
      decoder.finish();
      return true;
    } catch (RequestBodyRejection _) {
      return false;
    }
  }

  /**
   * Verifies nothing, e.g. for an unsigned {@code aws-chunked} body, or for a service that doesn't verify signatures.
   */
  ChunkSignatures UNVERIFIED = new ChunkSignatures() {
    @Override
    public boolean verifies() {
      return false;
    }

    @Override
    public boolean verifyChunk(String signature, byte[] sha256) {
      return true;
    }

    @Override
    public boolean verifyTrailer(List<String> lines) {
      return true;
    }
  };

  /**
   * Whether the signatures are verified at all, i.e. whether the hashes of the chunks are needed.
   *
   * @return {@code false} if every chunk is accepted.
   */
  default boolean verifies() {
    return true;
  }

  /**
   * Verify the signature of the next chunk.
   *
   * @param signature the {@code chunk-signature} of the chunk; {@code null} if it carries none.
   * @param sha256 the SHA-256 hash of the data of the chunk.
   * @return whether the signature is valid.
   */
  boolean verifyChunk(String signature, byte[] sha256);

  /**
   * Verify the trailer that follows the last chunk, which is signed with {@code x-amz-trailer-signature} if the body
   * has a trailer.
   *
   * @param lines the lines of the trailer, e.g. {@code x-amz-checksum-crc32:AAAAAA==}; empty if there is none.
   * @return whether the trailer is valid.
   */
  boolean verifyTrailer(List<String> lines);

}
