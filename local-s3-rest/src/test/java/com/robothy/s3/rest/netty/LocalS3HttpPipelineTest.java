package com.robothy.s3.rest.netty;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.robothy.netty.http.RouterHttpRequestHandler;
import com.robothy.netty.http.RouterHttpRequest;
import com.robothy.netty.router.ExceptionHandler;
import com.robothy.netty.router.Router;
import com.robothy.s3.core.exception.S3ErrorCode;
import com.robothy.s3.core.storage.FileRegionInputStream;
import com.robothy.s3.core.storage.Storage;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.channel.FileRegion;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.DecoderResult;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.DefaultLastHttpContent;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpObject;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.handler.stream.ChunkedWriteHandler;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.SocketException;
import java.io.InputStream;
import java.nio.channels.Channels;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.slf4j.LoggerFactory;
import tools.jackson.dataformat.xml.XmlMapper;

class LocalS3HttpPipelineTest {

  @TempDir
  Path directory;

  private static final long MAX_REQUEST_BODY_SIZE = 16;

  private static EmbeddedChannel channel(Router router) {
    return new EmbeddedChannel(new ChunkedWriteHandler(),
        new LocalS3HttpRequestDecoder(MAX_REQUEST_BODY_SIZE, new XmlMapper()),
        new LocalS3HttpResponseEncoder(),
        new LocalS3HttpMessageHandler(router));
  }

  private static Router router(RouterHttpRequestHandler handler) {
    Router router = mock(Router.class);
    when(router.match(any())).thenReturn(handler);
    return router;
  }

  private static DefaultHttpRequest request(HttpMethod method, long contentLength) {
    DefaultHttpRequest request = new DefaultHttpRequest(HttpVersion.HTTP_1_1, method, "/bucket/key");
    request.headers().set(HttpHeaderNames.CONTENT_LENGTH, contentLength);
    return request;
  }

  private static ByteBuf pooled(byte[] data) {
    return PooledByteBufAllocator.DEFAULT.buffer().writeBytes(data);
  }

  private static InputStream closeTracking(byte[] data, AtomicBoolean closed) {
    return new ByteArrayInputStream(data) {
      @Override
      public void close() throws IOException {
        closed.set(true);
        super.close();
      }
    };
  }

  @Test
  void releasesRequestBodyAfterHandling() {
    AtomicReference<String> receivedBody = new AtomicReference<>();
    EmbeddedChannel channel = channel(router((request, response) -> {
      receivedBody.set(request.getBody().toString(StandardCharsets.UTF_8));
      response.write("ok");
    }));

    ByteBuf content = pooled("hello".getBytes(StandardCharsets.UTF_8));
    channel.writeInbound(request(HttpMethod.PUT, 5), new DefaultLastHttpContent(content));

    assertEquals("hello", receivedBody.get());
    assertEquals(0, content.refCnt());
    FullHttpResponse response = channel.readOutbound();
    assertEquals(HttpResponseStatus.OK, response.status());
    assertEquals("ok", response.content().toString(StandardCharsets.UTF_8));
    assertEquals("2", response.headers().get(HttpHeaderNames.CONTENT_LENGTH));
    response.release();
    assertFalse(channel.finishAndReleaseAll());
  }

  private static FullHttpResponse exchange(EmbeddedChannel channel, HttpVersion version, String connection) {
    DefaultHttpRequest request = new DefaultHttpRequest(version, HttpMethod.GET, "/bucket/key");
    if (connection != null) {
      request.headers().set(HttpHeaderNames.CONNECTION, connection);
    }
    channel.writeInbound(request, LastHttpContent.EMPTY_LAST_CONTENT);
    return channel.readOutbound();
  }

  @Test
  void keepsHttp11ConnectionAliveByDefault() {
    EmbeddedChannel channel = channel(router((request, response) -> response.write("ok")));

    FullHttpResponse response = exchange(channel, HttpVersion.HTTP_1_1, null);

    assertEquals(HttpHeaderValues.KEEP_ALIVE.toString(), response.headers().get(HttpHeaderNames.CONNECTION));
    response.release();
    assertTrue(channel.isOpen());
    assertFalse(channel.finishAndReleaseAll());
  }

  @Test
  void closesHttp11ConnectionWhenClientAsksToClose() {
    EmbeddedChannel channel = channel(router((request, response) -> response.write("ok")));

    FullHttpResponse response = exchange(channel, HttpVersion.HTTP_1_1, "Close");

    assertEquals(HttpHeaderValues.CLOSE.toString(), response.headers().get(HttpHeaderNames.CONNECTION));
    response.release();
    assertFalse(channel.isOpen());
  }

  @Test
  void closesConnectionWhenCloseIsOneOfTheConnectionTokens() {
    EmbeddedChannel channel = channel(router((request, response) -> response.write("ok")));

    FullHttpResponse response = exchange(channel, HttpVersion.HTTP_1_1, "keep-alive, close");

    assertEquals(HttpHeaderValues.CLOSE.toString(), response.headers().get(HttpHeaderNames.CONNECTION));
    response.release();
    assertFalse(channel.isOpen());
  }

  @Test
  void keepsHttp10ConnectionAliveOnlyWhenAsked() {
    EmbeddedChannel keepAlive = channel(router((request, response) -> response.write("ok")));
    FullHttpResponse keepAliveResponse = exchange(keepAlive, HttpVersion.HTTP_1_0, "Keep-Alive");
    assertEquals(HttpHeaderValues.KEEP_ALIVE.toString(), keepAliveResponse.headers().get(HttpHeaderNames.CONNECTION));
    keepAliveResponse.release();
    assertTrue(keepAlive.isOpen());
    assertFalse(keepAlive.finishAndReleaseAll());

    EmbeddedChannel close = channel(router((request, response) -> response.write("ok")));
    FullHttpResponse closeResponse = exchange(close, HttpVersion.HTTP_1_0, null);
    assertEquals(HttpHeaderValues.CLOSE.toString(), closeResponse.headers().get(HttpHeaderNames.CONNECTION));
    closeResponse.release();
    assertFalse(close.isOpen());
  }

  @Test
  void streamsResponseBodyInChunks() throws IOException {
    byte[] data = new byte[200_000];
    new Random(1).nextBytes(data);
    AtomicBoolean closed = new AtomicBoolean();
    EmbeddedChannel channel = channel(router((request, response) ->
        ((StreamingRouterHttpResponse) response).stream(closeTracking(data, closed))
            .putHeader(HttpHeaderNames.CONTENT_LENGTH.toString(), data.length)));

    channel.writeInbound(request(HttpMethod.GET, 0), LastHttpContent.EMPTY_LAST_CONTENT);

    Object head = channel.readOutbound();
    assertInstanceOf(HttpResponse.class, head);
    assertFalse(head instanceof FullHttpResponse);
    assertEquals(String.valueOf(data.length), ((HttpResponse) head).headers().get(HttpHeaderNames.CONTENT_LENGTH));

    ByteArrayOutputStream received = new ByteArrayOutputStream();
    int chunks = 0;
    boolean last = false;
    Object message;
    while ((message = channel.readOutbound()) != null) {
      HttpContent content = (HttpContent) message;
      content.content().readBytes(received, content.content().readableBytes());
      last = content instanceof LastHttpContent;
      content.release();
      chunks++;
    }

    assertTrue(last);
    assertTrue(chunks > 1);
    assertArrayEquals(data, received.toByteArray());
    assertTrue(closed.get());
    channel.finishAndReleaseAll();
  }

  @Test
  void sendsFileRegionWithoutCopyingThroughAChunkedStream() throws IOException {
    byte[] data = "0123456789".getBytes(StandardCharsets.UTF_8);
    Storage storage = Storage.createPersistent(directory);
    Long id = storage.put(data);
    FileRegionInputStream content = assertInstanceOf(
        FileRegionInputStream.class, storage.getInputStream(id, 2, 4));
    EmbeddedChannel channel = channel(router((request, response) ->
        ((StreamingRouterHttpResponse) response).stream(content)
            .putHeader(HttpHeaderNames.CONTENT_LENGTH.toString(), content.getCount())));

    channel.writeInbound(request(HttpMethod.GET, 0), LastHttpContent.EMPTY_LAST_CONTENT);

    HttpResponse head = assertInstanceOf(HttpResponse.class, channel.readOutbound());
    assertEquals("4", head.headers().get(HttpHeaderNames.CONTENT_LENGTH));
    FileRegion region = assertInstanceOf(FileRegion.class, channel.readOutbound());
    assertEquals(2, region.position());
    assertEquals(4, region.count());
    ByteArrayOutputStream received = new ByteArrayOutputStream();
    assertEquals(4, region.transferTo(Channels.newChannel(received), 0));
    assertArrayEquals("2345".getBytes(StandardCharsets.UTF_8), received.toByteArray());
    assertInstanceOf(LastHttpContent.class, channel.readOutbound()).release();

    region.release();
    assertFalse(content.getChannel().isOpen());
    assertFalse(channel.finishAndReleaseAll());
  }

  @Test
  void rejectsDeclaredOversizedBodyWithoutContinue() {
    AtomicBoolean handled = new AtomicBoolean();
    EmbeddedChannel channel = channel(router((request, response) -> handled.set(true)));

    DefaultHttpRequest request = request(HttpMethod.PUT, MAX_REQUEST_BODY_SIZE + 1);
    request.headers().set(HttpHeaderNames.EXPECT, HttpHeaderValues.CONTINUE);
    channel.writeInbound(request);

    FullHttpResponse response = channel.readOutbound();
    assertEquals(HttpResponseStatus.BAD_REQUEST, response.status());
    assertTrue(response.content().toString(StandardCharsets.UTF_8).contains("EntityTooLarge"));
    response.release();
    assertNull(channel.readOutbound());
    assertFalse(channel.isOpen());
    assertFalse(handled.get());
  }

  @Test
  void rejectsChunkedBodyExceedingLimitAndReleasesBufferedContent() {
    AtomicBoolean handled = new AtomicBoolean();
    EmbeddedChannel channel = channel(router((request, response) -> handled.set(true)));

    DefaultHttpRequest request = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.PUT, "/bucket/key");
    HttpUtil.setTransferEncodingChunked(request, true);
    ByteBuf first = pooled(new byte[10]);
    ByteBuf second = pooled(new byte[10]);
    channel.writeInbound(request, new DefaultHttpContent(first), new DefaultLastHttpContent(second));

    FullHttpResponse response = channel.readOutbound();
    assertEquals(HttpResponseStatus.BAD_REQUEST, response.status());
    response.release();
    assertEquals(0, first.refCnt());
    assertEquals(0, second.refCnt());
    assertFalse(channel.isOpen());
    assertFalse(handled.get());
  }

  @Test
  void sendsContinueForBodyWithinLimit() {
    EmbeddedChannel channel = channel(router((request, response) ->
        response.write(request.getBody().toString(StandardCharsets.UTF_8))));

    DefaultHttpRequest request = request(HttpMethod.PUT, 4);
    request.headers().set(HttpHeaderNames.EXPECT, HttpHeaderValues.CONTINUE);
    channel.writeInbound(request);
    FullHttpResponse continueResponse = channel.readOutbound();
    assertEquals(HttpResponseStatus.CONTINUE, continueResponse.status());
    continueResponse.release();

    channel.writeInbound(new DefaultLastHttpContent(Unpooled.copiedBuffer("abcd", StandardCharsets.UTF_8)));
    FullHttpResponse response = channel.readOutbound();
    assertEquals("abcd", response.content().toString(StandardCharsets.UTF_8));
    response.release();
    assertFalse(channel.finishAndReleaseAll());
  }

  @Test
  void closesAttachedStreamWhenHandlerFails() {
    AtomicBoolean closed = new AtomicBoolean();
    Router router = router((request, response) -> {
      ((StreamingRouterHttpResponse) response).stream(closeTracking(new byte[8], closed));
      throw new IllegalStateException("boom");
    });
    ExceptionHandler<Throwable> exceptionHandler = (e, request, response) ->
        response.status(HttpResponseStatus.INTERNAL_SERVER_ERROR).write(e.getMessage());
    when(router.findExceptionHandler(any())).thenReturn(exceptionHandler);
    EmbeddedChannel channel = channel(router);

    channel.writeInbound(request(HttpMethod.GET, 0), LastHttpContent.EMPTY_LAST_CONTENT);

    assertTrue(closed.get());
    FullHttpResponse response = channel.readOutbound();
    assertEquals(HttpResponseStatus.INTERNAL_SERVER_ERROR, response.status());
    assertEquals("boom", response.content().toString(StandardCharsets.UTF_8));
    response.release();
    assertFalse(channel.finishAndReleaseAll());
  }

  @Test
  void closesConnectionWithoutResponseWhenClientResets() {
    EmbeddedChannel channel = channel(router((request, response) -> response.write("ok")));

    channel.pipeline().fireExceptionCaught(new SocketException("Connection reset"));

    assertNull(channel.readOutbound());
    assertFalse(channel.isOpen());
  }

  @Test
  void respondsWithServerErrorToUnexpectedException() {
    EmbeddedChannel channel = channel(router((request, response) -> response.write("ok")));

    channel.pipeline().fireExceptionCaught(new IllegalStateException("boom"));

    FullHttpResponse response = channel.readOutbound();
    assertEquals(HttpResponseStatus.INTERNAL_SERVER_ERROR, response.status());
    assertEquals(HttpHeaderValues.APPLICATION_XML.toString(), response.headers().get(HttpHeaderNames.CONTENT_TYPE));
    String body = response.content().toString(StandardCharsets.UTF_8);
    assertTrue(body.contains("<Code>InternalError</Code>"), body);
    assertFalse(body.contains("boom"), "The exception must not be revealed to the client.");
    response.release();
    assertFalse(channel.isOpen());
  }

  @Test
  void respondsWithS3ErrorWhenNoRouteMatches() {
    EmbeddedChannel channel = channel(router(null));

    channel.writeInbound(request(HttpMethod.PATCH, 0), LastHttpContent.EMPTY_LAST_CONTENT);

    FullHttpResponse response = channel.readOutbound();
    assertEquals(HttpResponseStatus.NOT_IMPLEMENTED, response.status());
    assertEquals(HttpHeaderValues.APPLICATION_XML.toString(), response.headers().get(HttpHeaderNames.CONTENT_TYPE));
    String body = response.content().toString(StandardCharsets.UTF_8);
    assertTrue(body.contains("<Code>NotImplemented</Code>"), body);
    response.release();
    assertFalse(channel.finishAndReleaseAll());
  }

  private static final RequestHeadVerifier REJECT_ALL =
      head -> new RequestHeadVerifier.Rejection(S3ErrorCode.SignatureDoesNotMatch, "The signature does not match.");

  private static EmbeddedChannel channel(Router router, RequestHeadVerifier headVerifier) {
    return new EmbeddedChannel(new ChunkedWriteHandler(),
        new LocalS3HttpRequestDecoder(MAX_REQUEST_BODY_SIZE, Long.MAX_VALUE, new XmlMapper(), headVerifier),
        new LocalS3HttpResponseEncoder(),
        new LocalS3HttpMessageHandler(router));
  }

  @Test
  void rejectsRequestWhoseHeadFailsVerificationWithoutContinue() {
    AtomicBoolean handled = new AtomicBoolean();
    EmbeddedChannel channel = channel(router((request, response) -> handled.set(true)), REJECT_ALL);

    DefaultHttpRequest request = request(HttpMethod.PUT, 4);
    request.headers().set(HttpHeaderNames.EXPECT, HttpHeaderValues.CONTINUE);
    channel.writeInbound(request);

    FullHttpResponse response = channel.readOutbound();
    assertEquals(HttpResponseStatus.valueOf(S3ErrorCode.SignatureDoesNotMatch.httpStatus()), response.status());
    assertEquals(HttpHeaderValues.CLOSE.toString(), response.headers().get(HttpHeaderNames.CONNECTION));
    String body = response.content().toString(StandardCharsets.UTF_8);
    assertTrue(body.contains("<Code>SignatureDoesNotMatch</Code>"), body);
    response.release();
    assertNull(channel.readOutbound(), "No 100 Continue is sent.");
    assertFalse(channel.isOpen());
    assertFalse(handled.get());
  }

  @Test
  void verifiesHeadOfRequestWithBodyBeforeReceivingTheBody() {
    AtomicReference<RouterHttpRequest> verifiedHead = new AtomicReference<>();
    EmbeddedChannel channel = channel(router((request, response) ->
        response.write(request.getBody().toString(StandardCharsets.UTF_8))), head -> {
          verifiedHead.set(head);
          return null;
        });

    channel.writeInbound(request(HttpMethod.PUT, 4));
    assertEquals("/bucket/key", verifiedHead.get().getPath());
    assertNull(verifiedHead.get().getBody());

    channel.writeInbound(new DefaultLastHttpContent(Unpooled.copiedBuffer("abcd", StandardCharsets.UTF_8)));
    FullHttpResponse response = channel.readOutbound();
    assertEquals("abcd", response.content().toString(StandardCharsets.UTF_8));
    response.release();
    assertFalse(channel.finishAndReleaseAll());
  }

  @Test
  void leavesRequestWithoutBodyToTheRouter() {
    EmbeddedChannel channel = channel(router((request, response) -> response.write("ok")), REJECT_ALL);

    channel.writeInbound(request(HttpMethod.GET, 0), LastHttpContent.EMPTY_LAST_CONTENT);

    FullHttpResponse response = channel.readOutbound();
    assertEquals(HttpResponseStatus.OK, response.status());
    response.release();
    assertTrue(channel.isOpen());
    assertFalse(channel.finishAndReleaseAll());
  }

  private static EmbeddedChannel channel(Router router, Queue<Runnable> executor) {
    return new EmbeddedChannel(new ChunkedWriteHandler(),
        new LocalS3HttpRequestDecoder(MAX_REQUEST_BODY_SIZE, new XmlMapper()),
        new LocalS3HttpResponseEncoder(),
        new LocalS3HttpMessageHandler(router, executor::add));
  }

  @Test
  void stopsReadingWhileRequestIsInFlight() {
    Queue<Runnable> executor = new ArrayDeque<>();
    EmbeddedChannel channel = channel(router((request, response) -> response.write("ok")), executor);

    channel.writeInbound(request(HttpMethod.GET, 0), LastHttpContent.EMPTY_LAST_CONTENT);

    assertFalse(channel.config().isAutoRead(), "No more is read while the request is handled.");
    assertNull(channel.readOutbound());

    executor.remove().run();
    channel.runPendingTasks();

    FullHttpResponse response = channel.readOutbound();
    assertEquals(HttpResponseStatus.OK, response.status());
    response.release();
    assertTrue(channel.config().isAutoRead(), "Reading resumes once the response is written.");
    assertFalse(channel.finishAndReleaseAll());
  }

  @Test
  void handlesPipelinedRequestsOneAtATimeInOrder() {
    Queue<Runnable> executor = new ArrayDeque<>();
    List<String> handled = new ArrayList<>();
    EmbeddedChannel channel = channel(router((request, response) -> {
      handled.add(request.getBody().toString(StandardCharsets.UTF_8));
      response.write(request.getBody().toString(StandardCharsets.UTF_8));
    }), executor);

    ByteBuf second = pooled("b".getBytes(StandardCharsets.UTF_8));
    channel.writeInbound(request(HttpMethod.PUT, 1), new DefaultLastHttpContent(pooled("a".getBytes(StandardCharsets.UTF_8))),
        request(HttpMethod.PUT, 1), new DefaultLastHttpContent(second));

    assertEquals(1, executor.size(), "The second request waits for the first one.");
    executor.remove().run();
    channel.runPendingTasks();
    FullHttpResponse first = channel.readOutbound();
    assertEquals("a", first.content().toString(StandardCharsets.UTF_8));
    first.release();
    assertFalse(channel.config().isAutoRead());

    assertEquals(1, executor.size());
    executor.remove().run();
    channel.runPendingTasks();
    FullHttpResponse response = channel.readOutbound();
    assertEquals("b", response.content().toString(StandardCharsets.UTF_8));
    response.release();
    assertEquals(List.of("a", "b"), handled);
    assertEquals(0, second.refCnt());
    assertTrue(channel.config().isAutoRead());
    assertFalse(channel.finishAndReleaseAll());
  }

  @Test
  void releasesBodiesOfPendingRequestsWhenConnectionCloses() {
    Queue<Runnable> executor = new ArrayDeque<>();
    EmbeddedChannel channel = channel(router((request, response) -> response.write("ok")), executor);

    ByteBuf second = pooled("b".getBytes(StandardCharsets.UTF_8));
    channel.writeInbound(request(HttpMethod.PUT, 1), new DefaultLastHttpContent(pooled("a".getBytes(StandardCharsets.UTF_8))),
        request(HttpMethod.PUT, 1), new DefaultLastHttpContent(second));
    channel.close();

    assertEquals(0, second.refCnt());
    // The request in flight still finishes, and releases its body, after the connection is closed.
    executor.remove().run();
    channel.runPendingTasks();
    channel.finishAndReleaseAll();
    assertTrue(executor.isEmpty());
  }

  private static void assertAnswered(EmbeddedChannel channel, HttpResponseStatus status, String content) {
    FullHttpResponse response = channel.readOutbound();
    assertNotNull(response, "No response; expected " + status);
    try {
      assertEquals(status, response.status());
      String body = response.content().toString(StandardCharsets.UTF_8);
      assertTrue(body.contains(content), body);
    } finally {
      response.release();
    }
  }

  /**
   * The requests that are answered without being handled: one whose target or head is refused, one that the HTTP codec
   * fails to decode, and one whose body is too large, which has arrived with it.
   */
  static Stream<Arguments> rejectedRequests() {
    DefaultHttpRequest undecodable = request(HttpMethod.GET, 0);
    undecodable.setDecoderResult(DecoderResult.failure(new IllegalArgumentException("boom")));
    return Stream.of(
        Arguments.of("InvalidURI", List.of(new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/bucket/%zz"),
            LastHttpContent.EMPTY_LAST_CONTENT)),
        Arguments.of("BadRequest", List.of(undecodable)),
        Arguments.of("EntityTooLarge", List.of(request(HttpMethod.PUT, MAX_REQUEST_BODY_SIZE + 1),
            new DefaultHttpContent(pooled(new byte[10])), new DefaultLastHttpContent(pooled(new byte[7])))));
  }

  /**
   * A client takes the first response for that of its first request, so a request that is pipelined after it isn't
   * rejected before that one is answered.
   */
  @ParameterizedTest(name = "{0}")
  @MethodSource("rejectedRequests")
  void answersTheRequestInFlightBeforeAPipelinedOneIsRejected(String error, List<HttpObject> rejected) {
    Queue<Runnable> executor = new ArrayDeque<>();
    EmbeddedChannel channel = channel(router((request, response) -> response.write("ok")), executor);

    channel.writeInbound(request(HttpMethod.GET, 0), LastHttpContent.EMPTY_LAST_CONTENT);
    channel.writeInbound(rejected.toArray());
    assertNull(channel.readOutbound(), "The rejection waits for the request in flight.");
    assertTrue(channel.isOpen());

    executor.remove().run();
    channel.runPendingTasks();

    assertAnswered(channel, HttpResponseStatus.OK, "ok");
    assertAnswered(channel, HttpResponseStatus.BAD_REQUEST, "<Code>" + error + "</Code>");
    assertFalse(channel.isOpen(), "Nothing of the rejected request is left to receive.");
    assertTrue(executor.isEmpty());
    rejected.forEach(message -> assertEquals(0, message instanceof HttpContent content
        && content != LastHttpContent.EMPTY_LAST_CONTENT ? content.refCnt() : 0));
    assertFalse(channel.finishAndReleaseAll());
  }

  /**
   * The rest of a rejected body is received before the connection is closed, wherever it was split.
   */
  @Test
  void receivesTheRestOfARejectedBodyOfAPipelinedRequest() {
    Queue<Runnable> executor = new ArrayDeque<>();
    EmbeddedChannel channel = channel(router((request, response) -> response.write("ok")), executor);

    channel.writeInbound(request(HttpMethod.GET, 0), LastHttpContent.EMPTY_LAST_CONTENT,
        request(HttpMethod.PUT, MAX_REQUEST_BODY_SIZE + 1), new DefaultHttpContent(pooled(new byte[10])));
    executor.remove().run();
    channel.runPendingTasks();

    assertAnswered(channel, HttpResponseStatus.OK, "ok");
    assertAnswered(channel, HttpResponseStatus.BAD_REQUEST, "<Code>EntityTooLarge</Code>");
    assertTrue(channel.isOpen(), "The end of the body is still to come.");
    assertTrue(channel.config().isAutoRead());

    channel.writeInbound(new DefaultLastHttpContent(pooled(new byte[7])));
    assertFalse(channel.isOpen());
    assertFalse(channel.finishAndReleaseAll());
  }

  /**
   * An interim response before the response of the request in flight would be taken for one of that request.
   */
  @Test
  void sendsContinueForAPipelinedRequestOnceTheOneInFlightIsAnswered() {
    Queue<Runnable> executor = new ArrayDeque<>();
    EmbeddedChannel channel = channel(router((request, response) -> response.write("ok")), executor);

    DefaultHttpRequest second = request(HttpMethod.PUT, 4);
    second.headers().set(HttpHeaderNames.EXPECT, HttpHeaderValues.CONTINUE);
    channel.writeInbound(request(HttpMethod.GET, 0), LastHttpContent.EMPTY_LAST_CONTENT, second);
    assertNull(channel.readOutbound());

    executor.remove().run();
    channel.runPendingTasks();
    assertAnswered(channel, HttpResponseStatus.OK, "ok");
    assertAnswered(channel, HttpResponseStatus.CONTINUE, "");

    channel.writeInbound(new DefaultLastHttpContent(Unpooled.copiedBuffer("abcd", StandardCharsets.UTF_8)));
    executor.remove().run();
    channel.runPendingTasks();
    assertAnswered(channel, HttpResponseStatus.OK, "ok");
    assertFalse(channel.finishAndReleaseAll());
  }

  /**
   * Run a request whose handler fails, and answer it with {@code status}; return what the handler logged.
   */
  private static List<ILoggingEvent> logsOfFailedRequest(HttpMethod method, HttpResponseStatus status, Level level) {
    Router router = router((request, response) -> {
      throw new IllegalStateException("boom");
    });
    ExceptionHandler<Throwable> exceptionHandler = (e, request, response) -> response.status(status);
    when(router.findExceptionHandler(any())).thenReturn(exceptionHandler);
    EmbeddedChannel channel = channel(router);

    Logger logger = (Logger) LoggerFactory.getLogger(LocalS3HttpMessageHandler.class);
    Level previousLevel = logger.getLevel();
    ListAppender<ILoggingEvent> appender = new ListAppender<>();
    appender.start();
    logger.addAppender(appender);
    logger.setLevel(level);
    try {
      channel.writeInbound(request(method, 0), LastHttpContent.EMPTY_LAST_CONTENT);
      FullHttpResponse response = channel.readOutbound();
      assertEquals(status, response.status());
      response.release();
    } finally {
      logger.detachAppender(appender);
      logger.setLevel(previousLevel);
      channel.finishAndReleaseAll();
    }
    return appender.list;
  }

  @Test
  void logsClientErrorsAtDebugWithoutStackTrace() {
    List<ILoggingEvent> events = logsOfFailedRequest(HttpMethod.HEAD, HttpResponseStatus.NOT_FOUND, Level.DEBUG);

    assertEquals(1, events.size());
    assertEquals(Level.DEBUG, events.get(0).getLevel());
    assertTrue(events.get(0).getFormattedMessage().contains("404"), events.get(0).getFormattedMessage());
    assertNull(events.get(0).getThrowableProxy());
  }

  @Test
  void logsStackTraceOfClientErrorsAtTrace() {
    List<ILoggingEvent> events = logsOfFailedRequest(HttpMethod.GET, HttpResponseStatus.BAD_REQUEST, Level.TRACE);

    assertEquals(1, events.size());
    assertEquals(Level.TRACE, events.get(0).getLevel());
    assertEquals("boom", events.get(0).getThrowableProxy().getMessage());
  }

  @Test
  void logsNothingForClientErrorsAtInfo() {
    assertTrue(logsOfFailedRequest(HttpMethod.GET, HttpResponseStatus.NOT_FOUND, Level.INFO).isEmpty());
  }

  @Test
  void logsNotImplementedAtWarnWithoutStackTrace() {
    List<ILoggingEvent> events = logsOfFailedRequest(HttpMethod.GET, HttpResponseStatus.NOT_IMPLEMENTED, Level.DEBUG);

    assertEquals(1, events.size());
    assertEquals(Level.WARN, events.get(0).getLevel());
    assertNull(events.get(0).getThrowableProxy());
  }

  @Test
  void logsServerErrorsAtErrorWithStackTrace() {
    List<ILoggingEvent> events = logsOfFailedRequest(HttpMethod.GET, HttpResponseStatus.INTERNAL_SERVER_ERROR, Level.DEBUG);

    assertEquals(1, events.size());
    assertEquals(Level.ERROR, events.get(0).getLevel());
    assertEquals("boom", events.get(0).getThrowableProxy().getMessage());
  }

}
