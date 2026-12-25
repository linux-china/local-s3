package com.robothy.s3.rest.netty;

import com.robothy.s3.core.exception.LocalS3Exception;
import com.robothy.s3.core.storage.HeapContent;
import com.robothy.s3.core.util.Checksums;
import com.robothy.s3.core.util.ContentDigests;
import com.robothy.s3.datatypes.enums.CheckSumAlgorithm;
import com.robothy.netty.http.RouterHttpRequest;
import com.robothy.netty.utils.RequestTargets;
import com.robothy.s3.core.exception.S3ErrorCode;
import com.robothy.s3.rest.LocalS3Config;
import com.robothy.s3.rest.constants.AmzHeaderNames;
import com.robothy.s3.rest.constants.AmzHeaderValues;
import com.robothy.s3.rest.utils.ChecksumHeaders;
import com.robothy.s3.rest.utils.ResponseUtils;
import com.robothy.s3.datatypes.response.S3Error;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.CompositeByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.DecoderResult;
import io.netty.handler.codec.MessageToMessageDecoder;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpObject;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.handler.codec.http.QueryStringDecoder;
import io.netty.handler.codec.http.TooLongHttpHeaderException;
import io.netty.handler.codec.http.TooLongHttpLineException;
import io.netty.util.ReferenceCountUtil;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.function.LongFunction;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.dataformat.xml.XmlMapper;

/**
 * Aggregates Netty HTTP messages into an {@linkplain RouterHttpRequest} for the router, handed on as a
 * {@linkplain ReceivedRequest} with what the connection knows about it. How a body is buffered, on the heap, in a file
 * or in heap chunks of the storage, is described in {@code docs/architecture.md#the-path-of-a-request}.
 *
 * <p>Why it works the way it does:
 * <ul>
 *   <li>Size limits and the {@linkplain RequestHeadVerifier} are applied before {@code 100 Continue}, so the body of a
 *   request that fails anyway is never uploaded. A rejection closes the connection, since the rest of the body would
 *   otherwise be read as the next request. A client that didn't ask for {@code 100 Continue} sends the body anyway:
 *   the connection is then closed once the body is drained, as closing it with unread input resets it, and the client
 *   gets the reset instead of the error.</li>
 *   <li>A request that the HTTP codec fails to decode is answered here and the connection closed: the codec discards
 *   the rest of the input after a failure, so the request would otherwise never be answered.</li>
 *   <li>The event loop never waits for the disk: a {@linkplain RequestBodyFile} writes on the body file executor, and
 *   the connection isn't read while more than {@value RequestBodyFile#HIGH_WATER_MARK} bytes wait, nor until the file is
 *   complete, so a fast client can't fill the memory and pipelined requests keep their order.</li>
 *   <li>What was already read behind a request in flight isn't decoded before that is answered: this decoder answers
 *   some requests itself, and a client takes the first response for that of its first request.</li>
 * </ul>
 */
public class LocalS3HttpRequestDecoder extends MessageToMessageDecoder<HttpObject> {

  private static final Logger log = LoggerFactory.getLogger(LocalS3HttpRequestDecoder.class);

  static final String BODY_FILE_PREFIX = "locals3-body-";

  /**
   * The {@code x-amz-content-sha256} of a signed payload: the hex encoded SHA-256 of the body as it is received.
   */
  private static final Pattern PAYLOAD_HASH = Pattern.compile("[0-9a-fA-F]{64}");

  /**
   * The most bytes of a rejected body that are discarded. It doesn't depend on {@link #maxRequestBodySize}, which a
   * body that is rejected for its size exceeds, but still ends a chunked body that never does.
   */
  static final long MAX_DISCARDED_BYTES = LocalS3Config.DEFAULT_MAX_REQUEST_BODY_SIZE;

  private final long maxRequestBodySize;

  private final long requestBodyFileThreshold;

  private final XmlMapper xmlMapper;

  private final RequestHeadVerifier headVerifier;

  /**
   * The directory that the temporary body files are created in; {@code null} for the default temporary directory.
   */
  private final Path bodyFileDirectory;

  /**
   * Runs the operations on the temporary body files.
   */
  private final Executor bodyFileExecutor;

  /**
   * Creates the writer of a body received into the heap, of the expected length; {@code null}, or an empty answer, to
   * buffer large bodies in files.
   */
  private final LongFunction<Optional<HeapContent.Writer>> heapBodyWriters;

  private RouterHttpRequest.RouterHttpRequestBuilder builder;

  /**
   * The head of the current request, if the verifier accepted it; handed to the verifier with the complete request.
   */
  private RouterHttpRequest verifiedHead;

  /**
   * What the verifier verified of {@link #verifiedHead}, which it is handed back with; {@code null} for nothing.
   */
  private Object headState;

  /**
   * Verifies the chunk signatures of the {@code aws-chunked} body of the current request while it is received;
   * {@code null} if the body is buffered as it is received.
   */
  private ChunkSignatures chunkSignatures;

  /**
   * The {@code x-amz-decoded-content-length} of the {@code aws-chunked} body of the current request.
   */
  private long decodedContentLength;

  /**
   * The algorithms of the checksums that a large body of the current request is measured with while it is written,
   * besides its MD5 digest; {@code null} if it isn't measured, since it isn't the content of an upload.
   */
  private Set<CheckSumAlgorithm> digestAlgorithms;

  /**
   * Buffers the body on the heap until it is written to {@link #bodyFile}.
   */
  private CompositeByteBuf body;

  private RequestBodyFile bodyFile;

  /**
   * Whether more bytes of {@link #bodyFile} wait to be written than it should hold.
   */
  private boolean bodyFileBacklogged;

  /**
   * Whether the last chunk of the body was received, and {@link #bodyFile} is being completed.
   */
  private boolean completingBody;

  /**
   * The messages received while {@linkplain #holdsMessages}, which are decoded afterwards.
   */
  private final Queue<HttpObject> heldMessages = new ArrayDeque<>();

  private long receivedBytes;

  /**
   * The most bytes the body of the current request may have on the wire.
   */
  private long receivedBytesLimit;

  private boolean rejected;

  /**
   * Whether the body of the rejected request is still arriving, and is discarded before the connection is closed.
   */
  private boolean drainingRejectedBody;

  /**
   * The write of the error that answers the request whose body is discarded.
   */
  private ChannelFuture rejectionWritten;

  /**
   * The bytes of the rejected body that were discarded.
   */
  private long discardedBytes;

  /**
   * Create a decoder that buffers request bodies on the heap.
   *
   * @param maxRequestBodySize max request body size in bytes.
   * @param xmlMapper used to render the error of oversized requests.
   */
  public LocalS3HttpRequestDecoder(long maxRequestBodySize, XmlMapper xmlMapper) {
    this(maxRequestBodySize, Long.MAX_VALUE, xmlMapper);
  }

  /**
   * Create a decoder that accepts the heads of all requests.
   *
   * @param maxRequestBodySize max request body size in bytes.
   * @param requestBodyFileThreshold size in bytes above which a request body is buffered in a temporary file.
   * @param xmlMapper used to render the error of oversized requests.
   */
  public LocalS3HttpRequestDecoder(long maxRequestBodySize, long requestBodyFileThreshold, XmlMapper xmlMapper) {
    this(maxRequestBodySize, requestBodyFileThreshold, xmlMapper, RequestHeadVerifier.ACCEPT_ALL);
  }

  /**
   * Create a decoder.
   *
   * @param maxRequestBodySize max request body size in bytes.
   * @param requestBodyFileThreshold size in bytes above which a request body is buffered in a temporary file.
   * @param xmlMapper used to render the error of rejected requests.
   * @param headVerifier verifies the head of a request with a body before the body is received.
   */
  public LocalS3HttpRequestDecoder(long maxRequestBodySize, long requestBodyFileThreshold, XmlMapper xmlMapper,
                                   RequestHeadVerifier headVerifier) {
    this(maxRequestBodySize, requestBodyFileThreshold, xmlMapper, headVerifier, null);
  }

  /**
   * Create a decoder.
   *
   * @param maxRequestBodySize max request body size in bytes.
   * @param requestBodyFileThreshold size in bytes above which a request body is buffered in a temporary file.
   * @param xmlMapper used to render the error of rejected requests.
   * @param headVerifier verifies the head of a request with a body before the body is received.
   * @param bodyFileDirectory the directory that the temporary body files are created in, which must exist;
   *     {@code null} for the default temporary directory.
   */
  public LocalS3HttpRequestDecoder(long maxRequestBodySize, long requestBodyFileThreshold, XmlMapper xmlMapper,
                                   RequestHeadVerifier headVerifier, Path bodyFileDirectory) {
    this(maxRequestBodySize, requestBodyFileThreshold, xmlMapper, headVerifier, bodyFileDirectory, Runnable::run);
  }

  /**
   * Create a decoder.
   *
   * @param maxRequestBodySize max request body size in bytes.
   * @param requestBodyFileThreshold size in bytes above which a request body is buffered in a temporary file.
   * @param xmlMapper used to render the error of rejected requests.
   * @param headVerifier verifies the head of a request with a body before the body is received.
   * @param bodyFileDirectory the directory that the temporary body files are created in, which must exist;
   *     {@code null} for the default temporary directory.
   * @param bodyFileExecutor runs the operations on the temporary body files, e.g. the executor of the requests, so
   *     that the event loop doesn't wait for the disk; {@code Runnable::run} runs them on the event loop.
   */
  public LocalS3HttpRequestDecoder(long maxRequestBodySize, long requestBodyFileThreshold, XmlMapper xmlMapper,
                                   RequestHeadVerifier headVerifier, Path bodyFileDirectory,
                                   Executor bodyFileExecutor) {
    this(maxRequestBodySize, requestBodyFileThreshold, xmlMapper, headVerifier, bodyFileDirectory, bodyFileExecutor,
        null);
  }

  /**
   * Create a decoder.
   *
   * @param maxRequestBodySize max request body size in bytes.
   * @param requestBodyFileThreshold size in bytes above which a request body isn't aggregated on the heap as it is
   *     received, but buffered in a temporary file, or received into the heap for the storage.
   * @param xmlMapper used to render the error of rejected requests.
   * @param headVerifier verifies the head of a request with a body before the body is received.
   * @param bodyFileDirectory the directory that the temporary body files are created in, which must exist;
   *     {@code null} for the default temporary directory.
   * @param bodyFileExecutor runs the operations on the large bodies, e.g. the executor of the requests, so that the
   *     event loop doesn't wait for the disk; {@code Runnable::run} runs them on the event loop.
   * @param heapBodyWriters creates the writer of a large body of the given expected length that is received into the
   *     heap for the storage, e.g. {@linkplain com.robothy.s3.core.storage.Storage#newHeapContentWriter(long)}, and
   *     throws a {@linkplain LocalS3Exception} if the body doesn't fit; {@code null}, or an empty answer, to buffer
   *     large bodies in files.
   */
  public LocalS3HttpRequestDecoder(long maxRequestBodySize, long requestBodyFileThreshold, XmlMapper xmlMapper,
                                   RequestHeadVerifier headVerifier, Path bodyFileDirectory,
                                   Executor bodyFileExecutor,
                                   LongFunction<Optional<HeapContent.Writer>> heapBodyWriters) {
    if (maxRequestBodySize <= 0) {
      throw new IllegalArgumentException("maxRequestBodySize must be positive.");
    }
    if (requestBodyFileThreshold < 0) {
      throw new IllegalArgumentException("requestBodyFileThreshold must not be negative.");
    }
    this.maxRequestBodySize = maxRequestBodySize;
    this.requestBodyFileThreshold = requestBodyFileThreshold;
    this.xmlMapper = xmlMapper;
    this.headVerifier = Objects.requireNonNull(headVerifier);
    this.bodyFileDirectory = bodyFileDirectory;
    this.bodyFileExecutor = Objects.requireNonNull(bodyFileExecutor);
    this.heapBodyWriters = heapBodyWriters;
  }

  /**
   * Prepare a directory for the temporary body files: create it if it doesn't exist.
   *
   * <p>The body files in it are kept: another server of the JVM may be receiving them, over the same data directory.
   * Those that a process which died left behind in the directory of a data directory are deleted when the store of
   * the directory is opened, see {@code UnreferencedContentSweeper}.
   *
   * @param directory the directory.
   * @throws IOException if the directory can't be created.
   */
  public static void prepareBodyFileDirectory(Path directory) throws IOException {
    Files.createDirectories(directory);
  }

  @Override
  public void handlerAdded(ChannelHandlerContext ctx) {
    ReadSuspensions.onResumed(ctx.channel(), () -> decodeHeldMessages(ctx));
  }

  @Override
  protected void decode(ChannelHandlerContext ctx, HttpObject msg, List<Object> out) {
    if (holdsMessages(ctx)) {
      // Released once it is decoded, or when the connection closes.
      heldMessages.add(ReferenceCountUtil.retain(msg));
      return;
    }
    decodeMessage(ctx, msg);
  }

  /**
   * Whether a request before the messages that arrive is still to be handed on, or to be answered, for which {@linkplain
   * LocalS3HttpMessageHandler} suspends reading.
   */
  private boolean holdsMessages(ChannelHandlerContext ctx) {
    return completingBody || ReadSuspensions.suspendedByAnother(ctx.channel(), this);
  }

  /**
   * Decode a message, and hand a complete request to the next handler.
   */
  private void decodeMessage(ChannelHandlerContext ctx, HttpObject msg) {
    if (rejected) {
      if (drainingRejectedBody) {
        drainRejectedBody(ctx, msg);
      }
      // The connection is closing after a rejected request; drop whatever is still arriving.
      return;
    }
    DecoderResult decoderResult = msg.decoderResult();
    if (decoderResult.isFailure()) {
      rejectMalformed(ctx, decoderResult.cause());
      return;
    }

    try {
      if (msg instanceof io.netty.handler.codec.http.HttpRequest request) {
        releaseBody(ctx);
        long contentLength = HttpUtil.getContentLength(request, -1L);
        long decodedLength = awsChunkedDecodedLength(request.headers());
        receivedBytesLimit = decodedLength < 0 ? maxRequestBodySize : awsChunkedEncodedLimit(decodedLength);
        if (decodedLength > maxRequestBodySize || contentLength > receivedBytesLimit) {
          rejectHead(ctx, request, contentLength, S3ErrorCode.EntityTooLarge, tooLargeMessage());
          return;
        }
        if (!startRequest(ctx, request, contentLength, decodedLength)) {
          return;
        }
      }

      if (msg instanceof HttpContent content && builder != null) {
        ByteBuf data = content.content();
        receivedBytes += data.readableBytes();
        if (receivedBytes > receivedBytesLimit) {
          rejectBody(ctx, msg instanceof LastHttpContent, S3ErrorCode.EntityTooLarge, tooLargeMessage());
          return;
        }

        if (bodyFile == null && receivedBytes > requestBodyFileThreshold) {
          writeBodyToFile(ctx);
        }
        if (bodyFile != null) {
          if (bodyFile.write(data.retain()) && !bodyFileBacklogged) {
            bodyFileBacklogged = true;
            ReadSuspensions.suspend(ctx.channel(), this);
          }
        } else {
          body.addComponent(true, data.retain());
        }

        if (msg instanceof LastHttpContent) {
          if (bodyFile != null) {
            // The request is handed on once the file is complete, see bodyFileCompleted().
            completingBody = true;
            ReadSuspensions.suspend(ctx.channel(), this);
            bodyFile.complete();
          } else {
            ByteBuf heapBody = body;
            body = null;
            if (chunkSignatures != null) {
              try {
                heapBody = decodeAwsChunked(heapBody);
              } catch (RequestBodyRejection rejection) {
                log.debug("Rejecting the body of a request on connection {}: {}", ctx.channel().id(),
                    rejection.getMessage());
                reject(ctx, rejection.errorCode(), rejection.getMessage());
                return;
              }
            }
            requestReceived(ctx, heapBody);
          }
        }
      }
    } catch (RuntimeException | Error e) {
      // Also after an Error: the rest of the body must not be taken for all of it.
      releaseBody(ctx);
      throw e;
    }
  }

  /**
   * Hand the request whose body is complete to the next handler.
   */
  private void requestReceived(ChannelHandlerContext ctx, ByteBuf requestBody) {
    // The body now belongs to the request; LocalS3HttpMessageHandler releases it.
    RouterHttpRequest request = builder.body(requestBody).build();
    builder = null;
    Object verification = null;
    if (verifiedHead != null) {
      RouterHttpRequest head = verifiedHead;
      Object state = headState;
      verifiedHead = null;
      headState = null;
      try {
        verification = headVerifier.requestReceived(head, request, state);
      } catch (RuntimeException | Error e) {
        requestBody.release();
        throw e;
      }
    }
    // The scheme of the connection, which a port that answers both HTTP and HTTPS only knows per connection, travels
    // with the request, like what the verifier verified of its head.
    ctx.fireChannelRead(new ReceivedRequest(request, ConnectionSchemes.of(ctx.channel()), verification));
  }

  /**
   * Decode an {@code aws-chunked} body that was buffered on the heap with the decoder of a body file, rather than with a
   * second decoder, so that a body is decoded alike whatever its size.
   *
   * @param encoded the body as it was received, which is released.
   * @return the decoded body, with its trailer.
   * @throws RequestBodyRejection if the body is malformed, or its signatures don't match.
   */
  private ByteBuf decodeAwsChunked(ByteBuf encoded) {
    AwsChunkedBodyDecoder decoder = new AwsChunkedBodyDecoder(chunkSignatures, decodedContentLength);
    List<ByteBuf> decoded = new ArrayList<>();
    try {
      decoder.decode(encoded, decoded);
      Map<String, String> trailer = decoder.finish();
      ByteBuf result = new AwsChunkedHeapByteBuf(decoded, trailer);
      // The composite owns the slices now.
      decoded.clear();
      return result;
    } finally {
      decoded.forEach(ByteBuf::release);
      encoded.release();
    }
  }

  /**
   * Hand on the request whose body file is complete. Called by a task of the event loop, like {@linkplain
   * #bodyFileFailed}, which only logs what the task throws: a failure, also an {@code Error}, is handed to the pipeline
   * here, or else the client would wait for a response that never comes.
   */
  private void bodyFileCompleted(ChannelHandlerContext ctx, ByteBuf mappedBody) {
    bodyFile = null;
    completingBody = false;
    bodyFileBacklogged = false;
    try {
      requestReceived(ctx, mappedBody);
    } catch (RuntimeException | Error e) {
      releaseBody(ctx);
      ctx.fireExceptionCaught(e);
      return;
    }
    // Decodes the held messages, unless the request is in flight now.
    ReadSuspensions.resume(ctx.channel(), this);
  }

  private void bodyFileFailed(ChannelHandlerContext ctx, Throwable cause) {
    if (cause instanceof RequestBodyRejection rejection) {
      log.debug("Rejecting the body of a request on connection {}: {}", ctx.channel().id(), rejection.getMessage());
      rejectBody(ctx, completingBody, rejection.errorCode(), rejection.getMessage());
      return;
    }
    log.warn("Failed to receive the body of a request on connection {}.", ctx.channel().id(), cause);
    try {
      rejectBody(ctx, completingBody, S3ErrorCode.InternalError, S3ErrorCode.InternalError.description());
    } catch (RuntimeException | Error e) {
      // E.g. the heap is still full; the pipeline closes the connection if it can't answer either.
      ctx.fireExceptionCaught(e);
    }
  }

  private void bodyFileDrained(ChannelHandlerContext ctx) {
    bodyFileBacklogged = false;
    if (!completingBody) {
      ReadSuspensions.resume(ctx.channel(), this);
    }
  }

  /**
   * Decode the held messages, until the next ones have to be held again. Those behind a rejected request are its body,
   * whose end closes the connection, or dropped.
   */
  private void decodeHeldMessages(ChannelHandlerContext ctx) {
    HttpObject msg;
    while (!holdsMessages(ctx) && (msg = heldMessages.poll()) != null) {
      try {
        decodeMessage(ctx, msg);
      } catch (RuntimeException | Error e) {
        ctx.fireExceptionCaught(e);
      } finally {
        ReferenceCountUtil.release(msg);
      }
    }
  }

  /**
   * Start aggregating a request, unless the verifier rejects its head.
   *
   * @return {@code false} if the request is rejected.
   */
  private boolean startRequest(ChannelHandlerContext ctx, io.netty.handler.codec.http.HttpRequest request,
                               long contentLength, long decodedLength) {
    // A request may repeat a header. AWS Signature Version 4 signs such a header with its values joined by
    // commas, in the order they were received, so keeping only the last one makes the signature of a request
    // with a repeated signed header mismatch. Each value is trimmed, like the canonical headers of SigV4.
    Map<String, String> headers = new HashMap<>();
    request.headers().forEach(header -> headers.merge(header.getKey().toLowerCase(Locale.ROOT),
        header.getValue().trim(), (values, value) -> values + "," + value));
    // An absolute-form target (e.g. "http://host/a") is converted to its path, "*" and others are not routable.
    RequestTargets.RequestTarget target = RequestTargets.parse(request.uri());
    if (target == null) {
      rejectHead(ctx, request, contentLength, S3ErrorCode.BadRequest, "The request target is not supported.");
      return false;
    }
    String uri = target.originForm();
    // The authority of an absolute-form target takes the place of the Host header (RFC 9112, section 3.2.2), which
    // the virtual-hosted-style routing reads the bucket from.
    if (target.authority() != null) {
      headers.put(HttpHeaderNames.HOST.toString(), target.authority());
    }
    // Only '&' separates parameters, like S3; netty also splits at ';' by default, so "prefix=a;b" became two.
    QueryStringDecoder queryStringDecoder = QueryStringDecoder.builder().semicolonIsNormalChar(true).build(uri);
    String path;
    Map<String, List<String>> parameters;
    try {
      path = queryStringDecoder.path();
      parameters = new HashMap<>(queryStringDecoder.parameters());
    } catch (IllegalArgumentException _) {
      // An escape that isn't two hexadecimal digits, e.g. %zz.
      rejectHead(ctx, request, contentLength, S3ErrorCode.InvalidURI, S3ErrorCode.InvalidURI.description());
      return false;
    }

    builder = RouterHttpRequest.builder()
        .method(request.method())
        .uri(uri)
        .httpVersion(request.protocolVersion())
        .headers(headers)
        .path(path)
        .params(parameters);

    digestAlgorithms = null;
    if (hasBody(request, contentLength)) {
      RouterHttpRequest head = builder.build();
      RequestHeadVerifier.Outcome outcome = headVerifier.verifyHead(head);
      if (outcome instanceof RequestHeadVerifier.Rejection rejection) {
        rejectHead(ctx, request, contentLength, rejection.errorCode(), rejection.message());
        return false;
      }
      verifiedHead = head;
      headState = outcome instanceof RequestHeadVerifier.Accepted accepted ? accepted.state() : null;
      decodedContentLength = decodedLength;
      chunkSignatures = decodedContentLength < 0 ? null : headVerifier.chunkSignatures(head, headState);
      // The body of a PUT is the content that PutObject and UploadPart store, which is then not read again to be
      // measured, nor to be verified against the hash of a signed payload. Another body is parsed, e.g. of a browser
      // form upload, and an append is read to be copied, so measuring them would be wasted. The content is stored with
      // the checksum that the request names, or else the default one, and every checksum computed adds to the time the
      // body takes to be received.
      if (HttpMethod.PUT.equals(request.method()) && head.header(AmzHeaderNames.X_AMZ_WRITE_OFFSET_BYTES).isEmpty()) {
        Set<CheckSumAlgorithm> named = ChecksumHeaders.namedAlgorithms(head);
        digestAlgorithms = named.isEmpty() ? EnumSet.of(Checksums.DEFAULT_ALGORITHM) : EnumSet.copyOf(named);
        if (head.header(AmzHeaderNames.X_AMZ_CONTENT_SHA256).filter(PAYLOAD_HASH.asMatchPredicate()).isPresent()) {
          digestAlgorithms.add(CheckSumAlgorithm.SHA256);
        }
      }
    }

    // No component limit: consolidating the components of a large body would copy it over and over.
    body = Unpooled.compositeBuffer(Integer.MAX_VALUE);
    receivedBytes = 0;
    if (contentLength > requestBodyFileThreshold && !receiveLargeBody(ctx, request, contentLength)) {
      return false;
    }

    if (HttpHeaderValues.CONTINUE.contentEqualsIgnoreCase(request.headers().get(HttpHeaderNames.EXPECT))) {
      ctx.writeAndFlush(new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.CONTINUE));
    }
    return true;
  }

  /**
   * The decoded length of a body that is {@code aws-chunked} encoded, in one of the formats that
   * {@linkplain AwsChunkedBodyDecoder} decodes.
   *
   * @return the {@code x-amz-decoded-content-length}; {@code -1} if the body isn't encoded so, or the length is missing
   *     or invalid, which the handler of the request then rejects.
   */
  private static long awsChunkedDecodedLength(HttpHeaders headers) {
    String payload = singleValue(headers, AmzHeaderNames.X_AMZ_CONTENT_SHA256);
    boolean awsChunked = AmzHeaderValues.STREAMING_AWS4_HMAC_SHA_256_PAYLOAD.equals(payload)
        || AmzHeaderValues.STREAMING_AWS4_HMAC_SHA256_PAYLOAD_TRAILER.equals(payload)
        || AmzHeaderValues.STREAMING_UNSIGNED_PAYLOAD.equals(payload)
        || AmzHeaderValues.STREAMING_UNSIGNED_PAYLOAD_TRAILER.equals(payload)
        || AmzHeaderValues.STREAMING_AWS4_ECDSA_P256_SHA256_PAYLOAD.equals(payload)
        || AmzHeaderValues.STREAMING_AWS4_ECDSA_P256_SHA256_PAYLOAD_TRAILER.equals(payload);
    String length = singleValue(headers, AmzHeaderNames.X_AMZ_DECODED_CONTENT_LENGTH);
    if (!awsChunked || length == null) {
      return -1;
    }
    try {
      return Math.max(Long.parseLong(length), -1);
    } catch (NumberFormatException _) {
      return -1;
    }
  }

  /**
   * The value of a header that is sent once, trimmed; {@code null} if it is missing or repeated, as the joined values
   * of a repeated header match no value the caller expects.
   */
  private static String singleValue(HttpHeaders headers, String name) {
    List<String> values = headers.getAll(name);
    return values.size() == 1 ? values.getFirst().trim() : null;
  }

  /**
   * The most bytes an {@code aws-chunked} body of {@code decodedLength} bytes may have on the wire, see
   * {@code docs/semantics.md#request-validation}. The decoder rejects a body whose decoded length differs from the
   * declared one, so this only bounds the chunk metadata: chunks of 8 KiB, the minimum of Amazon S3, with an ECDSA
   * signature add about 2%.
   */
  private static long awsChunkedEncodedLimit(long decodedLength) {
    return decodedLength + decodedLength / 32 + 64 * 1024;
  }

  private static boolean hasBody(io.netty.handler.codec.http.HttpRequest request, long contentLength) {
    return contentLength > 0 || HttpUtil.isTransferEncodingChunked(request);
  }

  /**
   * Receive a body whose declared length exceeds the threshold into the heap, for a storage that takes it over, or
   * else into a temporary file. Only the body of a {@code PUT} is received into the heap: it is the content that
   * {@code PutObject} and {@code UploadPart} store. The large body of another request, e.g. of a browser form upload or
   * of {@code PutVectors}, is parsed rather than stored as it is, so it would take the space of the storage twice.
   *
   * @return {@code false} if the request is rejected, because the storage can't hold the body.
   */
  private boolean receiveLargeBody(ChannelHandlerContext ctx, io.netty.handler.codec.http.HttpRequest request,
                                   long contentLength) {
    HeapContent.Writer heapWriter = null;
    // An aws-chunked body is decoded as it is received, into its decoded length.
    long expectedLength = chunkSignatures == null ? contentLength : decodedContentLength;
    if (heapBodyWriters != null && HttpMethod.PUT.equals(request.method())
        && expectedLength <= RequestBodyFile.MAX_MAPPED_BYTES) {
      try {
        heapWriter = heapBodyWriters.apply(expectedLength).orElse(null);
      } catch (LocalS3Exception e) {
        log.debug("Rejecting a body of {} bytes on connection {}: {}", expectedLength, ctx.channel().id(),
            e.getMessage());
        rejectHead(ctx, request, contentLength, e.getS3ErrorCode(), e.getMessage());
        return false;
      }
    }
    writeBodyToFile(ctx, heapWriter);
    return true;
  }

  /**
   * Move the body buffered so far to a temporary file, to which the rest of the body is written.
   */
  private void writeBodyToFile(ChannelHandlerContext ctx) {
    writeBodyToFile(ctx, null);
  }

  /**
   * Move the body buffered so far to a temporary file, or to the heap content of {@code heapWriter}, to which the rest
   * of the body is written.
   */
  private void writeBodyToFile(ChannelHandlerContext ctx, HeapContent.Writer heapWriter) {
    AwsChunkedBodyDecoder decoder = chunkSignatures == null ? null
        : new AwsChunkedBodyDecoder(chunkSignatures, decodedContentLength);
    RequestBodyFile.Listener listener = new RequestBodyFile.Listener() {
      @Override
      public void drained() {
        bodyFileDrained(ctx);
      }

      @Override
      public void completed(ByteBuf mappedBody) {
        bodyFileCompleted(ctx, mappedBody);
      }

      @Override
      public void failed(Throwable cause) {
        bodyFileFailed(ctx, cause);
      }
    };
    ContentDigests.Accumulator digests = digestAlgorithms == null ? null
        : ContentDigests.accumulator(digestAlgorithms);
    RequestBodyFile file = heapWriter == null
        ? new RequestBodyFile(bodyFileExecutor, ctx.executor(), bodyFileDirectory, listener, decoder, digests)
        : new RequestBodyFile(bodyFileExecutor, ctx.executor(), listener, decoder, heapWriter, digests);
    bodyFile = file;
    CompositeByteBuf buffered = body;
    body = null;
    file.write(buffered);
  }

  /**
   * Answer a request that the HTTP codec failed to decode. The cause is logged, but not revealed to the client.
   */
  private void rejectMalformed(ChannelHandlerContext ctx, Throwable cause) {
    log.debug("Rejecting a malformed request on connection {}: {}", ctx.channel().id(), String.valueOf(cause));
    switch (cause) {
      case TooLongHttpHeaderException _ ->
          reject(ctx, S3ErrorCode.RequestHeaderSectionTooLarge, S3ErrorCode.RequestHeaderSectionTooLarge.description());
      case TooLongHttpLineException _ ->
          reject(ctx, S3ErrorCode.BadRequest, "The request line exceeds the maximum allowed length.");
      default -> reject(ctx, S3ErrorCode.BadRequest, "An error occurred when parsing the HTTP request.");
    }
  }

  private String tooLargeMessage() {
    return "Your request body exceeds the maximum allowed size of " + maxRequestBodySize + " bytes.";
  }

  /**
   * Answer a request of which only the head was received with an S3 error. A client that waits for
   * {@code 100 Continue} doesn't send the body, so there is nothing to receive before the connection is closed.
   */
  private void rejectHead(ChannelHandlerContext ctx, io.netty.handler.codec.http.HttpRequest request,
                          long contentLength, S3ErrorCode errorCode, String message) {
    boolean nothingToReceive = !hasBody(request, contentLength)
        || HttpHeaderValues.CONTINUE.contentEqualsIgnoreCase(request.headers().get(HttpHeaderNames.EXPECT))
        || request instanceof io.netty.handler.codec.http.FullHttpRequest;
    rejectBody(ctx, nothingToReceive, errorCode, message);
  }

  /**
   * Answer the current request with an S3 error, and close the connection once nothing of its body is left to receive.
   *
   * @param received whether the body was received to its end, or none is going to be sent.
   */
  private void rejectBody(ChannelHandlerContext ctx, boolean received, S3ErrorCode errorCode, String message) {
    if (received) {
      reject(ctx, errorCode, message);
    } else {
      rejectAfterBody(ctx, errorCode, message);
    }
  }

  /**
   * Answer the current request with an S3 error and close the connection.
   */
  private void reject(ChannelHandlerContext ctx, S3ErrorCode errorCode, String message) {
    releaseHeldMessages();
    writeRejection(ctx, errorCode, message).addListener(ChannelFutureListener.CLOSE);
  }

  /**
   * Answer the current request with an S3 error now, and close the connection once the rest of its body is received.
   */
  private void rejectAfterBody(ChannelHandlerContext ctx, S3ErrorCode errorCode, String message) {
    drainingRejectedBody = true;
    discardedBytes = 0;
    rejectionWritten = writeRejection(ctx, errorCode, message);
  }

  /**
   * Discard a message of the body of a rejected request, and close the connection after its last one, or once more
   * than {@value #MAX_DISCARDED_BYTES} bytes are discarded, when the error is written.
   */
  private void drainRejectedBody(ChannelHandlerContext ctx, HttpObject msg) {
    if (msg instanceof HttpContent content) {
      discardedBytes += content.content().readableBytes();
    }
    if (msg instanceof LastHttpContent || msg.decoderResult().isFailure() || discardedBytes > MAX_DISCARDED_BYTES) {
      drainingRejectedBody = false;
      // The error may still wait for the client to read the response before it, and closing now would discard it.
      rejectionWritten.addListener(ChannelFutureListener.CLOSE);
    }
  }

  private ChannelFuture writeRejection(ChannelHandlerContext ctx, S3ErrorCode errorCode, String message) {
    rejected = true;
    releaseBody(ctx);

    // The headers and the body of an error report the same request and host IDs, like Amazon S3 does.
    String requestId = ResponseUtils.nextRequestId();
    String hostId = ResponseUtils.nextHostId();
    S3Error error = S3Error.builder()
        .code(errorCode.code())
        .message(message)
        .requestId(requestId)
        .hostId(hostId)
        .build();
    byte[] content;
    try {
      content = xmlMapper.writeValueAsBytes(error);
    } catch (JacksonException e) {
      throw new IllegalStateException(e);
    }

    FullHttpResponse response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1,
        HttpResponseStatus.valueOf(errorCode.httpStatus()), Unpooled.wrappedBuffer(content));
    response.headers()
        .set(HttpHeaderNames.CONTENT_TYPE, HttpHeaderValues.APPLICATION_XML)
        .set(HttpHeaderNames.CONTENT_LENGTH, content.length)
        .set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE)
        .set(AmzHeaderNames.X_AMZ_REQUEST_ID, requestId)
        .set(AmzHeaderNames.X_AMZ_ID_2, hostId);
    return ctx.writeAndFlush(response);
  }

  /**
   * Unlike {@linkplain MessageToMessageDecoder}, don't read on after a read that produced no request while reading is
   * suspended: the decoder hands its requests on directly, and a body chunk queued for its file produces none, so
   * reading on would defeat the suspension of the decoder, while the body file is backlogged or completed, and of
   * {@linkplain LocalS3HttpMessageHandler}, while a request is in flight. Reading is only suspended through
   * {@linkplain ReadSuspensions}, and resumed by whoever suspended it.
   */
  @Override
  public void channelReadComplete(ChannelHandlerContext ctx) {
    ctx.fireChannelReadComplete();
  }

  @Override
  public void channelInactive(ChannelHandlerContext ctx) throws Exception {
    releaseBody(ctx);
    releaseHeldMessages();
    super.channelInactive(ctx);
  }

  @Override
  public void handlerRemoved(ChannelHandlerContext ctx) throws Exception {
    // First, as giving the body up may resume reading, which decodes them.
    releaseHeldMessages();
    releaseBody(ctx);
    super.handlerRemoved(ctx);
  }

  /**
   * Give the body of the current request up, and stop suspending reading for it.
   */
  private void releaseBody(ChannelHandlerContext ctx) {
    builder = null;
    verifiedHead = null;
    headState = null;
    chunkSignatures = null;
    if (body != null) {
      body.release();
      body = null;
    }
    if (bodyFile != null) {
      bodyFile.discard();
      bodyFile = null;
    }
    if (bodyFileBacklogged || completingBody) {
      bodyFileBacklogged = false;
      completingBody = false;
      ReadSuspensions.resume(ctx.channel(), this);
    }
  }

  private void releaseHeldMessages() {
    HttpObject msg;
    while ((msg = heldMessages.poll()) != null) {
      ReferenceCountUtil.release(msg);
    }
  }

}
