package com.robothy.s3.rest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.robothy.s3.rest.bootstrap.LocalS3Mode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The built-in MCP server, {@code POST /_mcp}: the handshake, the tools an agent stores and reads artifacts with, the
 * objects as resources, and the guards.
 */
class McpTest {

  private final HttpClient client = HttpClient.newHttpClient();

  private final ObjectMapper objectMapper = new ObjectMapper();

  private final AtomicInteger ids = new AtomicInteger();

  @Test
  void isOffUnlessTurnedOn() throws Exception {
    LocalS3 localS3 = LocalS3.builder().port(-1).mode(LocalS3Mode.IN_MEMORY).build();
    localS3.start();
    try {
      HttpResponse<String> response = post(localS3, request("ping", Map.of()), Map.of());
      assertNotEquals(200, response.statusCode(), response.body());
    } finally {
      localS3.shutdown();
    }
  }

  @Test
  void initializesAndListsItsTools() throws Exception {
    LocalS3 localS3 = start();
    try {
      JsonNode initialize = rpc(localS3, "initialize", Map.of("protocolVersion", "2025-06-18",
          "capabilities", Map.of(), "clientInfo", Map.of("name", "test", "version", "1")));
      assertEquals("2025-06-18", initialize.at("/result/protocolVersion").asString());
      assertEquals("LocalS3", initialize.at("/result/serverInfo/name").asString());
      assertTrue(initialize.at("/result/capabilities").has("tools"));
      assertTrue(initialize.at("/result/capabilities").has("resources"));

      // A version the server doesn't know is answered with the latest it does.
      assertEquals("2025-11-25", rpc(localS3, "initialize", Map.of("protocolVersion", "1999-01-01"))
          .at("/result/protocolVersion").asString());

      HttpResponse<String> initialized = post(localS3,
          Map.of("jsonrpc", "2.0", "method", "notifications/initialized"), Map.of());
      assertEquals(202, initialized.statusCode());
      assertEquals("", initialized.body());

      Set<String> tools = new HashSet<>();
      rpc(localS3, "tools/list", Map.of()).at("/result/tools").forEach(tool -> {
        tools.add(tool.get("name").asString());
        assertEquals("object", tool.at("/inputSchema/type").asString());
      });
      assertEquals(Set.of("list_buckets", "list_objects", "read_object", "put_object", "presign", "delete_object",
          "create_bucket"), tools);

      assertEquals(0, rpc(localS3, "ping", Map.of()).get("result").size());
      assertEquals(-32601, rpc(localS3, "sampling/createMessage", Map.of()).at("/error/code").asInt());
      assertEquals(-32602, rpc(localS3, "tools/call", Map.of("name", "nope")).at("/error/code").asInt());
    } finally {
      localS3.shutdown();
    }
  }

  @Test
  void storesListsReadsAndDeletesAnArtifact() throws Exception {
    LocalS3 localS3 = start();
    try {
      JsonNode created = call(localS3, "create_bucket", Map.of("bucket", "artifacts"));
      assertFalse(created.get("isError").asBoolean(), created.toString());

      JsonNode put = call(localS3, "put_object", Map.of("bucket", "artifacts", "key", "reports/summary.md",
          "content", "# Done\n"));
      assertFalse(put.get("isError").asBoolean(), put.toString());
      assertEquals(7, put.at("/structuredContent/size").asLong());
      assertEquals("s3://artifacts/reports/summary.md", put.at("/structuredContent/uri").asString());
      assertTrue(put.at("/structuredContent/contentType").asString().startsWith("text/markdown"));

      JsonNode buckets = call(localS3, "list_buckets", Map.of());
      assertEquals("artifacts", buckets.at("/structuredContent/buckets/0/name").asString());
      // The same result as text, for the clients that read text alone.
      assertEquals(buckets.get("structuredContent"),
          objectMapper.readTree(buckets.at("/content/0/text").asString()));

      JsonNode root = call(localS3, "list_objects", Map.of("bucket", "artifacts"));
      assertEquals("reports/", root.at("/structuredContent/commonPrefixes/0").asString());
      assertEquals(0, root.at("/structuredContent/objects").size());
      JsonNode all = call(localS3, "list_objects", Map.of("bucket", "artifacts", "delimiter", ""));
      assertEquals("reports/summary.md", all.at("/structuredContent/objects/0/key").asString());

      JsonNode read = call(localS3, "read_object", Map.of("bucket", "artifacts", "key", "reports/summary.md"));
      assertEquals("# Done\n", read.at("/content/0/text").asString());
      assertFalse(read.at("/structuredContent/truncated").asBoolean());

      JsonNode deleted = call(localS3, "delete_object", Map.of("bucket", "artifacts", "key", "reports/summary.md"));
      assertFalse(deleted.get("isError").asBoolean(), deleted.toString());
      JsonNode missing = call(localS3, "read_object", Map.of("bucket", "artifacts", "key", "reports/summary.md"));
      assertTrue(missing.get("isError").asBoolean());
      assertTrue(missing.at("/content/0/text").asString().startsWith("NoSuchKey"), missing.toString());

      // A tool failure is a result the model reads, not an error of the protocol.
      JsonNode invalid = call(localS3, "put_object", Map.of("bucket", "artifacts", "key", "a.txt"));
      assertTrue(invalid.get("isError").asBoolean());
      assertTrue(invalid.at("/content/0/text").asString().contains("content"));
      // 2^32 + 5 would be 5 as an int, which is in range.
      JsonNode tooMany = call(localS3, "list_objects", Map.of("bucket", "artifacts", "max_keys", 4294967301L));
      assertTrue(tooMany.get("isError").asBoolean(), tooMany.toString());
      assertTrue(tooMany.at("/content/0/text").asString().contains("max_keys"), tooMany.toString());
    } finally {
      localS3.shutdown();
    }
  }

  @Test
  void readsALargeObjectARangeAtATime() throws Exception {
    LocalS3 localS3 = start();
    try {
      call(localS3, "put_object", Map.of("bucket", "bucket", "key", "log.txt", "content", "0123456789"));

      JsonNode head = call(localS3, "read_object", Map.of("bucket", "bucket", "key", "log.txt", "max_bytes", 4));
      assertEquals("0123", head.at("/content/0/text").asString());
      assertTrue(head.at("/structuredContent/truncated").asBoolean());
      assertEquals("bytes 0-3/10", head.at("/structuredContent/range").asString());
      assertTrue(head.at("/content/1/text").asString().contains("bytes=4-"), head.toString());

      JsonNode rest = call(localS3, "read_object", Map.of("bucket", "bucket", "key", "log.txt", "range", "bytes=4-"));
      assertEquals("456789", rest.at("/content/0/text").asString());
      JsonNode tail = call(localS3, "read_object", Map.of("bucket", "bucket", "key", "log.txt", "range", "bytes=-2"));
      assertEquals("89", tail.at("/content/0/text").asString());
    } finally {
      localS3.shutdown();
    }
  }

  @Test
  void stopsAReadBeforeACharacterItWouldCut() throws Exception {
    LocalS3 localS3 = start();
    try {
      // "a" then two 3-byte characters: 7 bytes.
      call(localS3, "put_object", Map.of("bucket", "bucket", "key", "zh.txt", "content", "a中文"));

      JsonNode head = call(localS3, "read_object", Map.of("bucket", "bucket", "key", "zh.txt", "max_bytes", 3));
      assertEquals("a", head.at("/content/0/text").asString());
      assertEquals("bytes 0-0/7", head.at("/structuredContent/range").asString());
      assertTrue(head.at("/content/1/text").asString().contains("bytes=1-"), head.toString());

      JsonNode next = call(localS3, "read_object", Map.of("bucket", "bucket", "key", "zh.txt", "range", "bytes=1-",
          "max_bytes", 5));
      assertEquals("中", next.at("/content/0/text").asString());
      assertEquals("bytes 1-3/7", next.at("/structuredContent/range").asString());

      call(localS3, "put_object", Map.of("bucket", "bucket", "key", "empty.txt", "content", ""));
      JsonNode empty = call(localS3, "read_object", Map.of("bucket", "bucket", "key", "empty.txt", "range",
          "bytes=0-9"));
      assertEquals("", empty.at("/content/0/text").asString());
      assertEquals(0, empty.at("/structuredContent/size").asLong());
    } finally {
      localS3.shutdown();
    }
  }

  @Test
  void readsBinaryContentAsBase64() throws Exception {
    LocalS3 localS3 = start();
    try {
      byte[] png = {(byte) 0x89, 'P', 'N', 'G', 0, 1, 2};
      String data = Base64.getEncoder().encodeToString(png);
      JsonNode put = call(localS3, "put_object", Map.of("bucket", "bucket", "key", "chart.png", "content", data,
          "encoding", "base64"));
      assertEquals(png.length, put.at("/structuredContent/size").asLong());

      JsonNode read = call(localS3, "read_object", Map.of("bucket", "bucket", "key", "chart.png"));
      assertEquals("image", read.at("/content/1/type").asString());
      assertEquals("image/png", read.at("/content/1/mimeType").asString());
      assertEquals(data, read.at("/content/1/data").asString());
      assertEquals("base64", read.at("/structuredContent/encoding").asString());

      // Line breaks of a wrapped encoding are fine; text outside the alphabet is refused rather than skipped.
      String wrapped = data.substring(0, 4) + "\r\n" + data.substring(4);
      JsonNode again = call(localS3, "put_object", Map.of("bucket", "bucket", "key", "wrapped.png", "content", wrapped,
          "encoding", "base64"));
      assertEquals(png.length, again.at("/structuredContent/size").asLong(), again.toString());
      JsonNode corrupt = call(localS3, "put_object", Map.of("bucket", "bucket", "key", "corrupt.png",
          "content", data + "<truncated>", "encoding", "base64"));
      assertTrue(corrupt.get("isError").asBoolean(), corrupt.toString());
      assertTrue(corrupt.at("/content/0/text").asString().contains("content is not valid base64"), corrupt.toString());
      JsonNode none = call(localS3, "read_object", Map.of("bucket", "bucket", "key", "corrupt.png"));
      assertTrue(none.get("isError").asBoolean(), "Nothing is stored: " + none);
    } finally {
      localS3.shutdown();
    }
  }

  @Test
  void readsUntypedContentAsTextOnlyWhenItIsUtf8() throws Exception {
    LocalS3 localS3 = start();
    try {
      // No NUL byte, but 0xFF and a lone continuation byte are not UTF-8.
      byte[] binary = {'a', (byte) 0xFF, (byte) 0x80, 'b'};
      String data = Base64.getEncoder().encodeToString(binary);
      call(localS3, "put_object", Map.of("bucket", "bucket", "key", "blob", "content", data, "encoding", "base64"));
      JsonNode read = call(localS3, "read_object", Map.of("bucket", "bucket", "key", "blob"));
      assertEquals("base64", read.at("/structuredContent/encoding").asString());
      assertEquals(data, read.at("/content/1/resource/blob").asString());

      String utf8 = Base64.getEncoder().encodeToString("a中文".getBytes(StandardCharsets.UTF_8));
      call(localS3, "put_object", Map.of("bucket", "bucket", "key", "note", "content", utf8, "encoding", "base64"));
      JsonNode text = call(localS3, "read_object", Map.of("bucket", "bucket", "key", "note"));
      assertEquals("utf-8", text.at("/structuredContent/encoding").asString());
      assertEquals("a中文", text.at("/content/0/text").asString());

      // A read that cuts a character is still text, stopped before it.
      JsonNode head = call(localS3, "read_object", Map.of("bucket", "bucket", "key", "note", "max_bytes", 5));
      assertEquals("utf-8", head.at("/structuredContent/encoding").asString());
      assertEquals("a中", head.at("/content/0/text").asString());
    } finally {
      localS3.shutdown();
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
      "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
      "application/vnd.openxmlformats-officedocument.presentationml.presentation",
      "application/vnd.sqlite3"})
  void readsABinaryTypeWhoseNameHasATextFormatAsBase64(String contentType) throws Exception {
    LocalS3 localS3 = start();
    try {
      // Plain ASCII, so that it is the type that decides rather than the bytes.
      assertReadAsBase64(localS3, contentType, "PK".getBytes(StandardCharsets.US_ASCII));
      assertReadAsBase64(localS3, contentType, new byte[] {'P', 'K', 3, 4, 0, (byte) 0xFF, (byte) 0x80});
    } finally {
      localS3.shutdown();
    }
  }

  @Test
  void readsContentOfATextTypeThatIsNotUtf8AsBase64() throws Exception {
    LocalS3 localS3 = start();
    try {
      assertReadAsBase64(localS3, "text/plain; charset=gbk", "中文内容".getBytes("GBK"));
      assertReadAsBase64(localS3, "text/csv; charset=utf-16le", "a,b".getBytes(StandardCharsets.UTF_16LE));
      // E.g. stored with Content-Encoding: gzip.
      assertReadAsBase64(localS3, "application/json", new byte[] {0x1F, (byte) 0x8B, 8, 0});
    } finally {
      localS3.shutdown();
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"text/x-log", "Text/Plain; charset=UTF-8", "application/json", "application/x-ndjson",
      "application/vnd.api+json; charset=utf-8", "application/xml", "application/atom+xml", "image/svg+xml",
      "application/yaml", "application/x-yaml", "application/javascript", "application/toml", "application/sql"})
  void readsUtf8OfATextTypeAsText(String contentType) throws Exception {
    LocalS3 localS3 = start();
    try {
      call(localS3, "put_object", Map.of("bucket", "bucket", "key", "text", "content", "a中文",
          "content_type", contentType));
      JsonNode read = call(localS3, "read_object", Map.of("bucket", "bucket", "key", "text"));
      assertEquals("utf-8", read.at("/structuredContent/encoding").asString(), read.toString());
      assertEquals("a中文", read.at("/content/0/text").asString());
      assertEquals("a中文", rpc(localS3, "resources/read", Map.of("uri", "s3://bucket/text"))
          .at("/result/contents/0/text").asString());
    } finally {
      localS3.shutdown();
    }
  }

  @Test
  void leavesOutTheCharactersThatARangeCuts() throws Exception {
    LocalS3 localS3 = start();
    try {
      // "a" then three 3-byte characters: 10 bytes.
      call(localS3, "put_object", Map.of("bucket", "bucket", "key", "zh.txt", "content", "a中文字"));

      JsonNode head = readRange(localS3, "bytes=0-4");
      assertEquals("a中", head.at("/content/0/text").asString(), head.toString());
      assertEquals("bytes 0-3/10", head.at("/structuredContent/range").asString());
      assertTrue(head.at("/structuredContent/truncated").asBoolean());
      assertTrue(head.at("/content/1/text").asString().contains("bytes=4-"), head.toString());

      JsonNode tail = readRange(localS3, "bytes=-5");
      assertEquals("字", tail.at("/content/0/text").asString(), tail.toString());
      assertEquals("bytes 7-9/10", tail.at("/structuredContent/range").asString());
      assertFalse(tail.at("/structuredContent/truncated").asBoolean());
      assertTrue(tail.at("/content/1/text").asString().contains("Bytes 5-6"), tail.toString());

      JsonNode middle = readRange(localS3, "bytes=2-8");
      assertEquals("文", middle.at("/content/0/text").asString(), middle.toString());
      assertEquals("bytes 4-6/10", middle.at("/structuredContent/range").asString());

      // Without a whole character there is no text to return, only the bytes.
      JsonNode within = readRange(localS3, "bytes=2-4");
      assertEquals("base64", within.at("/structuredContent/encoding").asString(), within.toString());
      assertEquals("bytes 2-4/10", within.at("/structuredContent/range").asString());
      assertEquals(Base64.getEncoder().encodeToString(
              Arrays.copyOfRange("a中文字".getBytes(StandardCharsets.UTF_8), 2, 5)),
          within.at("/content/1/resource/blob").asString());
    } finally {
      localS3.shutdown();
    }
  }

  private JsonNode readRange(LocalS3 localS3, String range) throws Exception {
    return call(localS3, "read_object", Map.of("bucket", "bucket", "key", "zh.txt", "range", range));
  }

  /**
   * Store the bytes with a content type, and read the same bytes back with the tool and as a resource.
   */
  private void assertReadAsBase64(LocalS3 localS3, String contentType, byte[] bytes) throws Exception {
    String data = Base64.getEncoder().encodeToString(bytes);
    call(localS3, "put_object", Map.of("bucket", "bucket", "key", "binary", "content", data, "encoding", "base64",
        "content_type", contentType));

    JsonNode read = call(localS3, "read_object", Map.of("bucket", "bucket", "key", "binary"));
    assertEquals("base64", read.at("/structuredContent/encoding").asString(), read.toString());
    assertEquals(contentType, read.at("/structuredContent/contentType").asString());
    assertEquals(data, read.at("/content/1/resource/blob").asString());

    JsonNode resource = rpc(localS3, "resources/read", Map.of("uri", "s3://bucket/binary"));
    assertEquals(data, resource.at("/result/contents/0/blob").asString(), resource.toString());
    assertTrue(resource.at("/result/contents/0/text").isMissingNode(), resource.toString());
  }

  @Test
  void presignsAUrlThatReadsTheObjectWithoutCredentials() throws Exception {
    String accessKeyId = "AKIAIOSFODNN7EXAMPLE";
    String secretAccessKey = "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY";
    LocalS3 localS3 = LocalS3.builder().port(-1).mode(LocalS3Mode.IN_MEMORY).buckets("bucket")
        .credentials(accessKeyId, secretAccessKey).features(f -> f.mcp(true)).build();
    localS3.start();
    try {
      Map<String, String> bearer = Map.of("Authorization", "Bearer " + secretAccessKey);
      call(localS3, bearer, "put_object", Map.of("bucket", "bucket", "key", "report.html", "content", "<p>ok</p>"));
      JsonNode presigned = call(localS3, bearer, "presign", Map.of("bucket", "bucket", "key", "report.html",
          "expires_in", 600));
      assertTrue(presigned.at("/structuredContent/signed").asBoolean());
      assertEquals(600, presigned.at("/structuredContent/expiresIn").asLong());

      String url = presigned.at("/structuredContent/url").asString();
      HttpResponse<String> object = client.send(HttpRequest.newBuilder(URI.create(url)).GET().build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(200, object.statusCode(), object.body());
      assertEquals("<p>ok</p>", object.body());
    } finally {
      localS3.shutdown();
    }
  }

  @Test
  void listsAndReadsTheObjectsAsResources() throws Exception {
    LocalS3 localS3 = LocalS3.builder().port(-1).mode(LocalS3Mode.IN_MEMORY).buckets("aaa", "bbb")
        .features(f -> f.mcp(true)).build();
    localS3.start();
    try {
      for (int i = 0; i < 120; i++) {
        call(localS3, "put_object", Map.of("bucket", "aaa", "key", String.format("k%03d.txt", i), "content", "a" + i));
      }
      call(localS3, "put_object", Map.of("bucket", "bbb", "key", "dir/my file.json", "content", "{}"));

      List<String> uris = new ArrayList<>();
      String cursor = null;
      int pages = 0;
      do {
        JsonNode page = rpc(localS3, "resources/list", cursor == null ? Map.of() : Map.of("cursor", cursor));
        page.at("/result/resources").forEach(resource -> uris.add(resource.get("uri").asString()));
        cursor = page.at("/result/nextCursor").isMissingNode() ? null : page.at("/result/nextCursor").asString();
        pages++;
      } while (cursor != null && pages < 10);
      assertEquals(121, uris.size());
      assertEquals(2, pages);
      assertEquals("s3://aaa/k000.txt", uris.getFirst());
      assertEquals("s3://bbb/dir/my%20file.json", uris.getLast());

      JsonNode read = rpc(localS3, "resources/read", Map.of("uri", "s3://bbb/dir/my%20file.json"));
      assertEquals("{}", read.at("/result/contents/0/text").asString());
      assertTrue(read.at("/result/contents/0/mimeType").asString().startsWith("application/json"));
      // An agent may write the key as it is.
      assertEquals("{}", rpc(localS3, "resources/read", Map.of("uri", "s3://bbb/dir/my file.json"))
          .at("/result/contents/0/text").asString());

      assertEquals(-32002, rpc(localS3, "resources/read", Map.of("uri", "s3://bbb/missing.txt"))
          .at("/error/code").asInt());
      assertEquals("s3://{bucket}/{key}", rpc(localS3, "resources/templates/list", Map.of())
          .at("/result/resourceTemplates/0/uriTemplate").asString());
    } finally {
      localS3.shutdown();
    }
  }

  /**
   * The result of {@code resources/read} can't say that it was cut off, so a resource is read as a whole or not at all.
   */
  @ParameterizedTest
  @ValueSource(strings = {"text/plain", "application/zip"})
  void refusesToReadAResourceThatIsTooLargeAsAWhole(String contentType) throws Exception {
    int limit = 4 * 1024 * 1024;
    LocalS3 localS3 = start();
    try {
      putObject(localS3, "fits", contentType, "a".repeat(limit));
      JsonNode content = rpc(localS3, "resources/read", Map.of("uri", "s3://bucket/fits")).at("/result/contents/0");
      assertEquals(limit, contentType.startsWith("text/") ? content.path("text").asString().length()
          : Base64.getDecoder().decode(content.path("blob").asString()).length);

      putObject(localS3, "too-large", contentType, "a".repeat(limit) + "b");
      JsonNode refused = rpc(localS3, "resources/read", Map.of("uri", "s3://bucket/too-large"));
      assertFalse(refused.has("result"), "a part of the object was returned");
      assertEquals(-32602, refused.at("/error/code").asInt());
      String message = refused.at("/error/message").asString();
      assertTrue(message.contains(String.valueOf(limit + 1)) && message.contains("read_object"), message);

      // What the message tells the agent to do.
      JsonNode head = call(localS3, "read_object", Map.of("bucket", "bucket", "key", "too-large", "max_bytes", limit));
      assertTrue(head.at("/structuredContent/truncated").asBoolean());
      JsonNode rest = call(localS3, "read_object", Map.of("bucket", "bucket", "key", "too-large",
          "range", "bytes=" + limit + "-"));
      assertEquals("bytes " + limit + "-" + limit + "/" + (limit + 1),
          rest.at("/structuredContent/range").asString());
    } finally {
      localS3.shutdown();
    }
  }

  private void putObject(LocalS3 localS3, String key, String contentType, String content) throws Exception {
    HttpResponse<String> response = client.send(HttpRequest.newBuilder(
            URI.create("http://127.0.0.1:" + localS3.getPort() + "/bucket/" + key))
        .header("Content-Type", contentType)
        .PUT(HttpRequest.BodyPublishers.ofString(content)).build(), HttpResponse.BodyHandlers.ofString());
    assertEquals(200, response.statusCode(), response.body());
  }

  @Test
  void wantsTheCredentialsOfTheServiceAndALocalOrigin() throws Exception {
    String accessKeyId = "AKIAIOSFODNN7EXAMPLE";
    String secretAccessKey = "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY";
    LocalS3 localS3 = LocalS3.builder().port(-1).mode(LocalS3Mode.IN_MEMORY)
        .credentials(accessKeyId, secretAccessKey).features(f -> f.mcp(true)).build();
    localS3.start();
    try {
      Map<String, Object> ping = request("ping", Map.of());
      HttpResponse<String> anonymous = post(localS3, ping, Map.of());
      assertEquals(401, anonymous.statusCode());
      assertTrue(anonymous.headers().firstValue("WWW-Authenticate").isPresent());
      assertEquals(401, post(localS3, ping, Map.of("Authorization", "Bearer wrong")).statusCode());

      assertEquals(200, post(localS3, ping, Map.of("Authorization", "Bearer " + secretAccessKey)).statusCode());
      String basic = "Basic " + Base64.getEncoder()
          .encodeToString((accessKeyId + ":" + secretAccessKey).getBytes(StandardCharsets.UTF_8));
      assertEquals(200, post(localS3, ping, Map.of("Authorization", basic)).statusCode());

      Map<String, String> bearer = Map.of("Authorization", "Bearer " + secretAccessKey);
      assertEquals(403, post(localS3, ping, Map.of("Authorization", "Bearer " + secretAccessKey,
          "Origin", "https://evil.example")).statusCode());
      assertEquals(200, post(localS3, ping, Map.of("Authorization", "Bearer " + secretAccessKey,
          "Origin", "http://localhost:5173")).statusCode());

      HttpResponse<String> stream = client.send(HttpRequest.newBuilder(
          URI.create("http://127.0.0.1:" + localS3.getPort() + "/_mcp")).header("Authorization",
          bearer.get("Authorization")).GET().build(), HttpResponse.BodyHandlers.ofString());
      assertEquals(405, stream.statusCode());

      assertEquals(400, post(localS3, ping, Map.of("Authorization", "Bearer " + secretAccessKey,
          "MCP-Protocol-Version", "1999-01-01")).statusCode());
    } finally {
      localS3.shutdown();
    }
  }

  private static LocalS3 start() {
    LocalS3 localS3 = LocalS3.builder().port(-1).mode(LocalS3Mode.IN_MEMORY).buckets("bucket")
        .features(f -> f.mcp(true)).build();
    localS3.start();
    return localS3;
  }

  private JsonNode call(LocalS3 localS3, String tool, Map<String, Object> arguments) throws Exception {
    return call(localS3, Map.of(), tool, arguments);
  }

  private JsonNode call(LocalS3 localS3, Map<String, String> headers, String tool, Map<String, Object> arguments)
      throws Exception {
    JsonNode response = rpc(localS3, headers, "tools/call", Map.of("name", tool, "arguments", arguments));
    assertTrue(response.has("result"), response.toString());
    return response.get("result");
  }

  private JsonNode rpc(LocalS3 localS3, String method, Map<String, Object> params) throws Exception {
    return rpc(localS3, Map.of(), method, params);
  }

  private JsonNode rpc(LocalS3 localS3, Map<String, String> headers, String method, Map<String, Object> params)
      throws Exception {
    HttpResponse<String> response = post(localS3, request(method, params), headers);
    assertEquals(200, response.statusCode(), response.body());
    assertEquals("application/json", response.headers().firstValue("Content-Type").orElseThrow());
    return objectMapper.readTree(response.body());
  }

  private Map<String, Object> request(String method, Map<String, Object> params) {
    return Map.of("jsonrpc", "2.0", "id", ids.incrementAndGet(), "method", method, "params", params);
  }

  private HttpResponse<String> post(LocalS3 localS3, Map<String, Object> message, Map<String, String> headers)
      throws Exception {
    HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + localS3.getPort() + "/_mcp"))
        .header("Content-Type", "application/json")
        .header("Accept", "application/json, text/event-stream")
        .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(message)));
    headers.forEach(request::header);
    return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
  }

}
