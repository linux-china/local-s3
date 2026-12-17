package com.robothy.s3.core.util;

import com.robothy.s3.datatypes.enums.CheckSumAlgorithm;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.Collection;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The length, MD5 digest and checksums of content, measured while the content was received rather than read again
 * once it is complete, e.g. while a large request body was written to its file; see
 * {@code docs/architecture.md#the-path-of-a-request}.
 */
public final class ContentDigests {

  private final long size;

  private final String md5;

  private final Map<CheckSumAlgorithm, byte[]> checksums;

  private ContentDigests(long size, String md5, Map<CheckSumAlgorithm, byte[]> checksums) {
    this.size = size;
    this.md5 = md5;
    this.checksums = checksums;
  }

  /**
   * Start measuring content.
   *
   * @param algorithms the algorithms of the checksums to compute besides the MD5 digest; may be empty.
   * @return an accumulator, which the content is fed to.
   */
  public static Accumulator accumulator(Collection<CheckSumAlgorithm> algorithms) {
    return new Accumulator(algorithms);
  }

  /**
   * The number of bytes of the content.
   */
  public long size() {
    return size;
  }

  /**
   * The hex encoded MD5 digest of the content, which is its ETag.
   */
  public String md5() {
    return md5;
  }

  /**
   * The checksum of the content.
   *
   * @param algorithm the algorithm of the checksum.
   * @return the bytes of the checksum; empty if it wasn't computed.
   */
  public Optional<byte[]> checksum(CheckSumAlgorithm algorithm) {
    return Optional.ofNullable(checksums.get(algorithm)).map(byte[]::clone);
  }

  /**
   * Feeds content to the digests, in order. It isn't thread safe: the content is fed by one thread at a time, which a
   * hand-off between threads, e.g. through an executor, orders.
   */
  public static final class Accumulator {

    private static final int SCRATCH_BYTES = 64 * 1024;

    private final MessageDigest md5 = S3ObjectUtils.md5();

    private final Map<CheckSumAlgorithm, Checksums.Calculator> calculators = new EnumMap<>(CheckSumAlgorithm.class);

    /**
     * The bytes of a buffer without an array are copied to, once for all the digests.
     */
    private byte[] scratch;

    private long size;

    private boolean finished;

    private Accumulator(Collection<CheckSumAlgorithm> algorithms) {
      for (CheckSumAlgorithm algorithm : algorithms) {
        calculators.computeIfAbsent(Objects.requireNonNull(algorithm), Checksums::calculator);
      }
    }

    /**
     * Feed bytes of the content.
     */
    public void update(byte[] bytes, int offset, int length) {
      Objects.checkFromIndexSize(offset, length, bytes.length);
      checkNotFinished();
      md5.update(bytes, offset, length);
      for (Checksums.Calculator calculator : calculators.values()) {
        calculator.update(bytes, offset, length);
      }
      size += length;
    }

    /**
     * Feed the remaining bytes of a buffer, whose position is left as it is, so that the buffer can be written
     * afterwards.
     */
    public void update(ByteBuffer buffer) {
      int position = buffer.position();
      int remaining = buffer.remaining();
      if (buffer.hasArray()) {
        update(buffer.array(), buffer.arrayOffset() + position, remaining);
        return;
      }
      if (remaining > 0 && scratch == null) {
        scratch = new byte[SCRATCH_BYTES];
      }
      for (int done = 0; done < remaining; ) {
        int length = Math.min(remaining - done, scratch.length);
        buffer.get(position + done, scratch, 0, length);
        update(scratch, 0, length);
        done += length;
      }
    }

    /**
     * The digests of the content fed. Call it once, after all the content is fed.
     *
     * @return the digests.
     */
    public ContentDigests finish() {
      checkNotFinished();
      finished = true;
      Map<CheckSumAlgorithm, byte[]> checksums = new EnumMap<>(CheckSumAlgorithm.class);
      calculators.forEach((algorithm, calculator) -> checksums.put(algorithm, calculator.digest()));
      return new ContentDigests(size, S3ObjectUtils.etag(md5), checksums);
    }

    private void checkNotFinished() {
      if (finished) {
        throw new IllegalStateException("The digests are finished.");
      }
    }
  }

}
