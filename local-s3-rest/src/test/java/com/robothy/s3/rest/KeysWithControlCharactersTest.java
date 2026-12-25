package com.robothy.s3.rest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.w3c.dom.Document;
import org.w3c.dom.NodeList;

/**
 * A key with a character that XML can't carry leaves every response readable: see
 * {@code docs/semantics.md#keys-with-control-characters}. The documents are read with the parser of the JDK, so that
 * one that only the XML library of the service would accept fails here.
 */
class KeysWithControlCharactersTest {

  private static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

  private LocalS3 localS3;

  @BeforeEach
  void start() {
    localS3 = LocalS3.builder().port(-1).buckets("bkt").build();
    localS3.start();
  }

  @AfterEach
  void stop() {
    localS3.shutdown();
  }

  /** U+0000, U+0001, U+000B, U+001F, U+FFFE and U+FFFF. */
  @ParameterizedTest
  @ValueSource(strings = {"%00", "%01", "%0B", "%1F", "%EF%BF%BE", "%EF%BF%BF"})
  void everyResponseThatNamesTheKeyIsReadable(String character) throws Exception {
    String key = "/bkt/a" + character + "b";
    assertEquals(200, send("PUT", key, "Hello").statusCode());
    assertEquals(200, send("PUT", "/bkt/other", "Hello").statusCode());

    for (String listing : List.of("/bkt", "/bkt?list-type=2", "/bkt?versions")) {
      assertEquals(List.of("a\uFFFDb", "other"), texts(xml(200, "GET", listing, ""), "Key"), listing);
      assertEquals(List.of("a" + character + "b", "other"),
          texts(xml(200, "GET", listing + (listing.contains("?") ? "&" : "?") + "encoding-type=url", ""), "Key"), listing);
    }
    // The request parameters that a listing echoes are held to the same rule.
    assertEquals(List.of("a\uFFFD"),
        texts(xml(200, "GET", "/bkt?list-type=2&prefix=a" + character, ""), "Prefix"));

    Document missing = xml(404, "GET", "/bkt/missing" + character, "");
    assertEquals(List.of("NoSuchKey"), texts(missing, "Code"));

    // No XML document can name the key, that of DeleteObjects included.
    String reference = character.length() == 3 ? "&#x" + character.substring(1) + ";"
        : "%EF%BF%BE".equals(character) ? "&#xFFFE;" : "&#xFFFF;";
    Document rejected = xml(400, "POST", "/bkt?delete",
        "<Delete><Object><Key>a" + reference + "b</Key></Object></Delete>");
    assertEquals(List.of("MalformedXML"), texts(rejected, "Code"));

    // The object itself is read and deleted by its exact key.
    assertEquals("Hello", send("GET", key, "").body());
    assertEquals(204, send("DELETE", key, "").statusCode());
    assertEquals(List.of("other"), texts(xml(200, "GET", "/bkt", ""), "Key"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"%00", "%01", "%EF%BF%BF"})
  void aMultipartUploadOfTheKeyCompletes(String character) throws Exception {
    String key = "/bkt/a" + character + "b";
    Document created = xml(200, "POST", key + "?uploads", "");
    assertEquals(List.of("a\uFFFDb"), texts(created, "Key"));
    String uploadId = texts(created, "UploadId").getFirst();

    assertEquals(List.of(uploadId), texts(xml(200, "GET", "/bkt?uploads", ""), "UploadId"));
    HttpResponse<String> part = send("PUT", key + "?partNumber=1&uploadId=" + uploadId, "Hello");
    assertEquals(200, part.statusCode(), part.body());
    assertEquals(List.of("1"), texts(xml(200, "GET", key + "?uploadId=" + uploadId, ""), "PartNumber"));

    xml(200, "POST", key + "?uploadId=" + uploadId, "<CompleteMultipartUpload><Part><PartNumber>1</PartNumber><ETag>"
        + part.headers().firstValue("etag").orElseThrow() + "</ETag></Part></CompleteMultipartUpload>");
    assertEquals("Hello", send("GET", key, "").body());
  }

  /** The continuation token carries the key itself, so a page that ends at such a key loses nothing after it. */
  @Test
  void listObjectsV2PagesPastTheKeys() throws Exception {
    List<String> keys = List.of("a%00", "a%01", "a%01b", "ab", "b%EF%BF%BE", "b%EF%BF%BF", "c");
    for (String key : keys) {
      assertEquals(200, send("PUT", "/bkt/" + key, "Hello").statusCode());
    }

    List<String> listed = new ArrayList<>();
    String token = "";
    for (int page = 0; page < keys.size(); page++) {
      Document document = xml(200, "GET", "/bkt?list-type=2&max-keys=1" + token, "");
      listed.addAll(texts(document, "Key"));
      List<String> next = texts(document, "NextContinuationToken");
      assertEquals(page == keys.size() - 1, next.isEmpty());
      token = next.isEmpty() ? "" : "&continuation-token=" + next.getFirst().replace("+", "%2B").replace("=", "%3D");
    }
    assertEquals(List.of("a\uFFFD", "a\uFFFD", "a\uFFFDb", "ab", "b\uFFFD", "b\uFFFD", "c"), listed);
  }

  private Document xml(int status, String method, String pathAndQuery, String body) throws Exception {
    HttpResponse<String> response = send(method, pathAndQuery, body);
    assertEquals(status, response.statusCode(), response.body());
    assertTrue(response.body().startsWith("<"), response.body());
    return DocumentBuilderFactory.newInstance().newDocumentBuilder()
        .parse(new ByteArrayInputStream(response.body().getBytes(StandardCharsets.UTF_8)));
  }

  private static List<String> texts(Document document, String element) {
    NodeList nodes = document.getElementsByTagName(element);
    return IntStream.range(0, nodes.getLength()).mapToObj(i -> nodes.item(i).getTextContent()).toList();
  }

  private HttpResponse<String> send(String method, String pathAndQuery, String body) throws Exception {
    return CLIENT.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + localS3.getPort() + pathAndQuery))
        .method(method, HttpRequest.BodyPublishers.ofString(body)).timeout(Duration.ofSeconds(30)).build(),
        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
  }

}
