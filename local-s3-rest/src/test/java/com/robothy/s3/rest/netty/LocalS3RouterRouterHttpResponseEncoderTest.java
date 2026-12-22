package com.robothy.s3.rest.netty;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import com.robothy.netty.http.RouterHttpResponse;
import com.robothy.s3.core.storage.CompositeInputStream;
import com.robothy.s3.core.storage.ContentRetention;
import com.robothy.s3.core.storage.Storage;
import io.netty.buffer.ByteBuf;
import io.netty.channel.DefaultFileRegion;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.EncoderException;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.handler.stream.ChunkedInput;
import java.io.ByteArrayInputStream;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LocalS3RouterRouterHttpResponseEncoderTest {

  /**
   * The content of an object stored in parts is sent part by part, and one part at a time: a file-backed part as a
   * file region, and any other part chunk by chunk, so that no file is read through the heap on the event loop and
   * no more than one part is open.
   */
  @Test
  void sendsEveryPartOfAnObjectStoredInPartsTheWayItSupports(@TempDir Path directory) throws Exception {
    Storage files = Storage.createPersistent(directory);
    Long first = files.put("Hello".getBytes());
    Long third = files.put("S3!".getBytes());
    StreamingRouterHttpResponse response = new StreamingRouterHttpResponse();
    response.status(HttpResponseStatus.OK).putHeader("Content-Length", 13);
    response.stream(new CompositeInputStream(List.<CompositeInputStream.Part>of(
        () -> files.getInputStream(first),
        () -> new ByteArrayInputStream("Local".getBytes()),
        () -> files.getInputStream(third)), ContentRetention.NONE));

    EmbeddedChannel channel = new EmbeddedChannel(new LocalS3HttpResponseEncoder());
    try {
      assertTrue(channel.writeOutbound(response));
      assertInstanceOf(HttpResponse.class, channel.readOutbound());
      ChunkedInput<Object> content = assertInstanceOf(ChunkedInput.class, channel.readOutbound());

      DefaultFileRegion region1 = assertInstanceOf(DefaultFileRegion.class, content.readChunk(channel.alloc()));
      assertEquals(5, region1.count());
      assertNull(content.readChunk(channel.alloc()), "The next part waits for the region to be written.");
      region1.release();

      ByteBuf chunk = assertInstanceOf(ByteBuf.class, content.readChunk(channel.alloc()));
      byte[] bytes = new byte[chunk.readableBytes()];
      chunk.readBytes(bytes);
      chunk.release();
      assertArrayEquals("Local".getBytes(), bytes);

      DefaultFileRegion region3 = assertInstanceOf(DefaultFileRegion.class, content.readChunk(channel.alloc()));
      assertEquals(3, region3.count());
      assertFalse(content.isEndOfInput());
      region3.release();

      assertEquals(LastHttpContent.EMPTY_LAST_CONTENT, content.readChunk(channel.alloc()));
      assertTrue(content.isEndOfInput());
      content.close();
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  /**
   * No header can carry a control character, which the metadata of an object may have all the same, so that the object
   * stays readable.
   */
  @Test
  void controlCharactersOfAHeaderAreSentAsSpaces() {
    StreamingRouterHttpResponse response = new StreamingRouterHttpResponse();
    response.status(HttpResponseStatus.OK)
        .putHeader("Content-Type", "text/plain;\r\ncharset=utf-8\n")
        .putHeader("x-amz-meta-a", " \u0000a\tb\u007F")
        .putHeader("x-amz-meta-b", "\n")
        .putHeader("x-amz-meta-c", "\u00e9 c");
    response.stream(new ByteArrayInputStream("Hello".getBytes()));

    EmbeddedChannel channel = new EmbeddedChannel(new LocalS3HttpResponseEncoder());
    try {
      assertTrue(channel.writeOutbound(response));
      HttpResponse encoded = assertInstanceOf(HttpResponse.class, channel.readOutbound());
      assertEquals("text/plain;  charset=utf-8", encoded.headers().get("Content-Type"));
      assertEquals("a\tb", encoded.headers().get("x-amz-meta-a"));
      assertEquals("", encoded.headers().get("x-amz-meta-b"));
      assertEquals("\u00e9 c", encoded.headers().get("x-amz-meta-c"));
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  /** Nothing else closes the content of a response that isn't sent, e.g. the file of an object. */
  @Test
  void aResponseWithAnInvalidHeaderNameReleasesItsContent() {
    AtomicInteger closed = new AtomicInteger();
    StreamingRouterHttpResponse streaming = new StreamingRouterHttpResponse();
    streaming.status(HttpResponseStatus.OK).putHeader("x-amz-meta-a b", "c");
    streaming.stream(new ByteArrayInputStream("Hello".getBytes()) {
      @Override
      public void close() {
        closed.incrementAndGet();
      }
    });
    RouterHttpResponse buffered = new RouterHttpResponse();
    buffered.status(HttpResponseStatus.OK).putHeader("x-amz-meta-a b", "c").write("Hello");

    for (RouterHttpResponse response : List.of(streaming, buffered)) {
      ByteBuf body = response.getBody();
      EmbeddedChannel channel = new EmbeddedChannel(new LocalS3HttpResponseEncoder());
      try {
        assertThrows(EncoderException.class, () -> channel.writeOutbound(response));
        assertNull(channel.readOutbound());
        assertEquals(0, body.refCnt());
      } finally {
        channel.finishAndReleaseAll();
      }
    }
    assertEquals(1, closed.get());
  }

  @Test
  void inFlightRequestsAreAwaited() throws Exception {
    InFlightRequests requests = new InFlightRequests();
    assertTrue(requests.awaitIdle(0, TimeUnit.MILLISECONDS));
    requests.begin();
    requests.begin();
    assertFalse(requests.awaitIdle(10, TimeUnit.MILLISECONDS));

    CompletableFuture<Boolean> idle = CompletableFuture.supplyAsync(() -> {
      try {
        return requests.awaitIdle(10, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        throw new IllegalStateException(e);
      }
    });
    requests.end();
    assertEquals(1, requests.count());
    requests.end();
    assertTrue(idle.get(10, TimeUnit.SECONDS));
    requests.end();
    assertEquals(0, requests.count(), "An extra end doesn't count below zero.");
  }

}
