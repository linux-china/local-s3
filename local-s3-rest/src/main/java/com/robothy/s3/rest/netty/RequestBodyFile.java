package com.robothy.s3.rest.netty;

import com.robothy.s3.core.exception.LocalS3Exception;
import com.robothy.s3.core.storage.HeapContent;
import com.robothy.s3.core.util.ContentDigests;
import io.netty.buffer.ByteBuf;
import io.netty.util.concurrent.EventExecutor;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The temporary file that the body of a request is written to, off the event loop; see
 * {@code docs/architecture.md#the-path-of-a-request}.
 *
 * <p>The event loop only queues chunks; every operation on the file runs on {@code executor}, one at a time and in order,
 * with the chunks queued at once written by one gathering write. {@linkplain #write(ByteBuf)} reports more than
 * {@value #HIGH_WATER_MARK} queued bytes, so the receiver stops reading until {@linkplain Listener#drained()} reports
 * {@value #LOW_WATER_MARK}. A body up to {@value #MAX_MAPPED_BYTES} bytes is memory-mapped
 * ({@linkplain MappedFileByteBuf}); a larger one can't be, since no {@code ByteBuf} holds more, and is read from the file
 * ({@linkplain FileBodyByteBuf}).
 *
 * <p>The same machinery decodes an {@code aws-chunked} body while writing ({@linkplain AwsChunkedBodyDecoder}), and, for
 * an {@code IN_MEMORY} service, writes into a {@linkplain HeapContent} that the storage takes over instead of a file, see
 * {@linkplain #RequestBodyFile(Executor, EventExecutor, Listener, AwsChunkedBodyDecoder, HeapContent.Writer,
 * ContentDigests.Accumulator)}. A failure of either fails the body with a {@linkplain RequestBodyRejection}. It may also
 * measure the content it writes, so that the content isn't read again to be stored. The listener is called on the event
 * loop, and not at all once the file is {@linkplain #discard() discarded}.
 */
final class RequestBodyFile {

  private static final Logger log = LoggerFactory.getLogger(RequestBodyFile.class);

  static final long HIGH_WATER_MARK = 4L << 20;

  static final long LOW_WATER_MARK = 1L << 20;

  /**
   * The bytes written before the file gives its thread up to the other tasks of the executor, e.g. when the executor is
   * a pool of platform threads that the requests are handled on too.
   */
  private static final long MAX_BYTES_PER_RUN = 64L << 20;

  /**
   * The largest body that is memory-mapped: a {@linkplain java.nio.MappedByteBuffer} holds at most
   * {@linkplain Integer#MAX_VALUE} bytes.
   */
  static final long MAX_MAPPED_BYTES = Integer.MAX_VALUE;

  /**
   * Receives the events of a body file, on the event loop.
   */
  interface Listener {

    /**
     * The queued bytes dropped to the low water mark, after {@linkplain #write(ByteBuf)} reported that they exceeded
     * the high water mark.
     */
    void drained();

    /**
     * The body is complete, after {@linkplain #complete()}.
     *
     * @param body the body memory-mapped from the file, or a {@linkplain FileBodyByteBuf} if the body is too large to
     *     be mapped, which the listener owns.
     */
    void completed(ByteBuf body);

    /**
     * The body failed to be written, e.g. because the disk is full, or the executor was shut down. The file is
     * deleted, and the chunks queued after the failure are released.
     *
     * @param cause the failure.
     */
    void failed(Throwable cause);
  }

  private final Executor executor;

  private final EventExecutor eventLoop;

  private final Path directory;

  private final Listener listener;

  /**
   * The largest body that is memory-mapped; a larger one is handed on as a {@linkplain FileBodyByteBuf}.
   */
  private final long maxMappedBytes;

  /**
   * Decodes the {@code aws-chunked} body as it is written; {@code null} to write the body as it is received.
   */
  private final AwsChunkedBodyDecoder decoder;

  /**
   * Receives the body into the heap instead of a file; {@code null} to write the body to a file.
   */
  private final HeapContent.Writer heapWriter;

  /**
   * Measures the content as it is written, i.e. after the {@linkplain #decoder}; {@code null} to measure nothing.
   */
  private final ContentDigests.Accumulator digests;

  // Guarded by this.

  private final ArrayDeque<ByteBuf> queue = new ArrayDeque<>();

  private long queuedBytes;

  private boolean backlogged;

  /**
   * Whether a run of the file operations is scheduled or running; at most one is.
   */
  private boolean running;

  private boolean completeRequested;

  private boolean discarded;

  /**
   * Whether the file was completed, failed, or discarded and deleted; nothing is done with it anymore.
   */
  private boolean done;

  private RejectedExecutionException rejection;

  // Only accessed by the run of the file operations.

  private Path file;

  private FileChannel channel;

  private long writtenBytes;

  /**
   * Create a body file, which is created on the disk once it is first written.
   *
   * @param executor runs the file operations.
   * @param eventLoop the event loop of the connection, which the listener is called on.
   * @param directory the directory of the file; {@code null} for the default temporary directory.
   * @param listener receives the events of the file.
   */
  RequestBodyFile(Executor executor, EventExecutor eventLoop, Path directory, Listener listener) {
    this(executor, eventLoop, directory, listener, null);
  }

  /**
   * Create a body file, which is created on the disk once it is first written.
   *
   * @param executor runs the file operations.
   * @param eventLoop the event loop of the connection, which the listener is called on.
   * @param directory the directory of the file; {@code null} for the default temporary directory.
   * @param listener receives the events of the file.
   * @param decoder decodes the {@code aws-chunked} body as it is written, so that the file holds the decoded content;
   *     {@code null} to write the body as it is received.
   */
  RequestBodyFile(Executor executor, EventExecutor eventLoop, Path directory, Listener listener,
                  AwsChunkedBodyDecoder decoder) {
    this(executor, eventLoop, directory, listener, decoder, null);
  }

  /**
   * Create a body file, which is created on the disk once it is first written.
   *
   * @param executor runs the file operations.
   * @param eventLoop the event loop of the connection, which the listener is called on.
   * @param directory the directory of the file; {@code null} for the default temporary directory.
   * @param listener receives the events of the file.
   * @param decoder decodes the {@code aws-chunked} body as it is written, so that the file holds the decoded content;
   *     {@code null} to write the body as it is received.
   * @param digests measures the content written to the file, whose digests the body carries, see
   *     {@linkplain RequestBodies#contentDigests}; {@code null} to measure nothing. This file owns it.
   */
  RequestBodyFile(Executor executor, EventExecutor eventLoop, Path directory, Listener listener,
                  AwsChunkedBodyDecoder decoder, ContentDigests.Accumulator digests) {
    this(executor, eventLoop, directory, listener, MAX_MAPPED_BYTES, decoder, null, digests);
  }

  /**
   * Create a body file, which is created on the disk once it is first written. For tests, which exercise the bodies
   * that are too large to be mapped with a lower limit.
   *
   * @param executor runs the file operations.
   * @param eventLoop the event loop of the connection, which the listener is called on.
   * @param directory the directory of the file; {@code null} for the default temporary directory.
   * @param listener receives the events of the file.
   * @param maxMappedBytes the largest body that is memory-mapped, at most {@value #MAX_MAPPED_BYTES}.
   * @param digests measures the content written to the file; {@code null} to measure nothing.
   */
  RequestBodyFile(Executor executor, EventExecutor eventLoop, Path directory, Listener listener,
                  long maxMappedBytes, ContentDigests.Accumulator digests) {
    this(executor, eventLoop, directory, listener, maxMappedBytes, null, null, digests);
  }

  /**
   * Create a body that is received into the heap rather than a file, for a storage that takes heap content over.
   *
   * @param executor runs the operations on the body.
   * @param eventLoop the event loop of the connection, which the listener is called on.
   * @param listener receives the events of the body; {@linkplain Listener#completed(ByteBuf)} with a
   *     {@linkplain HeapBodyByteBuf}.
   * @param decoder decodes the {@code aws-chunked} body as it is written; {@code null} to write the body as it is
   *     received.
   * @param heapWriter the writer of the content, whose expected length is reserved; this body owns it.
   * @param digests measures the content written to the heap, whose digests the body carries, see
   *     {@linkplain RequestBodies#contentDigests}; {@code null} to measure nothing. This body owns it.
   */
  RequestBodyFile(Executor executor, EventExecutor eventLoop, Listener listener, AwsChunkedBodyDecoder decoder,
                  HeapContent.Writer heapWriter, ContentDigests.Accumulator digests) {
    this(executor, eventLoop, null, listener, MAX_MAPPED_BYTES, decoder, Objects.requireNonNull(heapWriter), digests);
  }

  private RequestBodyFile(Executor executor, EventExecutor eventLoop, Path directory, Listener listener,
                          long maxMappedBytes, AwsChunkedBodyDecoder decoder, HeapContent.Writer heapWriter,
                          ContentDigests.Accumulator digests) {
    if (maxMappedBytes < 0 || maxMappedBytes > MAX_MAPPED_BYTES) {
      throw new IllegalArgumentException("maxMappedBytes must be between 0 and " + MAX_MAPPED_BYTES + ".");
    }
    this.maxMappedBytes = maxMappedBytes;
    this.executor = Objects.requireNonNull(executor);
    this.eventLoop = Objects.requireNonNull(eventLoop);
    this.directory = directory;
    this.listener = Objects.requireNonNull(listener);
    this.decoder = decoder;
    this.heapWriter = heapWriter;
    this.digests = digests;
  }

  /**
   * Queue a chunk of the body to be written.
   *
   * @param data the chunk, which this file owns.
   * @return whether the queued bytes exceed the high water mark, in which case {@linkplain Listener#drained()} is
   *     called once they dropped to the low water mark.
   */
  boolean write(ByteBuf data) {
    boolean start;
    boolean overHighWaterMark;
    synchronized (this) {
      if (discarded || completeRequested || done) {
        data.release();
        return false;
      }
      queue.add(data);
      queuedBytes += data.readableBytes();
      overHighWaterMark = queuedBytes > HIGH_WATER_MARK;
      backlogged |= overHighWaterMark;
      start = claimRun();
    }
    if (start) {
      schedule();
    }
    return overHighWaterMark;
  }

  /**
   * Complete the body once the queued chunks are written, and hand it to {@linkplain Listener#completed(ByteBuf)}.
   */
  void complete() {
    boolean start;
    synchronized (this) {
      completeRequested = true;
      start = claimRun();
    }
    if (start) {
      schedule();
    }
  }

  /**
   * Give the body up: release the queued chunks and delete the file, once a write in progress is done.
   */
  void discard() {
    boolean start;
    synchronized (this) {
      discarded = true;
      start = claimRun();
    }
    if (start) {
      schedule();
    }
  }

  private boolean claimRun() {
    if (running) {
      return false;
    }
    running = true;
    return true;
  }

  private void schedule() {
    try {
      executor.execute(this::run);
    } catch (RejectedExecutionException e) {
      // The server is shutting down: give the body up here, which only deletes the file.
      synchronized (this) {
        rejection = e;
      }
      run();
    } catch (Error e) {
      // E.g. no thread could be started, so nothing else gives the body up.
      fail(e);
    }
  }

  private enum Step { WRITE, YIELD, FINISH, GIVE_UP }

  /**
   * Run the queued operations on the file. Whatever they fail with fails the body, also an {@code Error}, e.g. of a full
   * heap: nothing else tells the connection, which would wait for the body, and keep the space reserved for it, forever.
   */
  private void run() {
    Throwable failure;
    try {
      if (!runOperations()) {
        return;
      }
      failure = rejection();
    } catch (IOException | RuntimeException | Error e) {
      failure = e;
    }
    fail(failure);
  }

  /**
   * Run the queued operations on the file, until none is left, or the file is complete.
   *
   * @return whether the body is to be given up, since it was discarded or the executor was shut down.
   */
  private boolean runOperations() throws IOException {
    long bytesThisRun = 0;
    while (true) {
      Step step;
      ByteBuf[] batch = null;
      long batchBytes = 0;
      synchronized (this) {
        if (done) {
          releaseQueue();
          running = false;
          return false;
        }
        if (discarded || rejection != null) {
          step = Step.GIVE_UP;
        } else if (!queue.isEmpty() && bytesThisRun >= MAX_BYTES_PER_RUN) {
          step = Step.YIELD;
        } else if (!queue.isEmpty()) {
          step = Step.WRITE;
          batch = queue.toArray(new ByteBuf[0]);
          batchBytes = queuedBytes;
          queue.clear();
        } else if (completeRequested) {
          step = Step.FINISH;
        } else {
          running = false;
          return false;
        }
      }

      switch (step) {
        case GIVE_UP -> {
          return true;
        }
        case FINISH -> {
          finish();
          return false;
        }
        case YIELD -> {
          try {
            // Still running: the next run goes on.
            executor.execute(this::run);
            return false;
          } catch (RejectedExecutionException e) {
            synchronized (this) {
              rejection = e;
            }
          }
        }
        default -> {
          try {
            writeBatch(batch, batchBytes);
          } finally {
            for (ByteBuf data : batch) {
              data.release();
            }
          }
          bytesThisRun += batchBytes;
          drained(batchBytes);
        }
      }
    }
  }

  private void drained(long writtenBatchBytes) {
    boolean drained = false;
    synchronized (this) {
      queuedBytes -= writtenBatchBytes;
      if (backlogged && queuedBytes <= LOW_WATER_MARK) {
        backlogged = false;
        drained = true;
      }
    }
    if (drained) {
      notifyListener(listener::drained, () -> { });
    }
  }

  private synchronized IOException rejection() {
    return rejection == null ? null
        : new IOException("The request body can't be written: the server is shutting down.", rejection);
  }

  private void open() throws IOException {
    if (heapWriter == null && channel == null) {
      file = directory == null
          ? Files.createTempFile(LocalS3HttpRequestDecoder.BODY_FILE_PREFIX, ".tmp")
          : Files.createTempFile(directory, LocalS3HttpRequestDecoder.BODY_FILE_PREFIX, ".tmp");
      channel = FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE);
    }
  }

  private void writeBatch(ByteBuf[] batch, long batchBytes) throws IOException {
    open();
    if (decoder == null) {
      write(batch, batchBytes);
      return;
    }
    List<ByteBuf> decoded = new ArrayList<>();
    try {
      long decodedBytes = 0;
      for (ByteBuf data : batch) {
        decoder.decode(data, decoded);
      }
      for (ByteBuf data : decoded) {
        decodedBytes += data.readableBytes();
      }
      write(decoded.toArray(new ByteBuf[0]), decodedBytes);
    } finally {
      for (ByteBuf data : decoded) {
        data.release();
      }
    }
  }

  private void write(ByteBuf[] batch, long batchBytes) throws IOException {
    if (digests != null) {
      for (ByteBuf data : batch) {
        for (ByteBuffer buffer : data.nioBuffers()) {
          digests.update(buffer);
        }
      }
    }
    if (heapWriter != null) {
      writeToHeap(batch, batchBytes);
      return;
    }
    List<ByteBuffer> buffers = new ArrayList<>(batch.length);
    for (ByteBuf data : batch) {
      Collections.addAll(buffers, data.nioBuffers());
    }
    ByteBuffer[] nioBuffers = buffers.toArray(new ByteBuffer[0]);
    long remaining = batchBytes;
    while (remaining > 0) {
      remaining -= channel.write(nioBuffers);
    }
    writtenBytes += batchBytes;
  }

  private void writeToHeap(ByteBuf[] batch, long batchBytes) {
    try {
      for (ByteBuf data : batch) {
        for (ByteBuffer buffer : data.nioBuffers()) {
          heapWriter.write(buffer);
        }
      }
    } catch (LocalS3Exception e) {
      // E.g. more bytes than the request declared, which don't fit the budget of the storage.
      throw new RequestBodyRejection(e.getS3ErrorCode(), e.getMessage());
    }
    writtenBytes += batchBytes;
  }

  private void finish() throws IOException {
    Map<String, String> trailer = decoder == null ? null : decoder.finish();
    ContentDigests contentDigests = digests == null ? null : digests.finish();
    ByteBuf body = heapWriter == null ? fileBody(trailer, contentDigests) : heapBody(trailer, contentDigests);
    synchronized (this) {
      done = true;
      running = false;
    }
    notifyListener(() -> listener.completed(body), body::release);
  }

  private ByteBuf heapBody(Map<String, String> trailer, ContentDigests contentDigests) {
    HeapContent content = heapWriter.finish();
    try {
      return new HeapBodyByteBuf(content, trailer, contentDigests);
    } catch (RuntimeException | Error e) {
      // The writer gives nothing back anymore once it is finished.
      content.release();
      throw e;
    }
  }

  /**
   * Map the complete file as the body, or hand it on unmapped if it is too large to be mapped. The body owns the file
   * from then on.
   */
  private ByteBuf fileBody(Map<String, String> trailer, ContentDigests contentDigests) throws IOException {
    open();
    ByteBuf body;
    if (writtenBytes > maxMappedBytes) {
      FileBodyByteBuf fileBody = new FileBodyByteBuf(file, writtenBytes);
      fileBody.awsChunkedTrailer(trailer);
      fileBody.contentDigests(contentDigests);
      body = fileBody;
    } else {
      MappedFileByteBuf mapped = MappedFileByteBuf.map(channel, file, writtenBytes);
      mapped.awsChunkedTrailer(trailer);
      mapped.contentDigests(contentDigests);
      body = mapped;
    }
    // The mapping outlives the channel.
    channel.close();
    channel = null;
    file = null;
    return body;
  }

  /**
   * Delete the file, and report the failure unless the body was discarded.
   *
   * @param cause the failure; {@code null} if the body was discarded.
   */
  private void fail(Throwable cause) {
    try {
      closeAndDelete();
    } finally {
      synchronized (this) {
        done = true;
        releaseQueue();
        running = false;
      }
      if (cause != null) {
        notifyListener(() -> listener.failed(cause), () -> { });
      }
    }
  }

  private void closeAndDelete() {
    if (heapWriter != null) {
      heapWriter.discard();
    }
    if (channel != null) {
      try {
        channel.close();
      } catch (IOException e) {
        log.debug("Failed to close temporary request body file {}.", file, e);
      }
      channel = null;
    }
    if (file != null) {
      try {
        Files.deleteIfExists(file);
      } catch (IOException e) {
        log.warn("Failed to delete temporary request body file {}.", file, e);
        file.toFile().deleteOnExit();
      }
      file = null;
    }
  }

  private void releaseQueue() {
    ByteBuf data;
    while ((data = queue.poll()) != null) {
      data.release();
    }
    queuedBytes = 0;
  }

  /**
   * Call the listener on the event loop, unless the body was discarded meanwhile, which only the event loop does.
   */
  private void notifyListener(Runnable call, Runnable ifDiscarded) {
    try {
      eventLoop.execute(() -> {
        boolean discardedMeanwhile;
        synchronized (this) {
          discardedMeanwhile = discarded;
        }
        (discardedMeanwhile ? ifDiscarded : call).run();
      });
    } catch (RejectedExecutionException _) {
      // The event loop has terminated, and the connection with it.
      ifDiscarded.run();
    }
  }

}
