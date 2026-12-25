package com.robothy.s3.rest.netty;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpStatusClass;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.handler.stream.ChunkedInput;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.handler.timeout.IdleStateHandler;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Closes connections that have had no reads or writes for the idle timeout, so that idle keep-alive
 * connections don't pile up.
 *
 * <p>A connection whose request is being handled is never closed: handling a request, or writing a streamed
 * response, may take longer than the timeout without any I/O on the connection. One whose request is still being
 * received is, as nothing else ends the request of a client that vanished without closing its connection, unless it is
 * this server that doesn't read, e.g. while the body waits for the disk. The handler must sit on
 * the channel's event loop between the HTTP codec and {@linkplain io.netty.handler.stream.ChunkedWriteHandler}'s
 * callers, where it sees Netty {@linkplain HttpRequest}s and the response messages before they are chunked.
 */
public class IdleConnectionHandler extends IdleStateHandler {

  private static final Logger log = LoggerFactory.getLogger(IdleConnectionHandler.class);

  /**
   * Requests received whose response hasn't been written completely. Only accessed on the event loop.
   */
  private int inFlightRequests;

  /**
   * Whether the end of the last request received is still to come. Only accessed on the event loop.
   */
  private boolean receivingRequest;

  /**
   * Whether the server didn't read the connection for some of the time since its last read, which is then no measure of
   * how long the client has been silent. Only accessed on the event loop.
   */
  private boolean readSuspended;

  /**
   * Create a handler.
   *
   * @param idleTimeoutSeconds seconds without reads or writes after which an idle connection is closed.
   */
  public IdleConnectionHandler(long idleTimeoutSeconds) {
    this(idleTimeoutSeconds, TimeUnit.SECONDS);
  }

  IdleConnectionHandler(long idleTimeout, TimeUnit unit) {
    super(0, 0, idleTimeout, unit);
  }

  @Override
  public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
    if (msg instanceof HttpRequest) {
      inFlightRequests++;
      receivingRequest = true;
    }
    if (msg instanceof LastHttpContent) {
      receivingRequest = false;
    }
    super.channelRead(ctx, msg);
  }

  @Override
  public void channelReadComplete(ChannelHandlerContext ctx) throws Exception {
    super.channelReadComplete(ctx);
    readSuspended = !ctx.channel().config().isAutoRead();
  }

  @Override
  public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
    if (isEndOfResponse(msg)) {
      promise = promise.unvoid();
      promise.addListener(future -> inFlightRequests = Math.max(0, inFlightRequests - 1));
    }
    super.write(ctx, msg, promise);
  }

  /**
   * A response ends with a full response, the last content, or the chunked input of a streamed body, whichever type it
   * has: its last chunk is only written behind this handler, which never sees it.
   * An interim response, e.g. {@code 100 Continue}, doesn't end the request.
   */
  private static boolean isEndOfResponse(Object msg) {
    if (msg instanceof HttpResponse response && response.status().codeClass() == HttpStatusClass.INFORMATIONAL) {
      return false;
    }
    return msg instanceof LastHttpContent || msg instanceof ChunkedInput<?>;
  }

  @Override
  protected void channelIdle(ChannelHandlerContext ctx, IdleStateEvent evt) {
    if (inFlightRequests == 0 || isClientSilentInRequest(ctx)) {
      log.debug("Closing idle connection {}.", ctx.channel().id());
      ctx.close();
    }
  }

  /**
   * Whether the client owes the rest of its request, and could have sent it for the whole idle time. A request before
   * it, which may still be handled, isn't the client's to finish. After a time that the server didn't read for, the
   * client gets another one.
   */
  private boolean isClientSilentInRequest(ChannelHandlerContext ctx) {
    boolean suspendedBefore = readSuspended;
    readSuspended = !ctx.channel().config().isAutoRead();
    return receivingRequest && inFlightRequests == 1 && !suspendedBefore && !readSuspended;
  }

}
