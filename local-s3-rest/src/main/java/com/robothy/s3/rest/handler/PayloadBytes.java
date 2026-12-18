package com.robothy.s3.rest.handler;

import com.robothy.s3.rest.netty.RequestBodies;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.Charset;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.function.Consumer;

/**
 * The bytes of a request body, read by index, so that the payload of a request can be verified in place, whether its
 * {@code ByteBuf} holds the body or the body is only in a file, see {@linkplain RequestBodies#fileOnly}.
 *
 * <p>The indexes are {@code long}s, relative to the start of the body, from {@code 0} to {@linkplain #length()}.
 */
abstract sealed class PayloadBytes implements AutoCloseable {

  /**
   * The bytes of a body.
   *
   * @param body the body of a request; {@code null} for an empty one.
   * @return the bytes, which the caller closes.
   */
  static PayloadBytes of(ByteBuf body) {
    if (body == null) {
      return new BufferBytes(Unpooled.EMPTY_BUFFER);
    }
    return RequestBodies.fileOnly(body)
        .<PayloadBytes>map(file -> new FileBytes(file, RequestBodies.length(body)))
        .orElseGet(() -> new BufferBytes(body));
  }

  abstract long length();

  abstract String toString(long index, int count, Charset charset);

  /**
   * Update a digest with the bytes of a region, without copying them if they are in memory.
   */
  abstract void digest(MessageDigest digest, long index, long count);

  /**
   * Hand all the bytes to a consumer, a piece at a time, in order, without copying them if they are in memory.
   *
   * @param consumer receives each piece, which is released once the consumer returns; a slice of it that the consumer
   *     retains stays valid only until the next piece.
   */
  abstract void forEachPiece(Consumer<ByteBuf> consumer);

  @Override
  public void close() {
  }

  /**
   * The readable bytes of a {@code ByteBuf}, which are never more than {@linkplain Integer#MAX_VALUE}.
   */
  static final class BufferBytes extends PayloadBytes {

    private final ByteBuf buffer;

    private final int start;

    BufferBytes(ByteBuf buffer) {
      this.buffer = buffer;
      this.start = buffer.readerIndex();
    }

    @Override
    long length() {
      return buffer.readableBytes();
    }

    @Override
    String toString(long index, int count, Charset charset) {
      return buffer.toString(start + Math.toIntExact(index), count, charset);
    }

    @Override
    void digest(MessageDigest digest, long index, long count) {
      if (count > 0) {
        for (ByteBuffer nioBuffer : buffer.nioBuffers(start + Math.toIntExact(index), Math.toIntExact(count))) {
          digest.update(nioBuffer);
        }
      }
    }

    @Override
    void forEachPiece(Consumer<ByteBuf> consumer) {
      // A slice of its own, whose reader index the consumer moves, so that the body is left unread.
      ByteBuf piece = buffer.retainedSlice(start, buffer.readableBytes());
      try {
        consumer.accept(piece);
      } finally {
        piece.release();
      }
    }
  }

  /**
   * The bytes of a file, read in pieces of {@linkplain #BUFFER_SIZE} through one buffer.
   */
  static final class FileBytes extends PayloadBytes {

    private static final int BUFFER_SIZE = 1024 * 1024;

    private final Path file;

    private final long length;

    private final FileChannel channel;

    private ByteBuffer buffer;

    FileBytes(Path file, long length) {
      this.file = file;
      this.length = length;
      try {
        this.channel = FileChannel.open(file, StandardOpenOption.READ);
      } catch (IOException e) {
        throw new UncheckedIOException("Failed to open the request body file " + file + ".", e);
      }
    }

    @Override
    long length() {
      return length;
    }

    @Override
    String toString(long index, int count, Charset charset) {
      checkIndex(index, count);
      byte[] bytes = new byte[count];
      readFully(ByteBuffer.wrap(bytes), index);
      return new String(bytes, charset);
    }

    @Override
    void digest(MessageDigest digest, long index, long count) {
      checkIndex(index, count);
      forEachPiece(index, count, piece -> digest.update(piece));
    }

    @Override
    void forEachPiece(Consumer<ByteBuf> consumer) {
      forEachPiece(0, length, piece -> {
        ByteBuf wrapped = Unpooled.wrappedBuffer(piece);
        try {
          consumer.accept(wrapped);
        } finally {
          wrapped.release();
        }
      });
    }

    /**
     * Read a region of the file into the buffer, a piece at a time.
     */
    private void forEachPiece(long index, long count, Consumer<ByteBuffer> consumer) {
      if (buffer == null) {
        buffer = ByteBuffer.allocate((int) Math.min(BUFFER_SIZE, Math.max(length, 1)));
      }
      long position = index;
      long remaining = count;
      while (remaining > 0) {
        buffer.clear().limit((int) Math.min(buffer.capacity(), remaining));
        readFully(buffer, position);
        buffer.flip();
        position += buffer.remaining();
        remaining -= buffer.remaining();
        consumer.accept(buffer);
      }
    }

    @Override
    public void close() {
      try {
        channel.close();
      } catch (IOException e) {
        throw new UncheckedIOException("Failed to close the request body file " + file + ".", e);
      }
    }

    private void readFully(ByteBuffer target, long position) {
      try {
        long at = position;
        while (target.hasRemaining()) {
          int read = channel.read(target, at);
          if (read < 0) {
            throw new IOException("The request body file " + file + " ended before " + length + " bytes.");
          }
          at += read;
        }
      } catch (IOException e) {
        throw new UncheckedIOException("Failed to read the request body file " + file + ".", e);
      }
    }

    private void checkIndex(long index, long count) {
      if (index < 0 || count < 0 || index > length - count) {
        throw new IndexOutOfBoundsException("index: " + index + ", count: " + count + ", length: " + length);
      }
    }
  }

}
