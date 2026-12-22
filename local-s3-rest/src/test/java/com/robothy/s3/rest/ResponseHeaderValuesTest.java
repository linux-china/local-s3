package com.robothy.s3.rest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.robothy.s3.rest.bootstrap.LocalS3Mode;
import com.sun.management.UnixOperatingSystemMXBean;
import java.io.ByteArrayInputStream;
import java.lang.management.ManagementFactory;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Values with a line break, which no header can carry, never make an object unreadable: see
 * {@code docs/semantics.md#request-validation}. The service keeps its objects in files, which a response that isn't sent
 * must close.
 */
class ResponseHeaderValuesTest {

  private static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

  @TempDir
  private static Path data;

  private static LocalS3 localS3;

  @BeforeAll
  static void start() {
    byte[] content = "Hello".getBytes(StandardCharsets.UTF_8);
    localS3 = LocalS3.builder().port(-1).mode(LocalS3Mode.PERSISTENCE).dataPath(data.toString())
        .features(features -> features.mcp(true)).buckets("headers")
        // Stands in for an object that an embedding application or an earlier version stored.
        .seeder(fixtures -> fixtures.object("headers", "stored", new ByteArrayInputStream(content), content.length,
            "text/plain;\ncharset=utf-8\n"))
        .build();
    localS3.start();
  }

  @AfterAll
  static void stop() {
    localS3.shutdown();
  }

  @ParameterizedTest
  @ValueSource(strings = {"GET", "HEAD"})
  void anObjectStoredWithALineBreakInItsContentTypeIsReadable(String method) throws Exception {
    HttpResponse<String> object = send(method, "/headers/stored", Map.of(), "");

    assertEquals(200, object.statusCode());
    assertEquals("text/plain; charset=utf-8", object.headers().firstValue("content-type").orElse(null));
    assertEquals("GET".equals(method) ? "Hello" : "", object.body());
  }

  @ParameterizedTest
  @CsvSource({"response-content-type, a%0D%0AX-Evil:1", "response-content-disposition, %00",
      "response-cache-control, %0A", "response-expires, a%7F"})
  void aResponseParameterWithAControlCharacterIsRejected(String parameter, String value) throws Exception {
    for (String method : List.of("GET", "HEAD")) {
      HttpResponse<String> rejected = send(method, "/headers/stored?" + parameter + "=" + value, Map.of(), "");
      assertEquals(400, rejected.statusCode());
      assertTrue(rejected.headers().firstValue("x-evil").isEmpty());
      if ("GET".equals(method)) {
        assertTrue(rejected.body().contains("<Code>InvalidArgument</Code>"), rejected.body());
        assertTrue(rejected.body().contains("<ArgumentName>" + parameter + "</ArgumentName>"), rejected.body());
      }
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"GET", "HEAD"})
  void aResponseParameterTakesOnlyTheCharactersOfAHeader(String method) throws Exception {
    String path = "/headers/stored?response-content-disposition=";

    HttpResponse<String> rejected = send(method, path + encode("attachment; filename=\"\u62a5\u544a.pdf\""), Map.of(), "");
    assertEquals(400, rejected.statusCode());
    if ("GET".equals(method)) {
      assertTrue(rejected.body().contains("<Code>InvalidArgument</Code>"), rejected.body());
      assertTrue(rejected.body().contains("filename*=UTF-8''"), rejected.body());
    }

    for (String value : List.of("attachment; filename*=UTF-8''%E6%8A%A5%E5%91%8A.pdf", "attachment; filename=\"\u00fcber\"")) {
      HttpResponse<String> answered = send(method, path + encode(value), Map.of(), "");
      assertEquals(200, answered.statusCode());
      assertEquals(value, answered.headers().firstValue("content-disposition").orElse(null));
    }
  }

  private static String encode(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8);
  }

  @Test
  void aRejectedReadClosesTheFileOfTheObject() throws Exception {
    if (!(ManagementFactory.getOperatingSystemMXBean() instanceof UnixOperatingSystemMXBean system)) {
      return;
    }
    send("GET", "/headers/stored?response-expires=%0A", Map.of(), "");
    long before = system.getOpenFileDescriptorCount();
    for (int i = 0; i < 100; i++) {
      assertEquals(400, send("GET", "/headers/stored?response-expires=%0A", Map.of(), "").statusCode());
    }
    long opened = system.getOpenFileDescriptorCount() - before;
    assertTrue(opened < 50, opened + " files are left open by 100 requests.");
  }

  @ParameterizedTest
  @CsvSource({"Content-Type, 'text/plain\n'", "Cache-Control, 'a\nb'", "x-amz-meta-note, 'first\r\nsecond'",
      "x-amz-website-redirect-location, '/a\nb'", "x-amz-meta-a b, c", "x-amz-meta-\u4e2d, c"})
  void aFormUploadWithAValueThatNoHeaderCanCarryStoresNothing(String field, String value) throws Exception {
    String key = "form-" + Math.abs(field.hashCode());
    HttpResponse<String> rejected = upload(key, field, value);

    assertEquals(400, rejected.statusCode(), rejected.body());
    assertTrue(rejected.body().contains("<Code>InvalidArgument</Code>"), rejected.body());
    assertEquals(404, send("GET", "/headers/" + key, Map.of(), "").statusCode());

    assertEquals(204, upload(key, "x-amz-meta-note", "first second").statusCode());
    assertEquals("first second",
        send("GET", "/headers/" + key, Map.of(), "").headers().firstValue("x-amz-meta-note").orElse(null));
  }

  @Test
  void theMcpServerRejectsAContentTypeWithALineBreak() throws Exception {
    HttpResponse<String> answer = send("POST", "/_mcp", Map.of("Content-Type", "application/json"), """
        {"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"put_object","arguments":
        {"bucket":"headers","key":"mcp","content":"x","content_type":"text/plain\\ncharset=utf-8"}}}""");

    assertEquals(200, answer.statusCode());
    assertTrue(answer.body().contains("\"isError\":true"), answer.body());
    assertTrue(answer.body().contains("content_type"), answer.body());
    assertEquals(404, send("GET", "/headers/mcp", Map.of(), "").statusCode());
  }

  private static HttpResponse<String> upload(String key, String field, String value) throws Exception {
    String form = part("key", key) + part(field, value)
        + "--b\r\nContent-Disposition: form-data; name=\"file\"; filename=\"a.txt\"\r\n\r\nHello\r\n--b--\r\n";
    return send("POST", "/headers", Map.of("Content-Type", "multipart/form-data; boundary=b"), form);
  }

  private static String part(String name, String value) {
    return "--b\r\nContent-Disposition: form-data; name=\"" + name + "\"\r\n\r\n" + value + "\r\n";
  }

  private static HttpResponse<String> send(String method, String path, Map<String, String> headers, String body)
      throws Exception {
    HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + localS3.getPort() + path))
        .timeout(Duration.ofSeconds(30))
        .method(method, HttpRequest.BodyPublishers.ofString(body));
    headers.forEach(request::header);
    return CLIENT.send(request.build(), HttpResponse.BodyHandlers.ofString());
  }

}
