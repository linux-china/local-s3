package com.robothy.s3.rest;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import com.robothy.s3.core.service.manager.LocalS3Manager;
import com.robothy.s3.rest.bootstrap.LocalS3Mode;
import java.io.IOException;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Uploads whose bodies are buffered in files, and objects completed from multipart uploads, served over HTTP.
 */
class LargeUploadTest {

  private static final int FILE_THRESHOLD = 1024;

  private final HttpClient client = HttpClient.newHttpClient();

  /**
   * In {@code PERSISTENCE} mode the body file of an upload is created in the storage directory and renamed into
   * place: no copy of the body is left behind, and no body file either.
   */
  @Test
  void storesTheBodyFileOfAnUploadWithoutCopyingIt(@TempDir Path dataPath) throws Exception {
    LocalS3 localS3 = start(LocalS3Mode.PERSISTENCE, dataPath);
    try {
      byte[] content = randomBytes(64 * 1024);
      HttpResponse<String> put = send(localS3, "PUT", "/bucket/large", content);
      assertEquals(200, put.statusCode(), put.body());

      assertArrayEquals(content, get(localS3, "/bucket/large", null).body());
      Path storageDirectory = dataPath.resolve(LocalS3Manager.STORAGE_DIRECTORY);
      assertEquals(1, countFiles(storageDirectory), "The object is stored once.");
      assertEquals(0, countFiles(storageDirectory.resolve(LocalS3.REQUEST_BODY_DIRECTORY)),
          "The body file was renamed into place.");
    } finally {
      localS3.shutdown();
    }
  }

  /**
   * An aws-chunked upload, which the AWS SDKs send by default over plain HTTP, is decoded while its body file is
   * written, so that the file is renamed into place like the one of any other upload, and its trailing checksum is
   * still verified.
   */
  @Test
  void storesTheDecodedBodyFileOfAnAwsChunkedUpload(@TempDir Path dataPath) throws Exception {
    LocalS3 localS3 = start(LocalS3Mode.PERSISTENCE, dataPath);
    try {
      byte[] content = randomBytes(200 * 1024);
      HttpResponse<String> put = sendAwsChunked(localS3, "/bucket/chunked", content, crc32(content), content.length);
      assertEquals(200, put.statusCode(), put.body());
      assertEquals(crc32(content), put.headers().firstValue("x-amz-checksum-crc32").orElse(null));

      assertArrayEquals(content, get(localS3, "/bucket/chunked", null).body());
      Path storageDirectory = dataPath.resolve(LocalS3Manager.STORAGE_DIRECTORY);
      assertEquals(1, countFiles(storageDirectory), "The object is stored once.");
      assertEquals(0, countFiles(storageDirectory.resolve(LocalS3.REQUEST_BODY_DIRECTORY)),
          "The body file was renamed into place.");

      HttpResponse<String> badDigest = sendAwsChunked(localS3, "/bucket/bad-digest", content, crc32(new byte[1]),
          content.length);
      assertEquals(400, badDigest.statusCode(), badDigest.body());
      HttpResponse<String> incomplete = sendAwsChunked(localS3, "/bucket/incomplete", content, crc32(content),
          content.length + 1);
      assertEquals(400, incomplete.statusCode(), incomplete.body());
      assertTrue(incomplete.body().contains("IncompleteBody"), incomplete.body());
      assertEquals(1, countFiles(storageDirectory), "Neither rejected upload leaves a file behind.");
    } finally {
      localS3.shutdown();
    }
  }

  /**
   * The body file of an upload is written off the event loop; a request pipelined after the upload on the same
   * connection is still answered after it, and sees the uploaded object.
   */
  @ParameterizedTest
  @EnumSource(LocalS3Mode.class)
  void answersARequestPipelinedAfterAnUploadInOrder(LocalS3Mode mode, @TempDir Path dataPath) throws Exception {
    LocalS3 localS3 = start(mode, dataPath);
    try {
      // Larger than the high water mark of a body file, so that reading is suspended while the file is written.
      byte[] content = randomBytes(6 * 1024 * 1024);
      byte[] head = ("PUT /bucket/pipelined HTTP/1.1\r\nHost: localhost\r\nContent-Length: " + content.length
          + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1);
      byte[] get = "GET /bucket/pipelined HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n"
          .getBytes(StandardCharsets.ISO_8859_1);
      try (Socket socket = new Socket("127.0.0.1", localS3.getPort())) {
        socket.setSoTimeout(30_000);
        socket.getOutputStream().write(concat(head, content, get));
        socket.getOutputStream().flush();
        byte[] responses = socket.getInputStream().readAllBytes();

        String text = new String(responses, StandardCharsets.ISO_8859_1);
        assertTrue(text.startsWith("HTTP/1.1 200 "), text.substring(0, Math.min(200, text.length())));
        int second = text.indexOf("HTTP/1.1 200 ", 1);
        assertTrue(second > 0, "The pipelined GET is answered after the PUT.");
        int bodyStart = text.indexOf("\r\n\r\n", second) + 4;
        assertArrayEquals(content, Arrays.copyOfRange(responses, bodyStart, responses.length));
      }
    } finally {
      localS3.shutdown();
    }
  }

  /**
   * A request that is rejected without being handled, e.g. for its malformed URL, is answered after the one it was
   * pipelined after, whose response is large enough to be written in many parts. One with a body is rejected before
   * that is received.
   */
  @ParameterizedTest
  @CsvSource({"PERSISTENCE, GET, ''", "PERSISTENCE, PUT, hello", "IN_MEMORY, GET, ''", "IN_MEMORY, PUT, hello"})
  void rejectsARequestPipelinedAfterADownloadInOrder(LocalS3Mode mode, String method, String body,
                                                     @TempDir Path dataPath) throws Exception {
    LocalS3 localS3 = start(mode, dataPath);
    try {
      byte[] content = randomBytes(8 * 1024 * 1024);
      assertEquals(200, send(localS3, "PUT", "/bucket/large", content).statusCode());
      try (Socket socket = new Socket("127.0.0.1", localS3.getPort())) {
        socket.setSoTimeout(30_000);
        socket.getOutputStream().write(("GET /bucket/large HTTP/1.1\r\nHost: localhost\r\n\r\n"
            + method + " /bucket/%zz HTTP/1.1\r\nHost: localhost\r\nContent-Length: " + body.length() + "\r\n\r\n"
            + body).getBytes(StandardCharsets.ISO_8859_1));
        socket.getOutputStream().flush();
        byte[] responses = socket.getInputStream().readAllBytes();

        String text = new String(responses, StandardCharsets.ISO_8859_1);
        assertTrue(text.startsWith("HTTP/1.1 200 "), text.substring(0, Math.min(200, text.length())));
        int bodyStart = text.indexOf("\r\n\r\n") + 4;
        assertArrayEquals(content, Arrays.copyOfRange(responses, bodyStart, bodyStart + content.length));
        String second = text.substring(bodyStart + content.length);
        assertTrue(second.startsWith("HTTP/1.1 400 "), second);
        assertTrue(second.contains("<Code>InvalidURI</Code>"), second);
      }
    } finally {
      localS3.shutdown();
    }
  }

  @ParameterizedTest
  @EnumSource(LocalS3Mode.class)
  void servesAnObjectCompletedFromParts(LocalS3Mode mode, @TempDir Path dataPath) throws Exception {
    LocalS3 localS3 = start(mode, dataPath);
    try {
      // Every part but the last one must be at least 5 MiB, like Amazon S3 requires.
      byte[] part1 = randomBytes(5 * 1024 * 1024 + 8 * 1024);
      byte[] part2 = randomBytes(5 * 1024 * 1024 + 300);
      byte[] part3 = randomBytes(5 * 1024);
      byte[] content = concat(part1, part2, part3);

      HttpResponse<String> completed = uploadParts(localS3, "/bucket/parts", List.of(part1, part2, part3));
      assertTrue(completed.body().contains("-3"), "The entity tag of an object uploaded in 3 parts.");

      HttpResponse<byte[]> whole = get(localS3, "/bucket/parts", null);
      assertEquals(200, whole.statusCode());
      assertEquals(String.valueOf(content.length), whole.headers().firstValue("Content-Length").orElseThrow());
      assertArrayEquals(content, whole.body());

      // A range across the three parts.
      int start = part1.length - 10;
      int end = part1.length + part2.length + 10;
      HttpResponse<byte[]> range = get(localS3, "/bucket/parts", "bytes=" + start + "-" + end);
      assertEquals(206, range.statusCode());
      assertArrayEquals(Arrays.copyOfRange(content, start, end + 1), range.body());

      // A range within a part.
      range = get(localS3, "/bucket/parts", "bytes=100-199");
      assertArrayEquals(Arrays.copyOfRange(content, 100, 200), range.body());
    } finally {
      localS3.shutdown();
    }
  }

  @ParameterizedTest
  @EnumSource(LocalS3Mode.class)
  void closesAnIdleConnectionThatReceivedAnObjectCompletedFromParts(LocalS3Mode mode, @TempDir Path dataPath)
      throws Exception {
    LocalS3 localS3 = start(mode, dataPath, 1);
    try {
      byte[] part1 = randomBytes(5 * 1024 * 1024);
      byte[] part2 = randomBytes(5 * 1024);
      uploadParts(localS3, "/bucket/parts", List.of(part1, part2));

      try (Socket socket = new Socket("127.0.0.1", localS3.getPort())) {
        // The connection is kept alive, so the stream only ends once the service closes the idle connection.
        socket.setSoTimeout(10_000);
        socket.getOutputStream().write("GET /bucket/parts HTTP/1.1\r\nHost: localhost\r\n\r\n"
            .getBytes(StandardCharsets.ISO_8859_1));
        socket.getOutputStream().flush();
        byte[] response = socket.getInputStream().readAllBytes();

        int bodyStart = new String(response, StandardCharsets.ISO_8859_1).indexOf("\r\n\r\n") + 4;
        assertArrayEquals(concat(part1, part2), Arrays.copyOfRange(response, bodyStart, response.length));
      }
    } finally {
      localS3.shutdown();
    }
  }

  /**
   * A client that vanishes in the middle of a body, without closing its connection, leaves neither the connection nor
   * the body behind.
   */
  @ParameterizedTest
  @EnumSource(LocalS3Mode.class)
  void closesAConnectionWhoseClientStoppedInTheMiddleOfABody(LocalS3Mode mode, @TempDir Path dataPath)
      throws Exception {
    LocalS3 localS3 = start(mode, dataPath, 1);
    try (Socket socket = new Socket("127.0.0.1", localS3.getPort())) {
      socket.setSoTimeout(10_000);
      socket.getOutputStream().write(concat(("PUT /bucket/half HTTP/1.1\r\nHost: localhost\r\nContent-Length: "
          + 8 * FILE_THRESHOLD + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1), randomBytes(2 * FILE_THRESHOLD)));
      socket.getOutputStream().flush();

      assertEquals(0, socket.getInputStream().readAllBytes().length, "Closed without an answer.");
      assertEquals(404, get(localS3, "/bucket/half", null).statusCode());
      if (mode == LocalS3Mode.PERSISTENCE) {
        Path bodyFiles = dataPath.resolve(LocalS3Manager.STORAGE_DIRECTORY).resolve(LocalS3.REQUEST_BODY_DIRECTORY);
        // Deleted off the event loop, once the connection is closed.
        for (int i = 0; i < 100 && countFiles(bodyFiles) > 0; i++) {
          Thread.sleep(50);
        }
        assertEquals(0, countFiles(bodyFiles), "The body file was deleted.");
      }
    } finally {
      localS3.shutdown();
    }
  }

  /**
   * Upload an object in parts.
   *
   * @return the response to the {@code CompleteMultipartUpload}.
   */
  private HttpResponse<String> uploadParts(LocalS3 localS3, String path, List<byte[]> parts) throws Exception {
    HttpResponse<String> created = send(localS3, "POST", path + "?uploads", new byte[0]);
    Matcher uploadId = Pattern.compile("<UploadId>([^<]+)</UploadId>").matcher(created.body());
    assertTrue(uploadId.find(), created.body());
    StringBuilder completion = new StringBuilder("<CompleteMultipartUpload>");
    for (int i = 0; i < parts.size(); i++) {
      HttpResponse<String> uploaded = send(localS3, "PUT",
          path + "?partNumber=" + (i + 1) + "&uploadId=" + uploadId.group(1), parts.get(i));
      assertEquals(200, uploaded.statusCode(), uploaded.body());
      completion.append("<Part><PartNumber>").append(i + 1).append("</PartNumber><ETag>")
          .append(uploaded.headers().firstValue("ETag").orElseThrow()).append("</ETag></Part>");
    }
    completion.append("</CompleteMultipartUpload>");
    HttpResponse<String> completed = send(localS3, "POST", path + "?uploadId=" + uploadId.group(1),
        completion.toString().getBytes());
    assertEquals(200, completed.statusCode(), completed.body());
    return completed;
  }

  private static LocalS3 start(LocalS3Mode mode, Path dataPath) {
    return start(mode, dataPath, LocalS3Config.DEFAULT_IDLE_CONNECTION_TIMEOUT_SECONDS);
  }

  private static LocalS3 start(LocalS3Mode mode, Path dataPath, long idleConnectionTimeoutSeconds) {
    LocalS3Builder builder = LocalS3.builder()
        .port(-1)
        .mode(mode)
        .buckets("bucket")
        .netty(netty -> netty.requestBodyFileThreshold(FILE_THRESHOLD)
            .idleConnectionTimeoutSeconds(idleConnectionTimeoutSeconds));
    if (mode == LocalS3Mode.PERSISTENCE) {
      builder.dataPath(dataPath.toString());
    }
    LocalS3 localS3 = builder.build();
    localS3.start();
    return localS3;
  }

  private HttpResponse<String> send(LocalS3 localS3, String method, String path, byte[] body) throws Exception {
    return client.send(HttpRequest.newBuilder(uri(localS3, path))
        .method(method, HttpRequest.BodyPublishers.ofByteArray(body))
        .build(), HttpResponse.BodyHandlers.ofString());
  }

  /**
   * Upload content as an unsigned aws-chunked body, in chunks of 64 KiB, with a CRC32 checksum in its trailer.
   */
  private HttpResponse<String> sendAwsChunked(LocalS3 localS3, String path, byte[] content, String crc32,
                                              long decodedLength) throws Exception {
    java.io.ByteArrayOutputStream encoded = new java.io.ByteArrayOutputStream();
    for (int from = 0; from < content.length; from += 64 * 1024) {
      int size = Math.min(64 * 1024, content.length - from);
      encoded.writeBytes((Integer.toHexString(size) + "\r\n").getBytes(StandardCharsets.US_ASCII));
      encoded.write(content, from, size);
      encoded.writeBytes("\r\n".getBytes(StandardCharsets.US_ASCII));
    }
    encoded.writeBytes(("0\r\nx-amz-checksum-crc32:" + crc32 + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
    return client.send(HttpRequest.newBuilder(uri(localS3, path))
        .PUT(HttpRequest.BodyPublishers.ofByteArray(encoded.toByteArray()))
        .header("Content-Encoding", "aws-chunked")
        .header("x-amz-content-sha256", "STREAMING-UNSIGNED-PAYLOAD-TRAILER")
        .header("x-amz-decoded-content-length", String.valueOf(decodedLength))
        .header("x-amz-trailer", "x-amz-checksum-crc32")
        .build(), HttpResponse.BodyHandlers.ofString());
  }

  private static String crc32(byte[] content) {
    java.util.zip.CRC32 crc = new java.util.zip.CRC32();
    crc.update(content);
    return java.util.Base64.getEncoder().encodeToString(
        java.nio.ByteBuffer.allocate(4).putInt((int) crc.getValue()).array());
  }

  private HttpResponse<byte[]> get(LocalS3 localS3, String path, String range) throws Exception {
    HttpRequest.Builder request = HttpRequest.newBuilder(uri(localS3, path)).GET();
    if (range != null) {
      request.header("Range", range);
    }
    return client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
  }

  private static URI uri(LocalS3 localS3, String path) {
    return URI.create("http://127.0.0.1:" + localS3.getPort() + path);
  }

  private static byte[] randomBytes(int size) {
    byte[] bytes = new byte[size];
    new Random(size).nextBytes(bytes);
    return bytes;
  }

  private static byte[] concat(byte[]... arrays) {
    byte[] result = new byte[Arrays.stream(arrays).mapToInt(array -> array.length).sum()];
    int offset = 0;
    for (byte[] array : arrays) {
      System.arraycopy(array, 0, result, offset, array.length);
      offset += array.length;
    }
    return result;
  }

  private static long countFiles(Path directory) throws IOException {
    // The object files are spread over subdirectories.
    try (Stream<Path> files = Files.walk(directory)) {
      return files.filter(Files::isRegularFile).count();
    }
  }

}
