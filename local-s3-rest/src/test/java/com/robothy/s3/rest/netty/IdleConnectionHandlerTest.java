package com.robothy.s3.rest.netty;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.robothy.s3.core.storage.CompositeInputStream;
import com.robothy.s3.core.storage.ContentRetention;
import com.robothy.s3.core.storage.Storage;
import io.netty.channel.FileRegion;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.HttpChunkedInput;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.stream.ChunkedStream;
import io.netty.handler.stream.ChunkedWriteHandler;
import java.io.ByteArrayInputStream;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class IdleConnectionHandlerTest {

  private static final long TIMEOUT_MILLIS = 50;

  // Netty 4.2's IdleStateHandler reads the event loop's ticker, which advanceTimeBy() moves, while 4.1's reads
  // System.nanoTime(); passing real time as well makes the connection idle on both.
  private static void idle(EmbeddedChannel channel) {
    try {
      Thread.sleep(TIMEOUT_MILLIS * 2);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
    channel.advanceTimeBy(TIMEOUT_MILLIS * 2, TimeUnit.MILLISECONDS);
    channel.runScheduledPendingTasks();
  }

  private static EmbeddedChannel newChannel() {
    return new EmbeddedChannel(new IdleConnectionHandler(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS));
  }

  private static void receiveRequest(EmbeddedChannel channel) {
    channel.writeInbound(new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/bucket/key"));
  }

  @Test
  void closesIdleConnection() {
    EmbeddedChannel channel = newChannel();

    idle(channel);

    assertFalse(channel.isOpen());
  }

  @Test
  void keepsConnectionWithRequestInFlightOpen() {
    EmbeddedChannel channel = newChannel();
    receiveRequest(channel);

    idle(channel);
    assertTrue(channel.isOpen());

    channel.writeOutbound(new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK));
    idle(channel);
    assertFalse(channel.isOpen());
    channel.finishAndReleaseAll();
  }

  @Test
  void interimResponseDoesNotEndRequest() {
    EmbeddedChannel channel = newChannel();
    receiveRequest(channel);

    channel.writeOutbound(new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.CONTINUE));
    idle(channel);

    assertTrue(channel.isOpen());
    channel.finishAndReleaseAll();
  }

  @Test
  void streamedResponseEndsRequest() {
    EmbeddedChannel channel = newChannel();
    receiveRequest(channel);

    channel.writeOutbound(new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK));
    idle(channel);
    assertTrue(channel.isOpen());

    channel.writeOutbound(new HttpChunkedInput(new ChunkedStream(new ByteArrayInputStream(new byte[8]))));
    idle(channel);
    assertFalse(channel.isOpen());
    channel.finishAndReleaseAll();
  }

  /**
   * The content of an object stored in parts ends its response with a last chunk of its own, which is only written
   * behind this handler: the request is in flight until every part is sent, and no longer.
   */
  @Test
  void responseOfAnObjectStoredInPartsEndsRequest(@TempDir Path directory) {
    Storage files = Storage.createPersistent(directory);
    Long part = files.put("Hello".getBytes());
    StreamingRouterHttpResponse response = new StreamingRouterHttpResponse();
    response.status(HttpResponseStatus.OK).putHeader("Content-Length", 10);
    response.stream(new CompositeInputStream(List.<CompositeInputStream.Part>of(
        () -> files.getInputStream(part),
        () -> new ByteArrayInputStream("Local".getBytes())), ContentRetention.NONE));
    EmbeddedChannel channel = new EmbeddedChannel(new ChunkedWriteHandler(),
        new IdleConnectionHandler(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS), new LocalS3HttpResponseEncoder());
    receiveRequest(channel);

    channel.writeOutbound(response);
    assertInstanceOf(HttpResponse.class, channel.readOutbound());
    FileRegion region = assertInstanceOf(FileRegion.class, channel.readOutbound());
    idle(channel);
    assertTrue(channel.isOpen(), "The first part is still being written.");

    region.release();
    channel.runPendingTasks();
    idle(channel);
    assertFalse(channel.isOpen());
    channel.finishAndReleaseAll();
  }

}
