package com.robothy.s3.rest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * A key that is, or starts with, a {@code /} is stored as the request names it, whichever style addresses the bucket:
 * see {@code docs/semantics.md#request-validation}. Every request is sent path-style and virtual-hosted, and both have
 * to be answered alike.
 */
class KeysOfSlashesTest {

  private static final String BUCKET = "bkt";

  private static final Pattern KEY = Pattern.compile("<Key>(.*?)</Key>");

  private LocalS3 localS3;

  @AfterEach
  void stop() {
    if (localS3 != null) {
      localS3.shutdown();
    }
  }

  /** The key as the path names it, and as a listing answers it. */
  @ParameterizedTest
  @CsvSource(ignoreLeadingAndTrailingWhitespace = false, value = {
      "/,/", "%2F,/", "/%20,'/ '", "//,//", "/a,/a", "a/,a/", "%20,' '"})
  void bothStylesAddressTheObject(String path, String key) throws Exception {
    start(LocalS3.builder());
    for (Style writer : Style.values()) {
      for (Style reader : Style.values()) {
        String styles = writer + ", then " + reader;
        assertEquals(200, send(writer, "PUT", path, "Hello").status(), styles);
        assertEquals(List.of(key), keys(reader), styles);

        Response read = send(reader, "GET", path, "");
        assertEquals(200, read.status(), styles);
        assertEquals("Hello", read.body(), styles);
        assertEquals(200, send(reader, "HEAD", path, "").status(), styles);

        // The bucket is left empty, and deleting the key once more must not take the request for a DeleteBucket.
        assertEquals(204, send(writer, "DELETE", path, "").status(), styles);
        assertEquals(204, send(reader, "DELETE", path, "").status(), styles);
        assertEquals(List.of(), keys(reader), styles);

        Response missing = send(reader, "GET", path, "");
        assertEquals(404, missing.status(), styles);
        assertTrue(missing.body().contains("<Code>NoSuchKey</Code>"), missing.body());
      }
    }
  }

  @ParameterizedTest
  @CsvSource({"PATH", "VIRTUAL_HOSTED"})
  void aSingleSlashIsStillTheBucket(Style style) throws Exception {
    start(LocalS3.builder());
    assertTrue(send(style, "GET", "", "").body().contains("<ListBucketResult"));
    assertEquals(200, send(style, "HEAD", "", "").status());
    assertEquals(204, send(style, "DELETE", "", "").status());
    assertEquals(404, send(style, "HEAD", "", "").status());
  }

  /** The website resolves the key on its own, before the S3 routes are matched. */
  @ParameterizedTest
  @CsvSource({"PATH", "VIRTUAL_HOSTED"})
  void theWebsiteReadsTheIndexDocumentOfTheKey(Style style) throws Exception {
    start(LocalS3.builder().website(website -> website.allBuckets(true)));
    send(style, "PUT", "index.html", "root");
    send(style, "PUT", "/index.html", "slash");

    assertEquals("root", browse(style, "").body());
    assertEquals("slash", browse(style, "/").body());
  }

  private void start(LocalS3Builder builder) {
    localS3 = builder.port(-1).buckets(BUCKET).build();
    localS3.start();
  }

  private List<String> keys(Style style) throws Exception {
    Response listing = send(style, "GET", "", "");
    assertEquals(200, listing.status(), listing.body());
    List<String> keys = new ArrayList<>();
    Matcher matcher = KEY.matcher(listing.body());
    while (matcher.find()) {
      keys.add(matcher.group(1));
    }
    return keys;
  }

  private Response send(Style style, String method, String path, String body) throws Exception {
    return send(style, method, path, "", body);
  }

  private Response browse(Style style, String path) throws Exception {
    return send(style, "GET", path, "Accept: text/html\r\n", "");
  }

  /** Over a socket, since the HTTP client of the JDK refuses to set the {@code Host}. */
  private Response send(Style style, String method, String path, String headers, String body) throws Exception {
    boolean virtualHosted = style == Style.VIRTUAL_HOSTED;
    String request = method + " " + (virtualHosted ? "/" : "/" + BUCKET + "/") + path + " HTTP/1.1\r\n"
        + "Host: " + (virtualHosted ? BUCKET + "." : "") + "localhost:" + localS3.getPort() + "\r\n" + headers
        + "Content-Length: " + body.length() + "\r\nConnection: close\r\n\r\n" + body;
    try (Socket socket = new Socket("127.0.0.1", localS3.getPort())) {
      socket.setSoTimeout(30_000);
      socket.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8));
      socket.getOutputStream().flush();
      String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      return new Response(Integer.parseInt(response.split(" ", 3)[1]),
          response.substring(response.indexOf("\r\n\r\n") + 4));
    }
  }

  private enum Style {
    PATH, VIRTUAL_HOSTED
  }

  private record Response(int status, String body) {
  }

}
