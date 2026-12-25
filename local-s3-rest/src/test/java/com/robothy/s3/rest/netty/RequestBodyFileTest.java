package com.robothy.s3.rest.netty;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.robothy.s3.core.util.Checksums;
import com.robothy.s3.core.util.ContentDigests;
import com.robothy.s3.core.util.S3ObjectUtils;
import com.robothy.s3.datatypes.enums.CheckSumAlgorithm;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.util.concurrent.ImmediateEventExecutor;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.Random;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class RequestBodyFileTest {

  @TempDir
  Path directory;

  private final ManualExecutor executor = new ManualExecutor();

  private final RecordingListener listener = new RecordingListener();

  private RequestBodyFile bodyFile(Executor executor, Path directory) {
    return new RequestBodyFile(executor, ImmediateEventExecutor.INSTANCE, directory, listener);
  }

  /**
   * The caller only queues the chunks: the file is created, written and mapped by the executor.
   */
  @Test
  void writesTheBodyOnTheExecutor() throws IOException {
    RequestBodyFile file = bodyFile(executor, directory);
    byte[] content = randomBytes(1000);

    assertFalse(file.write(Unpooled.copiedBuffer(content, 0, 400)));
    assertFalse(file.write(Unpooled.copiedBuffer(content, 400, 600)));
    file.complete();
    assertEquals(0, countFiles(), "Nothing touches the disk before the executor runs.");
    assertNull(listener.body);

    executor.runAll();

    ByteBuf body = listener.body;
    try {
      assertInstanceOf(MappedFileByteBuf.class, body);
      assertArrayEquals(content, bytes(body));
      assertEquals(1, countFiles(), "The body owns the file.");
    } finally {
      body.release();
    }
    assertEquals(0, countFiles());
    assertEquals(1, executor.runs, "The queued chunks are written in one run.");
  }

  /**
   * A body larger than a buffer can map, i.e. 2 GiB, which the test lowers, is handed on unmapped: its content is only
   * read from the file, which it owns like a mapped body.
   */
  @Test
  void handsOnABodyTooLargeToBeMappedAsItsFile() throws IOException {
    RequestBodyFile file = new RequestBodyFile(executor, ImmediateEventExecutor.INSTANCE, directory, listener, 999,
        null);
    byte[] content = randomBytes(1000);

    file.write(Unpooled.copiedBuffer(content));
    file.complete();
    executor.runAll();

    ByteBuf body = listener.body;
    Path bodyFile = RequestBodies.fileOnly(body).orElseThrow();
    try {
      assertInstanceOf(FileBodyByteBuf.class, body);
      assertEquals(0, body.readableBytes());
      assertEquals(1000, RequestBodies.length(body));
      assertEquals(bodyFile, RequestBodies.file(body).orElseThrow());
      try (InputStream in = RequestBodies.inputStream(body)) {
        assertArrayEquals(content, in.readAllBytes());
      }
    } finally {
      body.release();
    }
    assertFalse(Files.exists(bodyFile), "Releasing the body deletes its file.");
    assertEquals(0, countFiles());
  }

  @Test
  void completesAnEmptyBody() {
    RequestBodyFile file = bodyFile(executor, directory);
    file.complete();
    executor.runAll();

    assertEquals(0, listener.body.readableBytes());
    listener.body.release();
  }

  /**
   * The bytes queued beyond the high water mark are reported, and so is the moment they are written.
   */
  @Test
  void reportsTheBacklogOfQueuedBytes() {
    RequestBodyFile file = bodyFile(executor, directory);
    int chunk = (int) RequestBodyFile.LOW_WATER_MARK;
    List<ByteBuf> chunks = new ArrayList<>();

    boolean backlogged = false;
    for (int i = 0; i * (long) chunk <= RequestBodyFile.HIGH_WATER_MARK; i++) {
      ByteBuf data = Unpooled.buffer(chunk).writeZero(chunk);
      chunks.add(data);
      backlogged = file.write(data);
    }
    assertTrue(backlogged);
    assertEquals(0, listener.drained);

    executor.runAll();
    assertEquals(1, listener.drained);
    assertTrue(chunks.stream().allMatch(data -> data.refCnt() == 0), "The written chunks are released.");

    assertFalse(file.write(Unpooled.buffer(1).writeZero(1)));
    executor.runAll();
    assertEquals(1, listener.drained, "Nothing is reported without a backlog.");
    file.discard();
    executor.runAll();
  }

  @Test
  void discardingReleasesTheQueuedChunksAndDeletesTheFile() throws IOException {
    RequestBodyFile file = bodyFile(executor, directory);
    file.write(Unpooled.copiedBuffer(randomBytes(100)));
    executor.runAll();
    assertEquals(1, countFiles());

    ByteBuf queued = Unpooled.copiedBuffer(randomBytes(100));
    file.write(queued);
    file.complete();
    file.discard();
    executor.runAll();

    assertEquals(0, queued.refCnt());
    assertEquals(0, countFiles());
    assertNull(listener.body, "A discarded body is never handed over.");
    assertNull(listener.failure);
    ByteBuf late = Unpooled.buffer(1).writeZero(1);
    file.write(late);
    assertEquals(0, late.refCnt());
  }

  @Test
  void reportsAFailureAndReleasesTheChunks() {
    RequestBodyFile file = bodyFile(executor, directory.resolve("missing"));
    ByteBuf first = Unpooled.copiedBuffer(randomBytes(10));
    file.write(first);
    executor.runAll();

    assertInstanceOf(IOException.class, listener.failure);
    assertEquals(0, first.refCnt());
    ByteBuf late = Unpooled.buffer(1).writeZero(1);
    file.write(late);
    file.complete();
    executor.runAll();
    assertEquals(0, late.refCnt());
    assertNull(listener.body);
  }

  /**
   * An executor that was shut down fails the body, whose chunks are released on the caller.
   */
  @Test
  void failsTheBodyWhenTheExecutorRejectsIt() throws IOException {
    RequestBodyFile file = bodyFile(task -> {
      throw new RejectedExecutionException("shut down");
    }, directory);
    ByteBuf data = Unpooled.copiedBuffer(randomBytes(10));

    file.write(data);

    assertInstanceOf(IOException.class, listener.failure);
    assertInstanceOf(RejectedExecutionException.class, listener.failure.getCause());
    assertEquals(0, data.refCnt());
    assertEquals(0, countFiles());
  }

  /**
   * An executor that can't start a thread never runs the operations, so the body fails on the caller.
   */
  @Test
  void failsTheBodyWhenTheExecutorCannotStartAThread() throws IOException {
    Error error = new Error("unable to create native thread");
    RequestBodyFile file = bodyFile(task -> {
      throw error;
    }, directory);
    ByteBuf data = Unpooled.copiedBuffer(randomBytes(10));

    file.write(data);

    assertSame(error, listener.failure);
    assertEquals(0, data.refCnt());
    assertEquals(0, countFiles());
  }

  /**
   * An {@code Error}, e.g. of a full heap, fails the body like any other failure, whether it is thrown while the body is
   * written or while it is completed: a connection that isn't told would wait for the body forever. The tests don't throw an
   * {@code OutOfMemoryError} itself: JUnit ends the whole run at one that isn't caught.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void failsTheBodyOnAnError(boolean whileWriting) throws IOException {
    Error error = new Error("Java heap space");
    RequestBodyFile file = new RequestBodyFile(executor, ImmediateEventExecutor.INSTANCE, directory, listener,
        new AwsChunkedBodyDecoder(failingSignatures(error, whileWriting), 5));
    ByteBuf data = Unpooled.copiedBuffer("5\r\nHello\r\n0\r\n\r\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    file.write(data);
    executor.runAll();
    if (!whileWriting) {
      assertNull(listener.failure);
      assertEquals(1, countFiles());
      file.complete();
      executor.runAll();
    }

    assertSame(error, listener.failure);
    assertNull(listener.body);
    assertEquals(0, data.refCnt());
    assertEquals(0, countFiles());
    ByteBuf late = Unpooled.buffer(1).writeZero(1);
    file.write(late);
    assertEquals(0, late.refCnt(), "The file accepts nothing anymore.");
  }

  /**
   * Chunk signatures that fail with an error, as a write or the completion of a body does when the heap is full.
   *
   * @param whileWriting whether a chunk fails, i.e. a write of the body, rather than the trailer, i.e. its completion.
   */
  static ChunkSignatures failingSignatures(Error error, boolean whileWriting) {
    return new ChunkSignatures() {
      @Override
      public boolean verifyChunk(String signature, byte[] sha256) {
        if (whileWriting) {
          throw error;
        }
        return true;
      }

      @Override
      public boolean verifyTrailer(List<String> lines) {
        throw error;
      }
    };
  }

  /**
   * An aws-chunked body is decoded while it is written: the file holds the decoded content, and the body carries its
   * trailing headers.
   */
  @Test
  void decodesAnAwsChunkedBodyIntoTheFile() throws IOException {
    byte[] content = randomBytes(1000);
    byte[] encoded = ("3e8\r\n" + new String(content, java.nio.charset.StandardCharsets.ISO_8859_1)
        + "\r\n0\r\nx-amz-checksum-crc32:AAAAAA==\r\n\r\n").getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
    RequestBodyFile file = new RequestBodyFile(executor, ImmediateEventExecutor.INSTANCE, directory, listener,
        new AwsChunkedBodyDecoder(ChunkSignatures.UNVERIFIED, content.length));
    file.write(Unpooled.copiedBuffer(encoded, 0, 500));
    file.write(Unpooled.copiedBuffer(encoded, 500, encoded.length - 500));
    file.complete();
    executor.runAll();

    ByteBuf body = listener.body;
    try {
      assertArrayEquals(content, bytes(body));
      assertEquals(content.length, Files.size(RequestBodies.file(body).orElseThrow()));
      assertEquals(java.util.Map.of("x-amz-checksum-crc32", "AAAAAA=="),
          RequestBodies.awsChunkedTrailer(body).orElseThrow());
    } finally {
      body.release();
    }
    assertEquals(0, countFiles());
  }

  /**
   * A body that fails to decode fails the file with the rejection of the decoder, and deletes it.
   */
  @Test
  void failsAnAwsChunkedBodyThatIsIncomplete() throws IOException {
    RequestBodyFile file = new RequestBodyFile(executor, ImmediateEventExecutor.INSTANCE, directory, listener,
        new AwsChunkedBodyDecoder(ChunkSignatures.UNVERIFIED, -1));
    file.write(Unpooled.copiedBuffer("a\r\n12345".getBytes(java.nio.charset.StandardCharsets.US_ASCII)));
    file.complete();
    executor.runAll();

    assertNull(listener.body);
    RequestBodyRejection rejection = assertInstanceOf(RequestBodyRejection.class, listener.failure);
    assertEquals(com.robothy.s3.core.exception.S3ErrorCode.IncompleteBody, rejection.errorCode());
    assertEquals(0, countFiles());
  }

  /**
   * A chunk that goes past the decoded length that the request declares fails the body before its data is written,
   * rather than once the client has sent all of it.
   */
  @Test
  void failsAnAwsChunkedBodyThatGoesPastItsDecodedLengthBeforeTheBodyIsComplete() throws IOException {
    RequestBodyFile file = new RequestBodyFile(executor, ImmediateEventExecutor.INSTANCE, directory, listener,
        new AwsChunkedBodyDecoder(ChunkSignatures.UNVERIFIED, 1000));
    file.write(Unpooled.copiedBuffer(("100000\r\n" + "a".repeat(5000))
        .getBytes(java.nio.charset.StandardCharsets.US_ASCII)));
    executor.runAll();

    assertNull(listener.body);
    RequestBodyRejection rejection = assertInstanceOf(RequestBodyRejection.class, listener.failure,
        "Failed before the body is complete.");
    assertEquals(com.robothy.s3.core.exception.S3ErrorCode.IncompleteBody, rejection.errorCode());
    assertEquals(0, countFiles());
  }

  /**
   * The content is measured while it is written, so that it isn't read again to be stored; the body carries the
   * digests, whether it is mapped or only in its file.
   */
  @Test
  void measuresTheContentWhileItIsWritten() throws IOException {
    byte[] content = randomBytes(1000);
    for (long maxMappedBytes : new long[] {RequestBodyFile.MAX_MAPPED_BYTES, 999}) {
      RequestBodyFile file = new RequestBodyFile(executor, ImmediateEventExecutor.INSTANCE, directory, listener,
          maxMappedBytes, ContentDigests.accumulator(List.of(CheckSumAlgorithm.CRC64NVME, CheckSumAlgorithm.SHA256)));
      file.write(Unpooled.copiedBuffer(content, 0, 300));
      // A direct buffer, as Netty receives into, has no array.
      file.write(Unpooled.directBuffer(700).writeBytes(content, 300, 700));
      file.complete();
      executor.runAll();

      ByteBuf body = listener.body;
      try {
        Class<? extends ByteBuf> expected = maxMappedBytes == 999 ? FileBodyByteBuf.class : MappedFileByteBuf.class;
        assertInstanceOf(expected, body);
        assertDigestsOf(content, RequestBodies.contentDigests(body).orElseThrow(), CheckSumAlgorithm.CRC64NVME,
            CheckSumAlgorithm.SHA256);
        try (InputStream in = Files.newInputStream(RequestBodies.file(body).orElseThrow())) {
          assertArrayEquals(content, in.readAllBytes(), "The digests leave the content as it is.");
        }
      } finally {
        body.release();
        listener.body = null;
      }
    }
  }

  /**
   * An aws-chunked body is measured after it is decoded: the digests are of the content that the file holds.
   */
  @Test
  void measuresTheDecodedContentOfAnAwsChunkedBody() throws IOException {
    byte[] content = randomBytes(1000);
    byte[] encoded = ("3e8\r\n" + new String(content, java.nio.charset.StandardCharsets.ISO_8859_1)
        + "\r\n0\r\n\r\n").getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
    RequestBodyFile file = new RequestBodyFile(executor, ImmediateEventExecutor.INSTANCE, directory, listener,
        new AwsChunkedBodyDecoder(ChunkSignatures.UNVERIFIED, content.length),
        ContentDigests.accumulator(List.of(CheckSumAlgorithm.CRC32)));
    file.write(Unpooled.copiedBuffer(encoded));
    file.complete();
    executor.runAll();

    ByteBuf body = listener.body;
    try {
      assertDigestsOf(content, RequestBodies.contentDigests(body).orElseThrow(), CheckSumAlgorithm.CRC32);
    } finally {
      body.release();
    }
  }

  @Test
  void measuresNothingWithoutAnAccumulator() throws IOException {
    RequestBodyFile file = bodyFile(executor, directory);
    file.write(Unpooled.copiedBuffer(randomBytes(10)));
    file.complete();
    executor.runAll();

    ByteBuf body = listener.body;
    try {
      assertTrue(RequestBodies.contentDigests(body).isEmpty());
    } finally {
      body.release();
    }
  }

  static void assertDigestsOf(byte[] content, ContentDigests digests, CheckSumAlgorithm... algorithms)
      throws IOException {
    assertEquals(content.length, digests.size());
    assertEquals(S3ObjectUtils.etag(new ByteArrayInputStream(content)), digests.md5());
    for (CheckSumAlgorithm algorithm : algorithms) {
      assertArrayEquals(Checksums.compute(algorithm, new ByteArrayInputStream(content)),
          digests.checksum(algorithm).orElseThrow(), algorithm.name());
    }
  }

  private long countFiles() throws IOException {
    try (Stream<Path> files = Files.list(directory)) {
      return files.count();
    }
  }

  private static byte[] randomBytes(int size) {
    byte[] bytes = new byte[size];
    new Random(size).nextBytes(bytes);
    return bytes;
  }

  private static byte[] bytes(ByteBuf buf) {
    byte[] bytes = new byte[buf.readableBytes()];
    buf.getBytes(buf.readerIndex(), bytes);
    return bytes;
  }

  /**
   * An executor whose tasks run when the test runs them.
   */
  static final class ManualExecutor implements Executor {

    private final Queue<Runnable> tasks = new ArrayDeque<>();

    int runs;

    @Override
    public void execute(Runnable task) {
      tasks.add(task);
    }

    void runAll() {
      Runnable task;
      while ((task = tasks.poll()) != null) {
        runs++;
        task.run();
      }
    }

    boolean isIdle() {
      return tasks.isEmpty();
    }
  }

  private static final class RecordingListener implements RequestBodyFile.Listener {

    private int drained;

    private ByteBuf body;

    private Throwable failure;

    @Override
    public void drained() {
      drained++;
    }

    @Override
    public void completed(ByteBuf body) {
      this.body = body;
    }

    @Override
    public void failed(Throwable cause) {
      failure = cause;
    }
  }

}
