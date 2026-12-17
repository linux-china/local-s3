package com.robothy.s3.core.util;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.robothy.s3.datatypes.enums.CheckSumAlgorithm;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.EnumSet;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

class ContentDigestsTest {

  /**
   * Content fed in pieces, from arrays and from buffers with and without an array, is measured like content that is
   * read whole; a direct buffer larger than the scratch array is copied in several steps.
   */
  @Test
  void measuresContentFedInPiecesLikeContentReadWhole() throws IOException {
    byte[] content = randomBytes(200_000);
    ContentDigests.Accumulator accumulator = ContentDigests.accumulator(EnumSet.allOf(CheckSumAlgorithm.class));

    accumulator.update(content, 0, 10);
    accumulator.update(ByteBuffer.wrap(content, 10, 990).slice());
    ByteBuffer direct = ByteBuffer.allocateDirect(150_000);
    direct.put(content, 1_000, 150_000).flip();
    accumulator.update(direct);
    accumulator.update(ByteBuffer.wrap(content, 151_000, 49_000).asReadOnlyBuffer());
    ContentDigests digests = accumulator.finish();

    assertEquals(content.length, digests.size());
    assertEquals(S3ObjectUtils.etag(new ByteArrayInputStream(content)), digests.md5());
    for (CheckSumAlgorithm algorithm : CheckSumAlgorithm.values()) {
      assertArrayEquals(Checksums.compute(algorithm, new ByteArrayInputStream(content)),
          digests.checksum(algorithm).orElseThrow(), algorithm.name());
    }
  }

  /**
   * A buffer is fed without moving its position, so that it is written afterwards.
   */
  @Test
  void leavesThePositionOfABufferAsItIs() {
    ContentDigests.Accumulator accumulator = ContentDigests.accumulator(List.of(CheckSumAlgorithm.CRC32));
    ByteBuffer heap = ByteBuffer.wrap(randomBytes(100)).position(20);
    ByteBuffer direct = ByteBuffer.allocateDirect(100).position(30);

    accumulator.update(heap);
    accumulator.update(direct);

    assertEquals(20, heap.position());
    assertEquals(30, direct.position());
    assertEquals(150, accumulator.finish().size(), "Only the remaining bytes are fed.");
  }

  @Test
  void hasNoChecksumOfAnotherAlgorithm() {
    ContentDigests digests = ContentDigests.accumulator(List.of(CheckSumAlgorithm.CRC64NVME)).finish();

    assertTrue(digests.checksum(CheckSumAlgorithm.SHA256).isEmpty());
    assertEquals(S3ObjectUtils.etag(new ByteArrayInputStream(new byte[0])), digests.md5());
    assertEquals(0, digests.size());
  }

  @Test
  void answersACopyOfAChecksum() {
    ContentDigests digests = ContentDigests.accumulator(List.of(CheckSumAlgorithm.CRC32)).finish();
    digests.checksum(CheckSumAlgorithm.CRC32).orElseThrow()[0] ^= 1;

    assertArrayEquals(new byte[4], digests.checksum(CheckSumAlgorithm.CRC32).orElseThrow());
  }

  @Test
  void isFinishedOnce() {
    ContentDigests.Accumulator accumulator = ContentDigests.accumulator(List.of());
    accumulator.finish();

    assertThrows(IllegalStateException.class, accumulator::finish);
    assertThrows(IllegalStateException.class, () -> accumulator.update(new byte[1], 0, 1));
  }

  private static byte[] randomBytes(int size) {
    byte[] bytes = new byte[size];
    new Random(size).nextBytes(bytes);
    return bytes;
  }

}
