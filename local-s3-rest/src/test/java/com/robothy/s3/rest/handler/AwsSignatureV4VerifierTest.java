package com.robothy.s3.rest.handler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import com.robothy.netty.http.RouterHttpRequest;
import com.robothy.s3.core.exception.S3ErrorCode;
import com.robothy.s3.rest.handler.AwsSignatureV4Verifier.VerificationResult;
import com.robothy.s3.rest.netty.ChunkSignatures;
import com.robothy.s3.rest.netty.RequestBodies;
import com.robothy.s3.core.util.ContentDigests;
import com.robothy.s3.datatypes.enums.CheckSumAlgorithm;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.CompositeByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies requests from the examples of the AWS Signature Version 4 documentation.
 */
class AwsSignatureV4VerifierTest {

  private static final String ACCESS_KEY_ID = "AKIAIOSFODNN7EXAMPLE";

  private static final String SECRET_ACCESS_KEY = "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY";

  private static final String AMZ_DATE = "20130524T000000Z";

  private static final byte[] JUNK = "junk".getBytes(StandardCharsets.US_ASCII);

  private final AwsSignatureV4Verifier verifier = new AwsSignatureV4Verifier(ACCESS_KEY_ID, SECRET_ACCESS_KEY,
      Clock.fixed(Instant.parse("2013-05-24T00:00:00Z"), ZoneOffset.UTC));

  /**
   * The "PUT Object" example of
   * <a href="https://docs.aws.amazon.com/AmazonS3/latest/API/sig-v4-header-based-auth.html">sig-v4-header-based-auth</a>.
   */
  @Test
  void verifiesThePayloadHashAgainstTheBody() {
    Map<String, String> headers = putObjectHeaders();

    assertVerified(headers, PUT_OBJECT_PATH, HttpMethod.PUT, PUT_OBJECT_CONTENT, 7, 15);

    // The signature is valid, the body isn't the one it names.
    byte[] tampered = "Welcome to Amazon S4.".getBytes(StandardCharsets.UTF_8);
    assertEquals(S3ErrorCode.XAmzContentSHA256Mismatch,
        verify(headers, PUT_OBJECT_PATH, HttpMethod.PUT, tampered, 7, 15).errorCode());
  }

  @Test
  void verifiesTheSignatureBeforeTheBodyIsReceived() {
    Map<String, String> headers = putObjectHeaders();
    VerificationResult result = verifyHead(headers, PUT_OBJECT_PATH, HttpMethod.PUT);
    assertTrue(result.authenticated(), () -> result.errorCode() + ": " + result.message());

    headers.put("authorization", authorization(PUT_OBJECT_SIGNED_HEADERS, "0".repeat(64)));
    assertEquals(S3ErrorCode.SignatureDoesNotMatch, verifyHead(headers, PUT_OBJECT_PATH, HttpMethod.PUT).errorCode());

    headers.put("authorization", putObjectHeaders().get("authorization").replace(ACCESS_KEY_ID, "UNKNOWNKEY"));
    assertEquals(S3ErrorCode.InvalidAccessKeyId, verifyHead(headers, PUT_OBJECT_PATH, HttpMethod.PUT).errorCode());
  }

  @Test
  void verifiesTheSignatureWithoutPayloadHashOnlyWithTheBody() {
    Map<String, String> headers = putObjectHeaders();
    headers.remove("x-amz-content-sha256");
    headers.put("authorization", authorization("date;host;x-amz-date;x-amz-storage-class", "0".repeat(64)));

    // The signature covers the hash of the body, so the head only passes the checks of the credential and the time.
    assertTrue(verifyHead(headers, PUT_OBJECT_PATH, HttpMethod.PUT).authenticated());
    assertRejected(headers, PUT_OBJECT_PATH, HttpMethod.PUT, PUT_OBJECT_CONTENT, 7);

    headers.put("authorization", headers.get("authorization").replace(ACCESS_KEY_ID, "UNKNOWNKEY"));
    assertEquals(S3ErrorCode.InvalidAccessKeyId, verifyHead(headers, PUT_OBJECT_PATH, HttpMethod.PUT).errorCode());
  }

  private static final String PUT_OBJECT_PATH = "/test%24file.text";

  private static final String PUT_OBJECT_SIGNED_HEADERS = "date;host;x-amz-content-sha256;x-amz-date;x-amz-storage-class";

  private static final byte[] PUT_OBJECT_CONTENT = "Welcome to Amazon S3.".getBytes(StandardCharsets.UTF_8);

  private static Map<String, String> putObjectHeaders() {
    Map<String, String> headers = new HashMap<>();
    headers.put("date", "Fri, 24 May 2013 00:00:00 GMT");
    headers.put("host", "examplebucket.s3.amazonaws.com");
    headers.put("x-amz-date", AMZ_DATE);
    headers.put("x-amz-storage-class", "REDUCED_REDUNDANCY");
    headers.put("x-amz-content-sha256", "44ce7dd67c959e0d3524ffac1771dfbba87d2b6b4b4e99e42034a8b803f8b072");
    headers.put("authorization", authorization(PUT_OBJECT_SIGNED_HEADERS,
        "98ad721746da40c64f1a55b78f14c238d841ea1380cd77a1b5971af0ece108bd"));
    return headers;
  }

  private VerificationResult verifyHead(Map<String, String> headers, String path, HttpMethod method) {
    return verifyHead(headers, path, method, verifier);
  }

  private static VerificationResult verifyHead(Map<String, String> headers, String path, HttpMethod method,
                                               AwsSignatureV4Verifier verifier) {
    return verifier.verifyHead(RouterHttpRequest.builder()
        .method(method)
        .uri(path)
        .httpVersion(HttpVersion.HTTP_1_1)
        .headers(new HashMap<>(headers))
        .path(path)
        .params(new HashMap<>())
        .build());
  }

  /**
   * The example of
   * <a href="https://docs.aws.amazon.com/AmazonS3/latest/API/sigv4-streaming.html">sigv4-streaming</a>,
   * which uploads 66560 bytes in chunks of 64 KB.
   */
  @Test
  void verifiesChunkSignaturesAcrossBufferComponents() {
    Map<String, String> headers = new HashMap<>();
    headers.put("content-encoding", "aws-chunked");
    headers.put("content-length", "66824");
    headers.put("host", "s3.amazonaws.com");
    headers.put("x-amz-content-sha256", "STREAMING-AWS4-HMAC-SHA256-PAYLOAD");
    headers.put("x-amz-date", AMZ_DATE);
    headers.put("x-amz-decoded-content-length", "66560");
    headers.put("x-amz-storage-class", "REDUCED_REDUNDANCY");
    headers.put("authorization", authorization(
        "content-encoding;content-length;host;x-amz-content-sha256;x-amz-date;x-amz-decoded-content-length;x-amz-storage-class",
        "4f232c4386841ef735655705268965c44a0e4690baa4adea153f7db9fa80a0a9"));

    byte[] encoded = chunkedBody();
    assertEquals(66824, encoded.length);
    String path = "/examplebucket/chunkObject.txt";
    assertTrue(verifyHead(headers, path, HttpMethod.PUT).authenticated(),
        "The chunk signatures are verified once the body is received.");
    // Split the body within chunk headers, within chunk data and between a chunk and its CRLF.
    int[] cuts = {10, 40_000, 88 + 65_537, 88 + 65_538 + 30, encoded.length - 40};
    assertVerified(headers, path, HttpMethod.PUT, encoded, cuts);

    byte[] tamperedData = encoded.clone();
    tamperedData[88 + 65_538 + 86 + 10] = 'b';
    assertRejected(headers, path, HttpMethod.PUT, tamperedData, cuts);

    // A missing CRLF after the final chunk is tolerated, but a body ending within chunk data is not.
    byte[] withoutFinalCrlf = Arrays.copyOf(encoded, encoded.length - 2);
    assertVerified(headers, path, HttpMethod.PUT, withoutFinalCrlf, 10);
    byte[] truncated = Arrays.copyOf(encoded, encoded.length - 100);
    assertRejected(headers, path, HttpMethod.PUT, truncated, 10);
  }

  /**
   * A body larger than 2 GiB is only in a file, which no {@code ByteBuf} holds: its payload hash and its chunk signatures
   * are verified by reading the file. The chunked body is larger than the window the file is read through.
   */
  @Test
  void verifiesThePayloadOfABodyThatIsOnlyInAFile(@TempDir Path directory) throws IOException {
    Map<String, String> headers = putObjectHeaders();
    assertTrue(verifyFileBody(directory, headers, PUT_OBJECT_PATH, PUT_OBJECT_CONTENT).authenticated());
    assertEquals(S3ErrorCode.XAmzContentSHA256Mismatch, verifyFileBody(directory, headers, PUT_OBJECT_PATH,
        "Welcome to Amazon S4.".getBytes(StandardCharsets.UTF_8)).errorCode());

    Map<String, String> chunked = chunkedHeaders();
    String path = "/examplebucket/chunkObject.txt";
    byte[] encoded = chunkedBody();
    assertTrue(verifyFileBody(directory, chunked, path, encoded).authenticated());
    byte[] tampered = encoded.clone();
    tampered[88 + 65_538 + 86 + 10] = 'b';
    assertEquals(S3ErrorCode.SignatureDoesNotMatch, verifyFileBody(directory, chunked, path, tampered).errorCode());
    assertEquals(S3ErrorCode.SignatureDoesNotMatch,
        verifyFileBody(directory, chunked, path, Arrays.copyOf(encoded, encoded.length - 100)).errorCode());
  }

  /**
   * The SHA-256 of a large body that was measured while it was received is the hash that the payload is verified with,
   * so the body isn't read again; see {@code docs/architecture.md#the-path-of-a-request}.
   */
  @Test
  void verifiesThePayloadHashWithTheMeasuredOne(@TempDir Path directory) throws IOException {
    Map<String, String> headers = putObjectHeaders();
    byte[] tampered = "Welcome to Amazon S4.".getBytes(StandardCharsets.UTF_8);

    assertTrue(verifyFileBody(directory, headers, PUT_OBJECT_PATH, tampered,
        measured(PUT_OBJECT_CONTENT, CheckSumAlgorithm.SHA256)).authenticated(), "The file isn't read.");
    assertEquals(S3ErrorCode.XAmzContentSHA256Mismatch, verifyFileBody(directory, headers, PUT_OBJECT_PATH,
        PUT_OBJECT_CONTENT, measured(tampered, CheckSumAlgorithm.SHA256)).errorCode());
    assertEquals(S3ErrorCode.XAmzContentSHA256Mismatch, verifyFileBody(directory, headers, PUT_OBJECT_PATH, tampered,
        measured(PUT_OBJECT_CONTENT, CheckSumAlgorithm.CRC32)).errorCode(),
        "A body measured without its SHA-256 is read for it.");
  }

  private static ContentDigests measured(byte[] content, CheckSumAlgorithm algorithm) {
    ContentDigests.Accumulator accumulator = ContentDigests.accumulator(List.of(algorithm));
    accumulator.update(content, 0, content.length);
    return accumulator.finish();
  }

  private VerificationResult verifyFileBody(Path directory, Map<String, String> headers, String path,
                                            byte[] content) throws IOException {
    return verifyFileBody(directory, headers, path, content, null);
  }

  private VerificationResult verifyFileBody(Path directory, Map<String, String> headers, String path,
                                            byte[] content, ContentDigests digests) throws IOException {
    Path file = Files.write(Files.createTempFile(directory, "body", ".tmp"), content);
    ByteBuf body = RequestBodies.fileBody(file, digests);
    try {
      return verifier.verify(RouterHttpRequest.builder().method(HttpMethod.PUT).uri(path).path(path)
          .httpVersion(HttpVersion.HTTP_1_1).headers(new HashMap<>(headers)).params(new HashMap<>()).body(body)
          .build());
    } finally {
      body.release();
      assertFalse(Files.exists(file), "Releasing the body deletes its file.");
    }
  }

  private static byte[] chunkedBody() {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    writeChunk(out, 65_536, "ad80c730a21e5b8d04586a2213dd63b9a0e99e0e2307b0ade35a65485a288648");
    writeChunk(out, 1_024, "0055627c9e194cb4542bae2aa5492e3c1575bbb81b612b7d234b86a503ef5497");
    writeChunk(out, 0, "b6c6ea8a5354eaf15b3cb7646744f4275b71ea724fed81ceb9323e279d449df9");
    return out.toByteArray();
  }

  private static void writeChunk(ByteArrayOutputStream out, int size, String signature) {
    out.writeBytes((Integer.toHexString(size) + ";chunk-signature=" + signature + "\r\n")
        .getBytes(StandardCharsets.US_ASCII));
    byte[] data = new byte[size];
    Arrays.fill(data, (byte) 'a');
    out.writeBytes(data);
    out.writeBytes("\r\n".getBytes(StandardCharsets.US_ASCII));
  }

  private void assertVerified(Map<String, String> headers, String path, HttpMethod method,
                              byte[] content, int... cuts) {
    VerificationResult result = verify(headers, path, method, content, cuts);
    assertTrue(result.authenticated(), () -> result.errorCode() + ": " + result.message());
  }

  private void assertRejected(Map<String, String> headers, String path, HttpMethod method,
                              byte[] content, int... cuts) {
    assertEquals(S3ErrorCode.SignatureDoesNotMatch, verify(headers, path, method, content, cuts).errorCode());
  }

  /**
   * Verify a request whose body is a composite buffer made of {@code content} split at {@code cuts},
   * preceded by junk bytes that have already been read.
   */
  private VerificationResult verify(Map<String, String> headers, String path, HttpMethod method,
                                    byte[] content, int... cuts) {
    ByteBuf body = compositeBody(content, cuts);
    try {
      RouterHttpRequest request = RouterHttpRequest.builder()
          .method(method)
          .uri(path)
          .httpVersion(HttpVersion.HTTP_1_1)
          .headers(new HashMap<>(headers))
          .body(body)
          .path(path)
          .params(new HashMap<>())
          .build();
      VerificationResult result = verifier.verify(request);
      assertEquals(JUNK.length, body.readerIndex(), "Verification must not consume the body.");
      assertEquals(content.length, body.readableBytes());
      return result;
    } finally {
      body.release();
    }
  }

  private static ByteBuf compositeBody(byte[] content, int... cuts) {
    CompositeByteBuf body = Unpooled.compositeBuffer(Integer.MAX_VALUE);
    body.addComponent(true, Unpooled.wrappedBuffer(JUNK));
    int from = 0;
    for (int cut : cuts) {
      body.addComponent(true, Unpooled.wrappedBuffer(content, from, cut - from));
      from = cut;
    }
    body.addComponent(true, Unpooled.wrappedBuffer(content, from, content.length - from));
    body.readerIndex(JUNK.length);
    return body;
  }

  /**
   * The signer that the tests below sign their requests with, checked against the documented signature first.
   */
  @Test
  void theReferenceSignerProducesTheDocumentedSignature() {
    assertEquals("98ad721746da40c64f1a55b78f14c238d841ea1380cd77a1b5971af0ece108bd",
        sign("PUT", PUT_OBJECT_PATH, putObjectHeaders(), PUT_OBJECT_SIGNED_HEADERS, AMZ_DATE,
            putObjectHeaders().get("x-amz-content-sha256")));
  }

  /**
   * A client that sends the standard {@code Date} header instead of {@code x-amz-date}, in the RFC 1123 format of HTTP
   * or in the basic ISO 8601 format, signs with the time of that header.
   */
  @Test
  void acceptsTheDateHeaderInsteadOfXAmzDate() {
    for (String date : new String[] {"Fri, 24 May 2013 00:00:00 GMT", AMZ_DATE}) {
      Map<String, String> headers = dateSignedHeaders(date);
      assertVerified(headers, PUT_OBJECT_PATH, HttpMethod.PUT, PUT_OBJECT_CONTENT, 7);
      assertEquals(S3ErrorCode.XAmzContentSHA256Mismatch, verify(headers, PUT_OBJECT_PATH, HttpMethod.PUT,
          "Welcome to Amazon S4.".getBytes(StandardCharsets.UTF_8)).errorCode());
    }
  }

  @Test
  void rejectsADateHeaderThatIsMissingUnsignedOrInvalid() {
    Map<String, String> unsigned = dateSignedHeaders("Fri, 24 May 2013 00:00:00 GMT");
    unsigned.put("authorization", authorization("host;x-amz-content-sha256;x-amz-storage-class", "0".repeat(64)));
    VerificationResult result = verifyHead(unsigned, PUT_OBJECT_PATH, HttpMethod.PUT);
    assertEquals(S3ErrorCode.AuthorizationHeaderMalformed, result.errorCode());
    assertEquals("The date header must be signed.", result.message());

    Map<String, String> missing = dateSignedHeaders("Fri, 24 May 2013 00:00:00 GMT");
    missing.remove("date");
    assertEquals("The x-amz-date or Date header is required.",
        verifyHead(missing, PUT_OBJECT_PATH, HttpMethod.PUT).message());

    Map<String, String> invalid = dateSignedHeaders("yesterday");
    assertEquals(S3ErrorCode.AuthorizationHeaderMalformed,
        verifyHead(invalid, PUT_OBJECT_PATH, HttpMethod.PUT).errorCode());

    Map<String, String> skewed = dateSignedHeaders("Fri, 24 May 2013 01:00:00 GMT");
    assertEquals(S3ErrorCode.RequestTimeTooSkewed, verifyHead(skewed, PUT_OBJECT_PATH, HttpMethod.PUT).errorCode());
  }

  /**
   * The message of {@code RequestTimeTooSkewed} names both times, and the allowed skew is configurable, or the check
   * turned off, e.g. for a VM whose clock drifted after the host slept.
   */
  @Test
  void theAllowedClockSkewIsConfigurable() {
    Clock clock = Clock.fixed(Instant.parse("2013-05-24T01:00:00Z"), ZoneOffset.UTC);
    Map<String, String> headers = putObjectHeaders();

    VerificationResult skewed = new AwsSignatureV4Verifier(ACCESS_KEY_ID, SECRET_ACCESS_KEY, clock)
        .verifyHeadForBody(request(headers, null)).result();
    assertEquals(S3ErrorCode.RequestTimeTooSkewed, skewed.errorCode());
    assertTrue(skewed.message().contains("RequestTime: 2013-05-24T00:00:00Z"), skewed.message());
    assertTrue(skewed.message().contains("ServerTime: 2013-05-24T01:00:00Z"), skewed.message());

    assertTrue(verifierWithSkew(clock, Duration.ofHours(2)).verifyHeadForBody(request(headers, null))
        .result().authenticated());
    assertEquals(S3ErrorCode.RequestTimeTooSkewed, verifierWithSkew(clock, Duration.ofMinutes(30))
        .verifyHeadForBody(request(headers, null)).result().errorCode());
    assertTrue(verifierWithSkew(Clock.fixed(Instant.parse("2020-01-01T00:00:00Z"), ZoneOffset.UTC), Duration.ZERO)
        .verifyHeadForBody(request(headers, null)).result().authenticated(), "Zero turns the time check off.");
  }

  private static AwsSignatureV4Verifier verifierWithSkew(Clock clock, Duration allowedClockSkew) {
    return new AwsSignatureV4Verifier(ACCESS_KEY_ID, SECRET_ACCESS_KEY,
        new SessionCredentialIssuer(SECRET_ACCESS_KEY, clock), clock, allowedClockSkew);
  }

  /**
   * Once the head is verified, only what depends on the body is: the head, e.g. its time or its signature, isn't
   * verified again. An upload that takes longer than the allowed clock skew is accepted, since the time of the request
   * was valid when the request started, like Amazon S3 does.
   */
  @Test
  void verifiesOnlyTheBodyOfARequestWhoseHeadIsVerified() {
    MutableClock clock = new MutableClock(Instant.parse("2013-05-24T00:00:00Z"));
    AwsSignatureV4Verifier verifier = new AwsSignatureV4Verifier(ACCESS_KEY_ID, SECRET_ACCESS_KEY, clock);
    Map<String, String> headers = putObjectHeaders();
    AwsSignatureV4Verifier.HeadVerification head = verifier.verifyHeadForBody(request(headers, null));
    assertTrue(head.result().authenticated());

    clock.instant = Instant.parse("2013-05-24T00:30:00Z");
    assertEquals(S3ErrorCode.RequestTimeTooSkewed,
        verifier.verify(request(headers, Unpooled.wrappedBuffer(PUT_OBJECT_CONTENT))).errorCode(),
        "Without the verified head, the whole request is verified again.");
    assertTrue(verifier.verifyBody(request(headers, Unpooled.wrappedBuffer(PUT_OBJECT_CONTENT)),
        head.verifiedHead()).authenticated());
    VerificationResult mismatch = verifier.verifyBody(
        request(headers, Unpooled.wrappedBuffer("Welcome to Amazon S4.".getBytes(StandardCharsets.UTF_8))),
        head.verifiedHead());
    assertEquals(S3ErrorCode.XAmzContentSHA256Mismatch, mismatch.errorCode());
    assertEquals(headers.get("x-amz-content-sha256"), mismatch.clientComputedContentSha256());
    // The SHA-256 of "Welcome to Amazon S4.", the body that was received.
    assertEquals("f5ecb1c521e9d365692b272b029cbad27ddc3107b35367da0595a5844165e48d", mismatch.s3ComputedContentSha256());
  }

  @Test
  void verifiesTheChunkSignaturesWithTheVerifiedHead() {
    Map<String, String> headers = chunkedHeaders();
    String path = "/examplebucket/chunkObject.txt";
    AwsSignatureV4Verifier.HeadVerification head = verifier.verifyHeadForBody(RouterHttpRequest.builder()
        .method(HttpMethod.PUT).uri(path).path(path).httpVersion(HttpVersion.HTTP_1_1)
        .headers(new HashMap<>(headers)).params(new HashMap<>()).build());
    assertTrue(head.result().authenticated());

    byte[] encoded = chunkedBody();
    assertTrue(verifier.verifyBody(chunkedRequest(headers, path, encoded), head.verifiedHead()).authenticated());
    byte[] tampered = encoded.clone();
    tampered[88 + 65_538 + 86 + 10] = 'b';
    assertEquals(S3ErrorCode.SignatureDoesNotMatch,
        verifier.verifyBody(chunkedRequest(headers, path, tampered), head.verifiedHead()).errorCode());
  }

  /**
   * The chunk signatures of the documented example, verified one chunk at a time while the body is received, each
   * chained to the one before it.
   */
  @Test
  void verifiesTheChunkSignaturesWhileTheBodyIsReceived() {
    Map<String, String> headers = chunkedHeaders();
    String path = "/examplebucket/chunkObject.txt";
    AwsSignatureV4Verifier.HeadVerification head = verifier.verifyHeadForBody(RouterHttpRequest.builder()
        .method(HttpMethod.PUT).uri(path).path(path).httpVersion(HttpVersion.HTTP_1_1)
        .headers(new HashMap<>(headers)).params(new HashMap<>()).build());
    assertTrue(head.result().authenticated());

    byte[] first = new byte[65_536];
    Arrays.fill(first, (byte) 'a');
    byte[] second = new byte[1_024];
    Arrays.fill(second, (byte) 'a');
    ChunkSignatures signatures = AwsSignatureV4Verifier.chunkSignatures(head.verifiedHead());
    assertTrue(signatures.verifies());
    assertTrue(signatures.verifyChunk("ad80c730a21e5b8d04586a2213dd63b9a0e99e0e2307b0ade35a65485a288648",
        sha256(first)));
    assertTrue(signatures.verifyChunk("0055627c9e194cb4542bae2aa5492e3c1575bbb81b612b7d234b86a503ef5497",
        sha256(second)));
    assertTrue(signatures.verifyChunk("b6c6ea8a5354eaf15b3cb7646744f4275b71ea724fed81ceb9323e279d449df9",
        sha256(new byte[0])));
    assertTrue(signatures.verifyTrailer(List.of()));
    assertFalse(signatures.verifyTrailer(List.of("x-amz-checksum-crc32:AAAAAA==")),
        "A body without a trailer has no trailing headers.");

    ChunkSignatures tampered = AwsSignatureV4Verifier.chunkSignatures(head.verifiedHead());
    assertTrue(tampered.verifyChunk("ad80c730a21e5b8d04586a2213dd63b9a0e99e0e2307b0ade35a65485a288648",
        sha256(first)));
    second[10] = 'b';
    assertFalse(tampered.verifyChunk("0055627c9e194cb4542bae2aa5492e3c1575bbb81b612b7d234b86a503ef5497",
        sha256(second)));
    assertFalse(AwsSignatureV4Verifier.chunkSignatures(head.verifiedHead()).verifyChunk(null, sha256(first)));
    // Out of order: the second signature is chained to the first one, not to the seed signature.
    assertFalse(AwsSignatureV4Verifier.chunkSignatures(head.verifiedHead())
        .verifyChunk("0055627c9e194cb4542bae2aa5492e3c1575bbb81b612b7d234b86a503ef5497", sha256(second)));
  }

  /**
   * A signed body with a trailer, e.g. of an AWS SDK that sends a checksum after the content, verified whole once it is
   * received, from the heap and from a file, and chunk by chunk while it is received: the same decoder reads it either
   * way, so both accept the same bodies and reject the same ones.
   */
  @Test
  void verifiesTheSignedTrailerOfABodyWhileItIsReceivedAndOnceItIs(@TempDir Path directory) throws IOException {
    String path = "/examplebucket/trailer.txt";
    String payload = "STREAMING-AWS4-HMAC-SHA256-PAYLOAD-TRAILER";
    Map<String, String> headers = new HashMap<>();
    headers.put("content-encoding", "aws-chunked");
    headers.put("host", "s3.amazonaws.com");
    headers.put("x-amz-content-sha256", payload);
    headers.put("x-amz-date", AMZ_DATE);
    headers.put("x-amz-trailer", "x-amz-checksum-crc32");
    String signedHeaders = "content-encoding;host;x-amz-content-sha256;x-amz-date;x-amz-trailer";
    String seedSignature = sign("PUT", path, headers, signedHeaders, AMZ_DATE, payload);
    headers.put("authorization", authorization(signedHeaders, seedSignature));
    AwsSignatureV4Verifier.HeadVerification head = verifier.verifyHeadForBody(RouterHttpRequest.builder()
        .method(HttpMethod.PUT).uri(path).path(path).httpVersion(HttpVersion.HTTP_1_1)
        .headers(new HashMap<>(headers)).params(new HashMap<>()).build());
    assertTrue(head.result().authenticated(), head.result().message());

    byte[] content = "Hello, trailer!".getBytes(StandardCharsets.UTF_8);
    String trailer = "x-amz-checksum-crc32:AAAAAA==";
    byte[] encoded = signedTrailerBody(seedSignature, content, trailer, trailer);
    assertTrailerVerified(directory, headers, path, head, encoded, true);

    // The trailer that x-amz-trailer-signature signs isn't the one sent.
    assertTrailerVerified(directory, headers, path, head,
        signedTrailerBody(seedSignature, content, trailer, "x-amz-checksum-crc32:BBBBBB=="), false);
    // The trailer misses the header that x-amz-trailer names.
    assertTrailerVerified(directory, headers, path, head,
        signedTrailerBody(seedSignature, content, trailer, "x-amz-checksum-sha1:AAAAAA=="), false);
    // Nothing but line breaks may follow the trailer.
    byte[] withJunk = Arrays.copyOf(encoded, encoded.length + 1);
    withJunk[encoded.length] = 'x';
    assertTrailerVerified(directory, headers, path, head, withJunk, false);
  }

  private void assertTrailerVerified(Path directory, Map<String, String> headers, String path,
                                     AwsSignatureV4Verifier.HeadVerification head, byte[] encoded, boolean expected)
      throws IOException {
    VerificationResult whole = verify(headers, path, HttpMethod.PUT, encoded, 7, encoded.length - 20);
    assertEquals(expected, whole.authenticated(), "Verified whole from the heap: " + whole.message());
    VerificationResult file = verifyFileBody(directory, headers, path, encoded);
    assertEquals(expected, file.authenticated(), "Verified whole from a file: " + file.message());
    boolean chunked = ChunkSignatures.verifyBody(AwsSignatureV4Verifier.chunkSignatures(head.verifiedHead()),
        consumer -> {
          for (int from = 0; from < encoded.length; from += 5) {
            consumer.accept(Unpooled.wrappedBuffer(encoded, from, Math.min(5, encoded.length - from)));
          }
        });
    assertEquals(expected, chunked, "Verified chunk by chunk.");
  }

  /**
   * An aws-chunked body of one chunk of data, signed from the seed signature, followed by a trailer that is signed as
   * {@code signedTrailer} but sent as {@code sentTrailer}.
   */
  private static byte[] signedTrailerBody(String seedSignature, byte[] content, String signedTrailer,
                                          String sentTrailer) {
    byte[] signingKey = AwsSignatureV4Verifier.signingKey(SECRET_ACCESS_KEY, "20130524", "us-east-1", "s3");
    String scope = "20130524/us-east-1/s3/aws4_request";
    String emptySha256 = HexFormat.of().formatHex(sha256(new byte[0]));
    String dataSignature = AwsSignatureV4Verifier.signature(signingKey, "AWS4-HMAC-SHA256-PAYLOAD\n" + AMZ_DATE + "\n"
        + scope + "\n" + seedSignature + "\n" + emptySha256 + "\n" + HexFormat.of().formatHex(sha256(content)));
    String finalSignature = AwsSignatureV4Verifier.signature(signingKey, "AWS4-HMAC-SHA256-PAYLOAD\n" + AMZ_DATE
        + "\n" + scope + "\n" + dataSignature + "\n" + emptySha256 + "\n" + emptySha256);
    String trailerSignature = AwsSignatureV4Verifier.signature(signingKey, "AWS4-HMAC-SHA256-TRAILER\n" + AMZ_DATE
        + "\n" + scope + "\n" + finalSignature + "\n"
        + HexFormat.of().formatHex(sha256(signedTrailer + "\n")));
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.writeBytes((Integer.toHexString(content.length) + ";chunk-signature=" + dataSignature + "\r\n")
        .getBytes(StandardCharsets.US_ASCII));
    out.writeBytes(content);
    out.writeBytes(("\r\n0;chunk-signature=" + finalSignature + "\r\n" + sentTrailer + "\r\n"
        + "x-amz-trailer-signature:" + trailerSignature + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
    return out.toByteArray();
  }

  private static byte[] sha256(byte[] value) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(value);
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * Without {@code x-amz-content-sha256}, the signature of the head covers the hash of the body, so the body phase
   * verifies the whole request.
   */
  @Test
  void verifiesTheWholeRequestWhenTheHeadSignatureDependsOnTheBody() {
    Map<String, String> headers = putObjectHeaders();
    headers.remove("x-amz-content-sha256");
    headers.put("authorization", authorization("date;host;x-amz-date;x-amz-storage-class", "0".repeat(64)));
    AwsSignatureV4Verifier.HeadVerification head = verifier.verifyHeadForBody(request(headers, null));
    assertTrue(head.result().authenticated());
    assertEquals(S3ErrorCode.SignatureDoesNotMatch, verifier.verifyBody(
        request(headers, Unpooled.wrappedBuffer(PUT_OBJECT_CONTENT)), head.verifiedHead()).errorCode());
  }

  /**
   * A request signed with temporary credentials of the STS endpoint carries their session token, and is signed with
   * their secret access key, which is derived from the token again rather than stored. The token is checked before the
   * signature: a request without it is one of an unknown access key, and one with a token of other credentials, a
   * forged token or an expired one is rejected with the error of the token.
   */
  @Test
  void verifiesARequestSignedWithTemporaryCredentials() {
    MutableClock clock = new MutableClock(Instant.parse("2013-05-24T00:00:00Z"));
    SessionCredentialIssuer issuer = new SessionCredentialIssuer(SECRET_ACCESS_KEY, clock);
    AwsSignatureV4Verifier verifier = new AwsSignatureV4Verifier(ACCESS_KEY_ID, SECRET_ACCESS_KEY, issuer, clock);
    SessionCredentialIssuer.SessionCredentials credentials = issuer.issue(java.time.Duration.ofHours(1),
        "arn:aws:sts::000000000000:assumed-role/role/session", "AROAEXAMPLE:session");
    String signedHeaders = "host;x-amz-content-sha256;x-amz-date;x-amz-security-token;x-amz-storage-class";

    Map<String, String> headers = putObjectHeaders();
    headers.put("x-amz-security-token", credentials.sessionToken());
    headers.put("authorization", authorization(credentials.accessKeyId(), signedHeaders,
        sign(credentials.secretAccessKey(), "PUT", PUT_OBJECT_PATH, headers, signedHeaders, AMZ_DATE,
            headers.get("x-amz-content-sha256"))));
    assertTrue(verifier.verify(request(headers, Unpooled.wrappedBuffer(PUT_OBJECT_CONTENT))).authenticated());

    Map<String, String> withoutToken = new HashMap<>(headers);
    withoutToken.remove("x-amz-security-token");
    assertEquals(S3ErrorCode.InvalidAccessKeyId, verifyHead(withoutToken, PUT_OBJECT_PATH, HttpMethod.PUT, verifier)
        .errorCode());

    Map<String, String> otherToken = new HashMap<>(headers);
    otherToken.put("x-amz-security-token", issuer.issue(java.time.Duration.ofHours(1),
        "arn:aws:sts::000000000000:assumed-role/role/other", "AROAEXAMPLE:other").sessionToken());
    assertEquals(S3ErrorCode.InvalidToken, verifyHead(otherToken, PUT_OBJECT_PATH, HttpMethod.PUT, verifier)
        .errorCode());

    Map<String, String> forgedToken = new HashMap<>(headers);
    forgedToken.put("x-amz-security-token", credentials.sessionToken().substring(1));
    assertEquals(S3ErrorCode.InvalidToken, verifyHead(forgedToken, PUT_OBJECT_PATH, HttpMethod.PUT, verifier)
        .errorCode());

    // The static access key has no session token.
    Map<String, String> staticKeyWithToken = putObjectHeaders();
    staticKeyWithToken.put("x-amz-security-token", credentials.sessionToken());
    assertEquals(S3ErrorCode.InvalidToken, verifyHead(staticKeyWithToken, PUT_OBJECT_PATH, HttpMethod.PUT, verifier)
        .errorCode());

    clock.instant = Instant.parse("2013-05-24T01:00:00Z");
    assertEquals(S3ErrorCode.ExpiredToken, verifyHead(headers, PUT_OBJECT_PATH, HttpMethod.PUT, verifier)
        .errorCode());
  }

  /**
   * SigV4a and Signature Version 2 only have their access key checked, not their signature.
   */
  @Test
  void checksOnlyTheAccessKeyOfSigV4aAndSignatureVersion2() {
    Map<String, String> headers = new HashMap<>();
    headers.put("host", "examplebucket.s3.amazonaws.com");
    headers.put("x-amz-date", AMZ_DATE);
    headers.put("x-amz-region-set", "*");
    headers.put("x-amz-content-sha256", "STREAMING-AWS4-ECDSA-P256-SHA256-PAYLOAD");
    headers.put("authorization", "AWS4-ECDSA-P256-SHA256 Credential=" + ACCESS_KEY_ID
        + "/20130524/s3/aws4_request, SignedHeaders=host;x-amz-date;x-amz-region-set, Signature=3045022100abcd");
    RouterHttpRequest sigV4a = request(headers, Unpooled.wrappedBuffer(PUT_OBJECT_CONTENT));
    assertTrue(verifier.verify(sigV4a).authenticated());
    AwsSignatureV4Verifier.HeadVerification head = verifier.verifyHeadForBody(sigV4a);
    assertTrue(head.result().authenticated());
    assertEquals(ChunkSignatures.UNVERIFIED, AwsSignatureV4Verifier.chunkSignatures(head.verifiedHead()));

    headers.put("authorization", headers.get("authorization").replace(ACCESS_KEY_ID, "UNKNOWNKEY"));
    assertEquals(S3ErrorCode.InvalidAccessKeyId, verifyHead(headers, PUT_OBJECT_PATH, HttpMethod.PUT).errorCode());

    headers.put("authorization", "AWS " + ACCESS_KEY_ID + ":frJIUN8DYpKDtOLCwo//yllqDzg=");
    assertTrue(verifyHead(headers, PUT_OBJECT_PATH, HttpMethod.PUT).authenticated());
    headers.put("authorization", "AWS UNKNOWNKEY:frJIUN8DYpKDtOLCwo//yllqDzg=");
    assertEquals(S3ErrorCode.InvalidAccessKeyId, verifyHead(headers, PUT_OBJECT_PATH, HttpMethod.PUT).errorCode());

    Map<String, String> host = Map.of("host", "examplebucket.s3.amazonaws.com");
    assertTrue(verifyHead(host, PUT_OBJECT_PATH + "?X-Amz-Algorithm=AWS4-ECDSA-P256-SHA256&X-Amz-Credential="
        + ACCESS_KEY_ID + "%2F20130524%2Fs3%2Faws4_request&X-Amz-Signature=3045", HttpMethod.GET).authenticated());
    assertTrue(verifyHead(host, PUT_OBJECT_PATH + "?AWSAccessKeyId=" + ACCESS_KEY_ID
        + "&Expires=1369353600&Signature=abc%3D", HttpMethod.GET).authenticated());
    assertEquals(S3ErrorCode.InvalidAccessKeyId, verifyHead(host, PUT_OBJECT_PATH
        + "?AWSAccessKeyId=UNKNOWNKEY&Expires=1369353600&Signature=abc%3D", HttpMethod.GET).errorCode());
  }

  /**
   * A repeated header is signed with its values joined by commas, which is how the request carries it; an
   * unnecessarily encoded unreserved character of the path is signed decoded.
   */
  @Test
  void verifiesRepeatedHeadersAndUnnecessarilyEncodedCharacters() {
    String signedHeaders = "host;x-amz-content-sha256;x-amz-date;x-amz-meta-tag";
    Map<String, String> signed = new HashMap<>();
    signed.put("host", "examplebucket.s3.amazonaws.com");
    signed.put("x-amz-content-sha256", "UNSIGNED-PAYLOAD");
    signed.put("x-amz-date", AMZ_DATE);
    signed.put("x-amz-meta-tag", "first,second");
    String signature = sign("GET", "/a~b%2Fc", signed, signedHeaders, AMZ_DATE, "UNSIGNED-PAYLOAD");

    Map<String, String> headers = new LinkedHashMap<>(signed);
    headers.remove("x-amz-meta-tag");
    headers.put("x-amz-meta-tag", "first");
    headers.put("X-Amz-Meta-Tag", "second");
    headers.put("authorization", authorization(signedHeaders, signature));
    String path = "/a%7eb%2fc";
    VerificationResult result = verifier.verifyHead(RouterHttpRequest.builder().method(HttpMethod.GET).uri(path)
        .path(path).httpVersion(HttpVersion.HTTP_1_1).headers(headers).params(new HashMap<>()).build());
    assertTrue(result.authenticated(), () -> result.errorCode() + ": " + result.message());

    assertEquals("/a~b%2Fc~%20", AwsSignatureV4Verifier.canonicalizeRaw("/a%7Eb%2fc%7e%20", true));
    assertEquals("a~b%2Fc", AwsSignatureV4Verifier.canonicalizeRaw("a%7Eb%2fc", false));
  }

  private static Map<String, String> dateSignedHeaders(String date) {
    Map<String, String> headers = putObjectHeaders();
    headers.remove("x-amz-date");
    headers.put("date", date);
    String signedHeaders = "date;host;x-amz-content-sha256;x-amz-storage-class";
    headers.put("authorization", authorization(signedHeaders, sign("PUT", PUT_OBJECT_PATH, headers, signedHeaders,
        AMZ_DATE, headers.get("x-amz-content-sha256"))));
    return headers;
  }

  private static Map<String, String> chunkedHeaders() {
    Map<String, String> headers = new HashMap<>();
    headers.put("content-encoding", "aws-chunked");
    headers.put("content-length", "66824");
    headers.put("host", "s3.amazonaws.com");
    headers.put("x-amz-content-sha256", "STREAMING-AWS4-HMAC-SHA256-PAYLOAD");
    headers.put("x-amz-date", AMZ_DATE);
    headers.put("x-amz-decoded-content-length", "66560");
    headers.put("x-amz-storage-class", "REDUCED_REDUNDANCY");
    headers.put("authorization", authorization(
        "content-encoding;content-length;host;x-amz-content-sha256;x-amz-date;x-amz-decoded-content-length;x-amz-storage-class",
        "4f232c4386841ef735655705268965c44a0e4690baa4adea153f7db9fa80a0a9"));
    return headers;
  }

  private static RouterHttpRequest chunkedRequest(Map<String, String> headers, String path, byte[] body) {
    return RouterHttpRequest.builder().method(HttpMethod.PUT).uri(path).path(path).httpVersion(HttpVersion.HTTP_1_1)
        .headers(new HashMap<>(headers)).params(new HashMap<>()).body(Unpooled.wrappedBuffer(body)).build();
  }

  private static RouterHttpRequest request(Map<String, String> headers, ByteBuf body) {
    return RouterHttpRequest.builder().method(HttpMethod.PUT).uri(PUT_OBJECT_PATH).path(PUT_OBJECT_PATH)
        .httpVersion(HttpVersion.HTTP_1_1).headers(new HashMap<>(headers)).params(new HashMap<>()).body(body).build();
  }

  /**
   * Sign a request without a query, following the steps of the AWS Signature Version 4 documentation.
   */
  private static String sign(String method, String path, Map<String, String> headers, String signedHeaders,
                             String amzDate, String payloadHash) {
    return sign(SECRET_ACCESS_KEY, method, path, headers, signedHeaders, amzDate, payloadHash);
  }

  private static String sign(String secretAccessKey, String method, String path, Map<String, String> headers,
                             String signedHeaders, String amzDate, String payloadHash) {
    StringBuilder canonicalHeaders = new StringBuilder();
    for (String name : signedHeaders.split(";")) {
      canonicalHeaders.append(name).append(':').append(headers.get(name).trim()).append('\n');
    }
    String canonicalRequest = method + "\n" + path + "\n\n" + canonicalHeaders + "\n" + signedHeaders + "\n"
        + payloadHash;
    String scope = amzDate.substring(0, 8) + "/us-east-1/s3/aws4_request";
    String stringToSign = "AWS4-HMAC-SHA256\n" + amzDate + "\n" + scope + "\n"
        + HexFormat.of().formatHex(sha256(canonicalRequest));
    byte[] key = hmac(("AWS4" + secretAccessKey).getBytes(StandardCharsets.UTF_8), amzDate.substring(0, 8));
    key = hmac(key, "us-east-1");
    key = hmac(key, "s3");
    key = hmac(key, "aws4_request");
    return HexFormat.of().formatHex(hmac(key, stringToSign));
  }

  private static byte[] sha256(String value) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private static byte[] hmac(byte[] key, String value) {
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(key, "HmacSHA256"));
      return mac.doFinal(value.getBytes(StandardCharsets.UTF_8));
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private static final class MutableClock extends Clock {

    private Instant instant;

    MutableClock(Instant instant) {
      this.instant = instant;
    }

    @Override
    public ZoneOffset getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(java.time.ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return instant;
    }
  }

  private static String authorization(String signedHeaders, String signature) {
    return authorization(ACCESS_KEY_ID, signedHeaders, signature);
  }

  private static String authorization(String accessKeyId, String signedHeaders, String signature) {
    return "AWS4-HMAC-SHA256 Credential=" + accessKeyId + "/20130524/us-east-1/s3/aws4_request,"
        + "SignedHeaders=" + signedHeaders + ",Signature=" + signature;
  }

}
