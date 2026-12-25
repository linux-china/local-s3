package com.robothy.s3.rest;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import com.robothy.s3.core.exception.BucketNotExistException;
import com.robothy.s3.core.service.BucketService;
import com.robothy.s3.core.storage.LocalS3Store;
import com.robothy.s3.core.storage.PersistencePolicy;
import com.robothy.s3.rest.bootstrap.LocalS3Mode;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.BindException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.Comparator;
import java.util.stream.Stream;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class LocalS3Test {

  @Test
  void start() throws Exception {
    LocalS3 localS3 = LocalS3.builder()
        .bindHost("127.0.0.1")
        .port(-1)
        .build();
    localS3.start();
    localS3.shutdown();

    Path tempDirectory = Files.createTempDirectory("local-s3");
    localS3 = LocalS3.builder()
        .port(-1)
        .dataPath(tempDirectory.toAbsolutePath().toString())
        .build();
    localS3.start();
    localS3.shutdown();
    localS3.shutdown();
  }

  @Test
  void endpointNamesTheAddressThatClientsReach() {
    assertEquals("http://127.0.0.1:29090", LocalS3.builder().build().endpoint());
    assertEquals("https://127.0.0.1:29090", LocalS3.builder().tls(tls -> tls.selfSigned()).build().endpoint());
    assertEquals("http://192.168.1.10:8080",
        LocalS3.builder().bindHost("192.168.1.10").port(8080).build().endpoint());

    // Every interface is served, so the loopback address is the one that reaches it from this machine.
    assertEquals("http://127.0.0.1:29090", LocalS3.builder().bindHost("0.0.0.0").build().endpoint());
    assertEquals("http://127.0.0.1:29090", LocalS3.builder().bindHost("::").build().endpoint());
    // An IPv6 address is bracketed in a URL, whether or not it is given bracketed.
    assertEquals("http://[::1]:29090", LocalS3.builder().bindHost("::1").build().endpoint());
    assertEquals("http://[::1]:29090", LocalS3.builder().bindHost("[::1]").build().endpoint());

    LocalS3 randomPort = LocalS3.builder().port(-1).build();
    assertThrows(IllegalStateException.class, randomPort::endpoint,
        "The port of a service that isn't started yet isn't known.");
    randomPort.start();
    try {
      assertEquals("http://127.0.0.1:" + randomPort.getPort(), randomPort.endpoint());
    } finally {
      randomPort.shutdown();
    }
  }

  @Test
  void presignsUrlsThatTheServiceAnswers() throws Exception {
    LocalS3 localS3 = LocalS3.builder()
        .port(-1)
        .buckets("artifacts")
        .credentials("local-access-key", "local-secret-access-key")
        .build();
    localS3.start();

    try {
      String key = "reports/q1 summary.txt";
      String uploadUrl = localS3.presign("artifacts", key, Duration.ofMinutes(5), "PUT");
      HttpClient client = HttpClient.newHttpClient();
      assertEquals(200, client.send(HttpRequest.newBuilder(URI.create(uploadUrl))
              .PUT(HttpRequest.BodyPublishers.ofString("Hello")).build(),
          HttpResponse.BodyHandlers.discarding()).statusCode());

      HttpResponse<String> downloaded = client.send(
          HttpRequest.newBuilder(URI.create(localS3.presign("artifacts", key, Duration.ofMinutes(5)))).GET().build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(200, downloaded.statusCode());
      assertEquals("Hello", downloaded.body());

      String tampered = localS3.presign("artifacts", key, Duration.ofMinutes(5)).replaceAll("[0-9a-f]{64}$",
          "0".repeat(64));
      assertEquals(403, client.send(HttpRequest.newBuilder(URI.create(tampered)).GET().build(),
          HttpResponse.BodyHandlers.discarding()).statusCode());

      assertEquals(403, client.send(HttpRequest.newBuilder(
              URI.create(localS3.endpoint() + "/artifacts/reports/q1%20summary.txt")).GET().build(),
          HttpResponse.BodyHandlers.discarding()).statusCode(), "An unsigned request is still rejected.");

      assertThrows(IllegalArgumentException.class, () -> localS3.presign("artifacts", key, Duration.ofDays(8)));
    } finally {
      localS3.shutdown();
    }
  }

  @Test
  void presignsPlainUrlsWithoutCredentials() throws Exception {
    LocalS3 localS3 = LocalS3.builder().port(-1).buckets("artifacts").build();
    localS3.start();

    try {
      // The service answers unsigned requests, so a URL of an object needs no signature and doesn't expire.
      String url = localS3.presign("artifacts", "a b.txt", Duration.ofMinutes(5));
      assertEquals(localS3.endpoint() + "/artifacts/a%20b.txt", url);

      HttpClient client = HttpClient.newHttpClient();
      assertEquals(200, client.send(HttpRequest.newBuilder(URI.create(url))
              .PUT(HttpRequest.BodyPublishers.ofString("Hello")).build(),
          HttpResponse.BodyHandlers.discarding()).statusCode());
      assertEquals("Hello", client.send(HttpRequest.newBuilder(URI.create(url)).GET().build(),
          HttpResponse.BodyHandlers.ofString()).body());
    } finally {
      localS3.shutdown();
    }
  }

  @Test
  void testBuilder() {
    LocalS3 localS3 = LocalS3.builder()
        .dataPath("/tmp")
        .build();
    assertEquals("127.0.0.1", localS3.getBindHost());
    assertTrue(localS3.getDataPath().endsWith("tmp"));
    assertTrue(localS3.getPort() > 0);

    LocalS3 loopbackOnly = LocalS3.builder()
        .bindHost("127.0.0.1")
        .build();
    assertEquals("127.0.0.1", loopbackOnly.getBindHost());
    assertThrows(IllegalArgumentException.class, () -> LocalS3.builder().bindHost(" "));
    assertEquals(LocalS3Config.DEFAULT_MAX_REQUEST_BODY_SIZE, localS3.getMaxRequestBodySize());
    assertThrows(IllegalArgumentException.class, () -> LocalS3.builder().netty(netty -> netty.maxRequestBodySize(0)));
    assertThrows(IllegalArgumentException.class,
        () -> LocalS3.builder().netty(netty -> netty.maxRequestBodySize(LocalS3Config.DEFAULT_MAX_REQUEST_BODY_SIZE + 1L)));
    assertEquals(LocalS3Config.DEFAULT_IDLE_CONNECTION_TIMEOUT_SECONDS, localS3.getIdleConnectionTimeoutSeconds());
    assertEquals(0, LocalS3.builder().netty(netty -> netty.idleConnectionTimeoutSeconds(0)).build()
        .getIdleConnectionTimeoutSeconds());
    assertThrows(IllegalArgumentException.class, () -> LocalS3.builder().netty(netty -> netty.idleConnectionTimeoutSeconds(-1)));
    assertEquals(LocalS3Config.DEFAULT_MAX_REQUEST_HEADER_SIZE, localS3.getMaxRequestHeaderSize());
    assertEquals(4096, LocalS3.builder().netty(netty -> netty.maxRequestHeaderSize(4096)).build().getMaxRequestHeaderSize());
    assertThrows(IllegalArgumentException.class, () -> LocalS3.builder().netty(netty -> netty.maxRequestHeaderSize(0)));
  }

  /**
   * The settings of a domain are configured through the one method of that domain, which applies them to the builder
   * as they are called; the one-liners that turn a domain on with its defaults stay beside it.
   */
  @Test
  void groupsTheSettingsOfADomain() {
    LocalS3Config config = LocalS3.builder()
        .netty(netty -> netty.parentEventGroupThreadNum(3)
            .childEventGroupThreadNum(5)
            .s3ExecutorThreadNum(7)
            .virtualThreads(false)
            .daemonThreads(false)
            .maxRequestBodySize(1024)
            .requestBodyFileThreshold(512)
            .maxRequestHeaderSize(2048)
            .idleConnectionTimeoutSeconds(30))
        .tls(tls -> tls.selfSigned().required(true))
        .website(website -> website.allBuckets(true).indexDocument("home.html").errorDocument("404.html"))
        .icebergCatalog(iceberg -> iceberg.warehouse("s3://lakehouse/").credentialVending(false))
        .buildConfig();

    assertEquals(3, config.nettyParentEventGroupThreadNum());
    assertEquals(5, config.nettyChildEventGroupThreadNum());
    assertEquals(7, config.s3ExecutorThreadNum());
    assertFalse(config.virtualThreads());
    assertFalse(config.daemonThreads());
    assertEquals(1024, config.maxRequestBodySize());
    assertEquals(512, config.requestBodyFileThreshold());
    assertEquals(2048, config.maxRequestHeaderSize());
    assertEquals(30, config.idleConnectionTimeoutSeconds());

    assertTrue(config.tls().isSelfSigned());
    assertTrue(config.tlsRequired());

    assertTrue(config.website().enabled());
    assertTrue(config.website().allBuckets());
    assertEquals("home.html", config.website().indexDocument());
    assertEquals("404.html", config.website().errorDocument());

    // Configuring the catalog is asking for one, as icebergWarehouse(...) was before the settings were grouped.
    assertEquals("s3://lakehouse/", config.icebergCatalog().warehouse());
    assertTrue(config.icebergCatalog().createWarehouseBucket());
    assertFalse(config.icebergCatalog().credentialVending());
    assertNull(LocalS3.builder().icebergCatalog(iceberg -> iceberg.warehouse("s3://lakehouse/").enabled(false))
        .buildConfig().icebergCatalog(), "The catalog is dropped by enabled(false).");
    assertFalse(LocalS3.builder().website(website -> website.enabled(false)).buildConfig().website().enabled());
  }

  @Test
  void rejectsRequestBodyLargerThanLimit() throws Exception {
    LocalS3 localS3 = LocalS3.builder()
        .port(-1)
        .netty(netty -> netty.maxRequestBodySize(1024))
        .buckets("limit-bucket")
        .build();
    localS3.start();
    try {
      HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
      String objectUrl = "http://127.0.0.1:" + localS3.getPort() + "/limit-bucket/";

      HttpResponse<String> accepted = client.send(HttpRequest.newBuilder(URI.create(objectUrl + "small"))
          .PUT(HttpRequest.BodyPublishers.ofByteArray(new byte[1024])).build(), HttpResponse.BodyHandlers.ofString());
      assertEquals(200, accepted.statusCode());

      HttpResponse<String> rejected = client.send(HttpRequest.newBuilder(URI.create(objectUrl + "large"))
          .PUT(HttpRequest.BodyPublishers.ofByteArray(new byte[1025])).build(), HttpResponse.BodyHandlers.ofString());
      assertEquals(400, rejected.statusCode());
      assertTrue(rejected.body().contains("EntityTooLarge"));
    } finally {
      localS3.shutdown();
    }
  }

  @Test
  void rejectsAnAnnotationThatDeclaresALargerPayloadBeforeItsBodyIsSent() throws Exception {
    LocalS3 localS3 = LocalS3.builder().port(-1).buckets("annotated").build();
    localS3.start();
    try {
      // No body follows: the head alone is answered, instead of 100 Continue.
      String response = sendRawRequest(localS3.getPort(), "PUT /annotated/k?annotation&annotationName=n HTTP/1.1\r\n"
          + "Host: 127.0.0.1\r\n"
          + "Content-Length: " + (1024 * 1024 + 1) + "\r\n"
          + "Expect: 100-continue\r\n\r\n");
      assertTrue(response.startsWith("HTTP/1.1 400"), response);
      assertTrue(response.contains("<Code>EntityTooLarge</Code>"), response);

      String chunked = sendRawRequest(localS3.getPort(), "PUT /annotated/k?annotation&annotationName=n HTTP/1.1\r\n"
          + "Host: 127.0.0.1\r\n"
          + "x-amz-content-sha256: STREAMING-UNSIGNED-PAYLOAD-TRAILER\r\n"
          + "x-amz-decoded-content-length: " + (1024 * 1024 + 1) + "\r\n"
          + "Content-Length: " + (2 * 1024 * 1024) + "\r\n"
          + "Expect: 100-continue\r\n\r\n");
      assertTrue(chunked.startsWith("HTTP/1.1 400"), chunked);
      assertTrue(chunked.contains("<Code>EntityTooLarge</Code>"), chunked);
    } finally {
      localS3.shutdown();
    }
  }

  @Test
  void rejectsAConfigurationThatDeclaresALargerBodyBeforeItIsSent() throws Exception {
    LocalS3 localS3 = LocalS3.builder().port(-1).buckets("configured").build();
    localS3.start();
    try {
      // No body follows: the head alone is answered, instead of 100 Continue.
      String policy = sendRawRequest(localS3.getPort(), "PUT /configured?policy HTTP/1.1\r\n"
          + "Host: 127.0.0.1\r\n"
          + "Content-Length: " + (1024 * 1024 + 1) + "\r\n"
          + "Expect: 100-continue\r\n\r\n");
      assertTrue(policy.startsWith("HTTP/1.1 400"), policy);
      assertTrue(policy.contains("<Code>EntityTooLarge</Code>"), policy);

      String tagging = sendRawRequest(localS3.getPort(), "PUT /configured/k?tagging HTTP/1.1\r\n"
          + "Host: 127.0.0.1\r\n"
          + "x-amz-content-sha256: STREAMING-UNSIGNED-PAYLOAD-TRAILER\r\n"
          + "x-amz-decoded-content-length: " + (1024 * 1024 + 1) + "\r\n"
          + "Content-Length: " + (2 * 1024 * 1024) + "\r\n"
          + "Expect: 100-continue\r\n\r\n");
      assertTrue(tagging.startsWith("HTTP/1.1 400"), tagging);
      assertTrue(tagging.contains("<Code>EntityTooLarge</Code>"), tagging);
    } finally {
      localS3.shutdown();
    }
  }

  @Test
  void rejectsAConfigurationOfUndeclaredLengthThatIsTooLarge() throws Exception {
    LocalS3 localS3 = LocalS3.builder().port(-1).buckets("configured").build();
    localS3.start();
    try {
      HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
      String baseUrl = "http://127.0.0.1:" + localS3.getPort();
      byte[] body = new byte[1024 * 1024 + 1];
      Arrays.fill(body, (byte) ' ');
      for (String subresource : List.of("policy", "lifecycle", "cors", "logging")) {
        // A body published from a stream is sent with Transfer-Encoding: chunked, so its length is undeclared.
        HttpResponse<String> response = client.send(
            HttpRequest.newBuilder(URI.create(baseUrl + "/configured?" + subresource))
                .PUT(HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(body)))
                .build(),
            HttpResponse.BodyHandlers.ofString());
        assertEquals(400, response.statusCode(), subresource + ": " + response.body());
        assertTrue(response.body().contains("<Code>EntityTooLarge</Code>"), subresource + ": " + response.body());
      }
    } finally {
      localS3.shutdown();
    }
  }

  @Test
  void answersARejectedHeadAfterTheBodyOfAClientThatDoesNotExpectContinue() throws Exception {
    LocalS3 localS3 = LocalS3.builder().port(-1).buckets("annotated").build();
    localS3.start();
    try {
      // Like the AWS SDK, which sends no Expect header for most operations: the body follows the head at once, and
      // the error must still reach the client, rather than a reset of the connection.
      int length = 1024 * 1024 + 1;
      try (Socket socket = new Socket("127.0.0.1", localS3.getPort())) {
        socket.setSoTimeout(10_000);
        socket.getOutputStream().write(("PUT /annotated/k?annotation&annotationName=n HTTP/1.1\r\n"
            + "Host: 127.0.0.1\r\n"
            + "Content-Length: " + length + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        socket.getOutputStream().flush();
        byte[] head = new byte[12];
        assertEquals(12, socket.getInputStream().readNBytes(head, 0, 12));
        assertEquals("HTTP/1.1 400", new String(head, StandardCharsets.UTF_8));

        // The body that follows the error is received, and only then is the connection closed, without a reset.
        socket.getOutputStream().write("x".repeat(length).getBytes(StandardCharsets.UTF_8));
        socket.getOutputStream().flush();
        String rest = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(rest.contains("<Code>EntityTooLarge</Code>"), rest);
      }
    } finally {
      localS3.shutdown();
    }
  }

  /**
   * An operating system may drop an error that the client hasn't read yet when the connection is reset, as Windows
   * does, so each error is read here before the rest of the body is sent: a server that closes the connection without
   * receiving it then resets the connection on every operating system.
   */
  @Test
  void receivesTheRestOfARejectedBodyBeforeClosingTheConnection() throws Exception {
    int limit = 256 * 1024;
    LocalS3 localS3 = LocalS3.builder().port(-1).buckets("limited")
        .netty(netty -> netty.maxRequestBodySize(limit)).build();
    localS3.start();
    try {
      assertErrorSurvivesTheBody(localS3.getPort(), "/limited/declared",
          "Content-Length: " + 4 * limit + "\r\n\r\n", "x".repeat(4 * limit), "EntityTooLarge");
      // The length is undeclared, so the body is only rejected once its first chunk exceeds the limit.
      assertErrorSurvivesTheBody(localS3.getPort(), "/limited/undeclared",
          "Transfer-Encoding: chunked\r\n\r\n" + chunk(limit + 1), chunk(4 * limit) + "0\r\n\r\n", "EntityTooLarge");
      assertErrorSurvivesTheBody(localS3.getPort(), "/limited/%zz",
          "Content-Length: " + limit + "\r\n\r\n", "x".repeat(limit), "InvalidURI");
    } finally {
      localS3.shutdown();
    }
  }

  private static String chunk(int size) {
    return Integer.toHexString(size) + "\r\n" + "x".repeat(size) + "\r\n";
  }

  /**
   * Send a {@code PUT} up to where it is rejected, and the rest of its body once the status of the error arrived.
   */
  private static void assertErrorSurvivesTheBody(int port, String target, String headersAndStart, String rest,
                                                 String errorCode) throws Exception {
    try (Socket socket = new Socket("127.0.0.1", port)) {
      socket.setSoTimeout(10_000);
      socket.getOutputStream().write(("PUT " + target + " HTTP/1.1\r\nHost: 127.0.0.1\r\n" + headersAndStart)
          .getBytes(StandardCharsets.UTF_8));
      socket.getOutputStream().flush();
      assertEquals("HTTP/1.1 400", new String(socket.getInputStream().readNBytes(12), StandardCharsets.UTF_8), target);

      socket.getOutputStream().write(rest.getBytes(StandardCharsets.UTF_8));
      socket.getOutputStream().flush();
      String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      assertTrue(response.contains("<Code>" + errorCode + "</Code>"), target + ": " + response);
    }
  }

  @Test
  void shutdownRemovesShutdownHook() throws Exception {
    LocalS3 localS3 = LocalS3.builder().port(-1).build();
    localS3.start();
    Thread hook = (Thread) shutdownHook(localS3);
    assertNotNull(hook);

    localS3.shutdown();

    assertFalse(Runtime.getRuntime().removeShutdownHook(hook), "The shutdown hook should already be removed.");
    assertDoesNotThrow(localS3::shutdown);
  }

  @Test
  void canDisableShutdownHookRegistration() throws Exception {
    LocalS3 localS3 = LocalS3.builder()
        .port(-1)
        .netty(netty -> netty.registerShutdownHook(false))
        .build();
    localS3.start();
    try {
      assertNull(shutdownHook(localS3));
    } finally {
      localS3.shutdown();
    }
  }

  @Test
  void handlesRequestsOnExecutorThreads() throws Exception {
    AtomicReference<String> handlerThread = new AtomicReference<>();
    LocalS3 localS3 = LocalS3.builder()
        .port(-1)
        .buckets("thread-bucket")
        .changeListener(change -> {
          if (change.key() != null) {
            handlerThread.set(Thread.currentThread().getName());
          }
        })
        .build();
    localS3.start();
    try {
      HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
      HttpResponse<String> response = client.send(HttpRequest.newBuilder(
              URI.create("http://127.0.0.1:" + localS3.getPort() + "/thread-bucket/a.txt"))
          .PUT(HttpRequest.BodyPublishers.ofString("hello")).build(), HttpResponse.BodyHandlers.ofString());
      assertEquals(200, response.statusCode());
      // Change listeners run synchronously on the thread handling the request.
      assertTrue(handlerThread.get().startsWith("locals3-executor-group"),
          "Request handled on " + handlerThread.get() + " instead of the executor group.");
    } finally {
      localS3.shutdown();
    }
  }

  @Test
  void createsTrimmedDefaultBucketsAndPersistsThem() throws Exception {
    Path dataPath = Files.createTempDirectory("local-s3");
    LocalS3 localS3 = LocalS3.builder()
        .port(-1)
        .mode(LocalS3Mode.PERSISTENCE)
        .dataPath(dataPath.toString())
        .buckets("a-bucket", " b-bucket ", " ", "")
        .build();
    localS3.start();
    try {
      BucketService bucketService = localS3.getS3Manager().bucketService();
      assertEquals(2, bucketService.listBuckets().size());
      assertDoesNotThrow(() -> bucketService.getBucket("a-bucket"));
      assertDoesNotThrow(() -> bucketService.getBucket("b-bucket"));
      assertThrows(BucketNotExistException.class, () -> bucketService.getBucket(" b-bucket "));
      // The metadata of every bucket lives in the one store of the data directory.
      assertTrue(Files.isRegularFile(dataPath.resolve(LocalS3Store.FILE_NAME)));
    } finally {
      localS3.shutdown();
      deleteDirectory(dataPath);
    }
  }

  @Test
  void createsVersionedDefaultBucketsAgainOnReset() {
    LocalS3 localS3 = LocalS3.builder()
        .port(-1)
        .buckets("plain", " audit:versioned ")
        .versionedBuckets("history")
        .build();
    assertEquals(List.of("plain"), localS3.getConfig().buckets());
    assertEquals(List.of("audit", "history"), localS3.getConfig().versionedBuckets());
    localS3.start();
    try {
      BucketService bucketService = localS3.getS3Manager().bucketService();
      assertEquals(3, bucketService.listBuckets().size());
      assertNull(bucketService.getVersioningEnabled("plain"));
      assertEquals(Boolean.TRUE, bucketService.getVersioningEnabled("audit"));
      assertEquals(Boolean.TRUE, bucketService.getVersioningEnabled("history"));

      bucketService.setVersioningEnabled("audit", false);
      localS3.reset();
      assertEquals(Boolean.TRUE, localS3.getS3Manager().bucketService().getVersioningEnabled("audit"),
          "A reset creates the versioned buckets again.");
    } finally {
      localS3.shutdown();
    }
  }

  @Test
  void fromEnvironmentReadsVersionedBuckets() {
    LocalS3Config config = LocalS3.builder()
        .fromEnvironment(Map.of(LocalS3Environment.AWS_BUCKETS, "plain,audit:versioned")::get)
        .buildConfig();

    assertEquals(List.of("plain"), config.buckets());
    assertEquals(List.of("audit"), config.versionedBuckets());
  }

  /**
   * The S3 buckets and the vector buckets of a {@code PERSISTENCE} service are kept in the one store of its data
   * directory, so both managers hold that store and {@linkplain LocalS3#shutdown()} has to release both holds. A hold
   * that was left would keep the directory open for writing: the read-only open below would share that writable store
   * instead of opening one of its own.
   */
  @Test
  void shutdownReleasesEveryHoldOnTheStoreOfTheDataDirectory() throws Exception {
    Path dataPath = Files.createTempDirectory("local-s3");
    try {
      LocalS3 localS3 = LocalS3.builder()
          .port(-1)
          .mode(LocalS3Mode.PERSISTENCE)
          .dataPath(dataPath.toString())
          .buckets("a-bucket")
          .build();
      localS3.start();
      localS3.shutdown();

      try (LocalS3Store released = LocalS3Store.readOnly(dataPath)) {
        assertTrue(released.isReadOnly(),
            "The store of the data directory is closed, so it is opened again here, read-only.");
      }

      // The directory opens for writing again, and serves what the service left in it.
      LocalS3 restarted = LocalS3.builder()
          .port(-1)
          .mode(LocalS3Mode.PERSISTENCE)
          .dataPath(dataPath.toString())
          .build();
      restarted.start();
      try {
        assertDoesNotThrow(() -> restarted.getS3Manager().bucketService().getBucket("a-bucket"));
      } finally {
        restarted.shutdown();
      }
    } finally {
      deleteDirectory(dataPath);
    }
  }

  @Test
  void servesPersistentObjectRangesThroughFileRegions() throws Exception {
    Path dataPath = Files.createTempDirectory("local-s3");
    LocalS3 localS3 = LocalS3.builder()
        .port(-1)
        .mode(LocalS3Mode.PERSISTENCE)
        .dataPath(dataPath.toString())
        .buckets("file-bucket")
        .build();
    localS3.start();
    try {
      HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
      URI objectUrl = URI.create("http://127.0.0.1:" + localS3.getPort() + "/file-bucket/object");
      HttpResponse<Void> put = client.send(HttpRequest.newBuilder(objectUrl)
          .PUT(HttpRequest.BodyPublishers.ofString("0123456789")).build(), HttpResponse.BodyHandlers.discarding());
      assertEquals(200, put.statusCode());

      HttpResponse<String> get = client.send(HttpRequest.newBuilder(objectUrl)
              .header("Range", "bytes=2-5")
              .GET().build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(206, get.statusCode());
      assertEquals("bytes 2-5/10", get.headers().firstValue("content-range").orElse(null));
      assertEquals("2345", get.body());
    } finally {
      localS3.shutdown();
      deleteDirectory(dataPath);
    }
  }

  @Test
  void storesBodiesBufferedInTemporaryFiles() throws Exception {
    LocalS3 localS3 = LocalS3.builder()
        .port(-1)
        .netty(netty -> netty.requestBodyFileThreshold(1024))
        .buckets("file-bucket")
        .build();
    localS3.start();
    try {
      byte[] content = new byte[1024 * 1024 + 7];
      new Random(42).nextBytes(content);
      HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
      URI objectUrl = URI.create("http://127.0.0.1:" + localS3.getPort() + "/file-bucket/large");

      HttpResponse<Void> put = client.send(HttpRequest.newBuilder(objectUrl)
          .PUT(HttpRequest.BodyPublishers.ofByteArray(content)).build(), HttpResponse.BodyHandlers.discarding());
      assertEquals(200, put.statusCode());

      HttpResponse<byte[]> get = client.send(HttpRequest.newBuilder(objectUrl).GET().build(),
          HttpResponse.BodyHandlers.ofByteArray());
      assertEquals(200, get.statusCode());
      assertArrayEquals(content, get.body());
    } finally {
      localS3.shutdown();
    }
  }

  @Test
  void builtInstancesDontDependOnTheBuilder() {
    LocalS3Builder builder = LocalS3.builder().port(-1).buckets("first");
    LocalS3 first = builder.build();
    builder.bindHost("0.0.0.0").buckets("second");
    LocalS3 second = builder.build();

    assertEquals("127.0.0.1", first.getBindHost());
    assertEquals("0.0.0.0", second.getBindHost());
    first.start();
    try {
      BucketService bucketService = first.getS3Manager().bucketService();
      assertEquals(1, bucketService.listBuckets().size());
      assertDoesNotThrow(() -> bucketService.getBucket("first"));
    } finally {
      first.shutdown();
    }
  }

  @Test
  void rejectsSecondStartAndRestartsAfterShutdown() throws Exception {
    LocalS3 localS3 = LocalS3.builder().port(-1).build();
    localS3.start();
    try {
      assertThrows(IllegalStateException.class, localS3::start);
      assertEquals(200, listBuckets(localS3.getPort()));
    } finally {
      localS3.shutdown();
    }

    localS3.start();
    try {
      assertEquals(200, listBuckets(localS3.getPort()));
    } finally {
      localS3.shutdown();
    }
  }

  @Test
  void failedStartReleasesResourcesAndKeepsItsException() throws Exception {
    try (ServerSocket occupied = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
      long threads = countLocalS3Threads();
      LocalS3 localS3 = LocalS3.builder().port(occupied.getLocalPort()).build();

      Throwable thrown = assertThrows(Throwable.class, () -> {
        try (LocalS3 closed = localS3) {
          closed.start();
        }
      });
      assertInstanceOf(BindException.class, thrown, "close() must not hide the exception of start().");
      // Netty's sync() records its call site as a suppressed exception: a CompletionException in 4.2, a
      // RuntimeException in 4.1; close() adds nothing.
      for (Throwable suppressed : thrown.getSuppressed()) {
        assertTrue(suppressed instanceof CompletionException
                || "Rethrowing promise failure cause".equals(suppressed.getMessage()),
            () -> "Unexpected suppressed exception: " + suppressed);
      }

      long deadline = System.currentTimeMillis() + 5_000;
      while (countLocalS3Threads() > threads && System.currentTimeMillis() < deadline) {
        Thread.sleep(50);
      }
      assertEquals(threads, countLocalS3Threads(), "The event loop threads are released.");
      assertDoesNotThrow(localS3::shutdown);
    }
  }

  /**
   * Every manager of a {@code PERSISTENCE} service holds the store of the data directory by the time the port is bound,
   * and {@linkplain LocalS3#shutdown()} does nothing for a service that failed to start, so {@linkplain LocalS3#start()}
   * has to release them itself.
   */
  @Test
  void failedStartReleasesTheDataDirectory() throws Exception {
    Path dataPath = Files.createTempDirectory("local-s3");
    try {
      LocalS3 localS3;
      try (ServerSocket occupied = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
        localS3 = LocalS3.builder()
            .port(occupied.getLocalPort())
            .mode(LocalS3Mode.PERSISTENCE)
            .dataPath(dataPath.toString())
            .icebergCatalog(true)
            .buckets("a-bucket")
            .build();

        assertThrows(BindException.class, localS3::start);
        assertDataDirectoryReleased(dataPath);
      }

      // The same service starts once the port is free, and serves the directory.
      localS3.start();
      try {
        assertDoesNotThrow(() -> localS3.getS3Manager().bucketService().getBucket("a-bucket"));
      } finally {
        localS3.shutdown();
      }
      assertDataDirectoryReleased(dataPath);
    } finally {
      deleteDirectory(dataPath);
    }
  }

  /**
   * A manager that fails to load its data isn't handed to the service, which therefore can't close it.
   */
  @Test
  void startThatFailsToLoadTheVectorsReleasesTheDataDirectory() throws Exception {
    Path dataPath = Files.createTempDirectory("local-s3");
    try {
      Files.createFile(dataPath.resolve("vectors"));
      LocalS3 localS3 = LocalS3.builder()
          .port(-1)
          .mode(LocalS3Mode.PERSISTENCE)
          .dataPath(dataPath.toString())
          .build();

      assertThrows(UncheckedIOException.class, localS3::start);
      assertDataDirectoryReleased(dataPath);
    } finally {
      deleteDirectory(dataPath);
    }
  }

  /**
   * Assert that no service of this JVM holds the store of a data directory, which locks it against other processes: a
   * store that is still held is shared, and writable.
   */
  private static void assertDataDirectoryReleased(Path dataPath) {
    try (LocalS3Store released = LocalS3Store.readOnly(dataPath)) {
      assertTrue(released.isReadOnly(), "The data directory is still held.");
    }
  }

  /**
   * The variables of the Docker image configure an embedded service too, without imposing the defaults of the
   * image on it: what the environment doesn't set keeps the default of the builder.
   */
  @Test
  void fromEnvironmentAppliesOnlyTheVariablesThatAreSet() {
    Map<String, String> variables = Map.of(LocalS3Environment.LOCAL_S3_PORT, "29500");
    LocalS3 localS3 = LocalS3.builder().fromEnvironment(variables::get).build();

    assertEquals(29500, localS3.getPort());
    assertTrue(localS3.isVirtualThreads());
    assertFalse(LocalS3.builder().fromEnvironment(Map.of(LocalS3Environment.LOCAL_S3_VIRTUAL_THREADS, "false")::get).build()
        .isVirtualThreads());
    assertEquals("127.0.0.1", localS3.getBindHost(), "An embedded service stays local by default.");
    assertEquals(LocalS3Mode.IN_MEMORY, localS3.getMode());
    assertNull(localS3.getDataPath());
    assertTrue(localS3.isDaemonThreads());
  }

  /**
   * A data path is the initial data of an IN_MEMORY service, so setting it must not switch the mode, although
   * {@code dataPath} on its own does.
   */
  @Test
  void fromEnvironmentAppliesThePersistencePolicy() {
    assertEquals(PersistencePolicy.DURABLE, LocalS3.builder().buildConfig().persistencePolicy(),
        "Committing every change is the default.");
    assertEquals(PersistencePolicy.FAST, LocalS3.builder()
        .fromEnvironment(Map.of(LocalS3Environment.LOCAL_S3_PERSISTENCE_POLICY, "fast")::get)
        .buildConfig().persistencePolicy());

    IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> LocalS3.builder()
        .fromEnvironment(Map.of(LocalS3Environment.LOCAL_S3_PERSISTENCE_POLICY, "eventually")::get));
    assertTrue(e.getMessage().contains(LocalS3Environment.LOCAL_S3_PERSISTENCE_POLICY), e.getMessage());
  }

  @Test
  void fromEnvironmentLetsTheModeWinOverTheDataPath() {
    Map<String, String> variables = Map.of(
        LocalS3Environment.LOCAL_S3_DATA_PATH, "/var/lib/local-s3",
        LocalS3Environment.LOCAL_S3_MODE, "in_memory");
    LocalS3 localS3 = LocalS3.builder().fromEnvironment(variables::get).build();

    assertEquals(Path.of("/var/lib/local-s3"), localS3.getDataPath());
    assertEquals(LocalS3Mode.IN_MEMORY, localS3.getMode());
  }

  @Test
  void fromEnvironmentReadsTheBucketsAndTheVirtualHostDomains() {
    Map<String, String> variables = Map.of(
        LocalS3Environment.LOCAL_S3_VIRTUAL_HOST_DOMAINS, "s3, s3.local",
        LocalS3Environment.AWS_BUCKETS, "bucket-a, bucket-b,",
        LocalS3Environment.LOCAL_S3_ACCESS_KEY_ID, "access-key-id",
        LocalS3Environment.LOCAL_S3_SECRET_ACCESS_KEY, "secret-access-key");
    LocalS3 localS3 = LocalS3.builder().port(-1).fromEnvironment(variables::get).build();

    assertEquals(List.of("s3", "s3.local"), localS3.getVirtualHostDomains());
  }

  @Test
  void fromEnvironmentRejectsInvalidValues() {
    assertThrows(IllegalArgumentException.class,
        () -> LocalS3.builder().fromEnvironment(Map.of(LocalS3Environment.LOCAL_S3_PORT, "65536")::get));
    assertThrows(IllegalArgumentException.class,
        () -> LocalS3.builder().fromEnvironment(Map.of(LocalS3Environment.LOCAL_S3_PORT, "http")::get));
    assertThrows(IllegalArgumentException.class,
        () -> LocalS3.builder().fromEnvironment(Map.of(LocalS3Environment.LOCAL_S3_MODE, "CLOUD")::get));
    assertThrows(IllegalArgumentException.class,
        () -> LocalS3.builder().fromEnvironment(Map.of(LocalS3Environment.LOCAL_S3_ACCESS_KEY_ID, "access-key-id")::get),
        "The access key ID and the secret access key are configured together.");
  }

  /**
   * {@code AWS_ACCESS_KEY_ID} is where the AWS SDKs read the client credentials of a developer from, e.g. a real key,
   * so a service reads its own credentials from it only when it is told to, as the Docker images are.
   */
  @Test
  void fromEnvironmentReadsTheAwsCredentialsOnlyWhenToldTo() {
    Map<String, String> aws = Map.of(
        LocalS3Environment.AWS_ACCESS_KEY_ID, "AKIAREALKEY00001234",
        LocalS3Environment.AWS_SECRET_ACCESS_KEY, "real-secret");
    assertFalse(LocalS3.builder().fromEnvironment(aws::get).buildConfig().authenticationEnabled());

    Map<String, String> fromAws = new HashMap<>(aws);
    fromAws.put(LocalS3Environment.LOCAL_S3_CREDENTIALS_FROM_AWS_ENV, "true");
    LocalS3Config config = LocalS3.builder().fromEnvironment(fromAws::get).buildConfig();
    assertEquals("AKIAREALKEY00001234", config.accessKeyId());
    assertEquals("real-secret", config.secretAccessKey());

    Map<String, String> both = new HashMap<>(fromAws);
    both.put(LocalS3Environment.LOCAL_S3_ACCESS_KEY_ID, "local");
    both.put(LocalS3Environment.LOCAL_S3_SECRET_ACCESS_KEY, "local-secret");
    config = LocalS3.builder().fromEnvironment(both::get).buildConfig();
    assertEquals("local", config.accessKeyId(), "The variables of LocalS3 win over the ones of AWS.");
    assertEquals("local-secret", config.secretAccessKey());
  }

  @Test
  void masksTheAccessKeyIdForTheLog() {
    assertEquals("AKIA****1234", LocalS3Environment.maskAccessKeyId("AKIAREALKEY00001234"));
    assertEquals("l****", LocalS3Environment.maskAccessKeyId("local"));
  }

  @Test
  void failureBeforeBindingKeepsItsException() {
    LocalS3 invalid = LocalS3.builder().port(-1).mode(LocalS3Mode.PERSISTENCE).build();
    NullPointerException thrown = assertThrows(NullPointerException.class, () -> {
      try (LocalS3 closed = invalid) {
        closed.start();
      }
    });
    assertEquals(0, thrown.getSuppressed().length);
  }

  private static int listBuckets(int port) throws Exception {
    HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/")).GET().build(),
        HttpResponse.BodyHandlers.discarding()).statusCode();
  }

  private static long countLocalS3Threads() {
    return localS3Threads().size();
  }

  private static List<Thread> localS3Threads() {
    return Thread.getAllStackTraces().keySet().stream()
        .filter(thread -> thread.isAlive() && thread.getName().startsWith("locals3-")
            && !thread.getName().equals("locals3-shutdown-hook"))
        .toList();
  }

  /**
   * Wait until the threads of the services that the other tests started are gone, so that a test that looks
   * at the threads of its own service doesn't find theirs.
   */
  private static void awaitNoLocalS3Threads() throws InterruptedException {
    long deadline = System.currentTimeMillis() + 5_000;
    while (!localS3Threads().isEmpty() && System.currentTimeMillis() < deadline) {
      Thread.sleep(50);
    }
    assertEquals(List.of(), localS3Threads().stream().map(Thread::getName).toList(),
        "Threads of a service that another test started are still running.");
  }

  /**
   * A service that isn't shut down, e.g. by a test that forgets to, must not keep the JVM alive; the shutdown
   * hook stops it while the JVM exits.
   */
  @Test
  void servesRequestsOnDaemonThreadsByDefault() throws Exception {
    awaitNoLocalS3Threads();
    LocalS3 localS3 = LocalS3.builder().port(-1).build();
    localS3.start();
    try {
      List<Thread> threads = localS3Threads();
      assertFalse(threads.isEmpty(), "No thread of the service was started.");
      for (Thread thread : threads) {
        assertTrue(thread.isDaemon(), thread.getName() + " is not a daemon thread.");
      }
    } finally {
      localS3.shutdown();
    }
  }

  /**
   * A standalone server, whose {@code main} starts the service and returns, is kept running by its threads.
   */
  @Test
  void servesRequestsOnNonDaemonThreadsWhenConfigured() throws Exception {
    awaitNoLocalS3Threads();
    LocalS3 localS3 = LocalS3.builder().port(-1).netty(netty -> netty.daemonThreads(false)).build();
    localS3.start();
    try {
      List<Thread> threads = localS3Threads();
      assertFalse(threads.isEmpty(), "No thread of the service was started.");
      for (Thread thread : threads) {
        assertFalse(thread.isDaemon(), thread.getName() + " is a daemon thread.");
      }
    } finally {
      localS3.shutdown();
    }
  }

  /**
   * Netty creates the threads of a group as it needs them, so several threads can name one at the same time.
   */
  @Test
  void namesThreadsUniquelyWhenTheyAreCreatedConcurrently() throws Exception {
    NettyServer.NamingThreadFactory factory = new NettyServer.NamingThreadFactory("locals3-naming-test", true);
    int creators = 8;
    int threadsPerCreator = 200;
    ExecutorService executor = Executors.newFixedThreadPool(creators);
    try {
      CountDownLatch start = new CountDownLatch(1);
      List<Future<List<String>>> created = new ArrayList<>();
      for (int i = 0; i < creators; i++) {
        created.add(executor.submit(() -> {
          assertTrue(start.await(5, TimeUnit.SECONDS));
          List<String> names = new ArrayList<>();
          for (int j = 0; j < threadsPerCreator; j++) {
            Thread thread = factory.newThread(() -> { });
            assertTrue(thread.isDaemon());
            names.add(thread.getName());
          }
          return names;
        }));
      }
      start.countDown();

      Set<String> names = new HashSet<>();
      for (Future<List<String>> names_ : created) {
        names.addAll(names_.get(10, TimeUnit.SECONDS));
      }
      assertEquals(creators * threadsPerCreator, names.size(), "The factory gave two threads the same name.");
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  void respondsWithS3ErrorsToUnsupportedRequests() throws Exception {
    LocalS3 localS3 = LocalS3.builder().port(-1).build();
    localS3.start();
    try {
      HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
      URI uri = URI.create("http://127.0.0.1:" + localS3.getPort() + "/bucket");

      HttpResponse<String> xml = client.send(HttpRequest.newBuilder(uri)
          .method("PATCH", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
      assertEquals(501, xml.statusCode());
      assertEquals("application/xml", xml.headers().firstValue("content-type").orElse(null));
      assertTrue(xml.body().contains("<Code>NotImplemented</Code>"), xml.body());

      HttpResponse<String> json = client.send(HttpRequest.newBuilder(uri)
          .header("Content-Type", "application/json")
          .method("PATCH", HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.ofString());
      assertEquals(404, json.statusCode());
      assertEquals("NotFoundException", json.headers().firstValue("x-amzn-errortype").orElse(null));
      assertTrue(json.body().startsWith("{\"message\":"), json.body());
    } finally {
      localS3.shutdown();
    }
  }

  @Test
  void validatesBucketNames() throws Exception {
    assertThrows(IllegalArgumentException.class, () -> LocalS3.builder().buckets("My_Bucket"));
    assertThrows(IllegalArgumentException.class, () -> LocalS3.builder().buckets("ab:versioned"));

    LocalS3 localS3 = LocalS3.builder().port(-1).build();
    localS3.start();
    try {
      HttpResponse<String> rejected = createBucket(localS3.getPort(), "My_Bucket");
      assertEquals(400, rejected.statusCode());
      assertTrue(rejected.body().contains("<Code>InvalidBucketName</Code>"), rejected.body());
      assertEquals(200, createBucket(localS3.getPort(), "my-bucket").statusCode());
    } finally {
      localS3.shutdown();
    }
  }

  private static HttpResponse<String> createBucket(int port, String bucketName) throws Exception {
    HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/" + bucketName))
        .PUT(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void rejectsBucketNamesFromTheHostHeaderThatEscapeTheDataPath() throws Exception {
    Path directory = Files.createTempDirectory("local-s3");
    Path dataPath = directory.resolve("data");
    LocalS3 localS3 = LocalS3.builder().port(-1).dataPath(dataPath.toString()).build();
    localS3.start();
    try {
      // A virtual-hosted-style CreateBucket whose bucket name traverses out of the data path.
      String response = sendRawRequest(localS3.getPort(), "PUT / HTTP/1.1\r\n"
          + "Host: ../escaped.localhost:" + localS3.getPort() + "\r\n"
          + "Content-Length: 0\r\n"
          + "Connection: close\r\n\r\n");
      assertTrue(response.contains("400"), response);
      assertTrue(response.contains("<Code>InvalidBucketName</Code>"), response);
      assertFalse(Files.exists(directory.resolve("escaped.bucket.meta")));
    } finally {
      localS3.shutdown();
      deleteDirectory(directory);
    }
  }

  /**
   * Send a raw request, which can carry a {@code Host} header that {@linkplain HttpClient} refuses to set.
   */
  private static String sendRawRequest(int port, String request) throws Exception {
    try (Socket socket = new Socket("127.0.0.1", port)) {
      socket.setSoTimeout(10_000);
      socket.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8));
      socket.getOutputStream().flush();

      ByteArrayOutputStream received = new ByteArrayOutputStream();
      byte[] buffer = new byte[1024];
      try {
        int read;
        while ((read = socket.getInputStream().read(buffer)) != -1) {
          received.write(buffer, 0, read);
        }
      } catch (SocketTimeoutException e) {
        // The server kept the connection open; what arrived so far is the response.
      }
      return received.toString(StandardCharsets.UTF_8);
    }
  }

  @Test
  void answersHealthChecksWithoutAuthentication() throws Exception {
    LocalS3 localS3 = LocalS3.builder().port(-1).credentials("access-key-id", "secret-access-key").build();
    localS3.start();
    try {
      HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
      String baseUrl = "http://127.0.0.1:" + localS3.getPort();

      HttpResponse<String> get = client.send(HttpRequest.newBuilder(URI.create(baseUrl + "/_health")).GET().build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(200, get.statusCode());
      assertEquals("application/json", get.headers().firstValue("content-type").orElse(null));
      assertEquals("{\"status\":\"UP\"}", get.body());

      HttpResponse<String> head = client.send(HttpRequest.newBuilder(URI.create(baseUrl + "/_health/"))
          .method("HEAD", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
      assertEquals(200, head.statusCode());
      assertEquals("", head.body());

      // Other requests still need to be signed.
      assertEquals(403, client.send(HttpRequest.newBuilder(URI.create(baseUrl + "/")).GET().build(),
          HttpResponse.BodyHandlers.discarding()).statusCode());
    } finally {
      localS3.shutdown();
    }
  }

  @Test
  void bindsRandomPortOnStart() throws Exception {
    LocalS3 first = LocalS3.builder().port(-1).build();
    LocalS3 second = LocalS3.builder().port(0).build();
    assertEquals(0, first.getPort(), "A random port is only known once bound.");
    first.start();
    second.start();
    try {
      assertTrue(first.getPort() > 0);
      assertTrue(second.getPort() > 0);
      assertNotEquals(first.getPort(), second.getPort());

      HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
      HttpResponse<String> response = client.send(HttpRequest.newBuilder(
          URI.create("http://127.0.0.1:" + first.getPort() + "/")).GET().build(), HttpResponse.BodyHandlers.ofString());
      assertEquals(200, response.statusCode());
    } finally {
      first.shutdown();
      second.shutdown();
    }
    assertThrows(IllegalArgumentException.class, () -> LocalS3.builder().port(65536));
  }

  @Test
  void restartsOnSamePort() {
    LocalS3 random = LocalS3.builder().port(-1).build();
    random.start();
    int port = random.getPort();
    random.shutdown();
    for (int i = 0; i < 3; i++) {
      LocalS3 localS3 = LocalS3.builder().port(port).build();
      localS3.start();
      long begin = System.nanoTime();
      localS3.shutdown();
      long elapsedMillis = (System.nanoTime() - begin) / 1_000_000;
      assertTrue(elapsedMillis < 5_000, "shutdown() took " + elapsedMillis + " ms");
    }
  }
  /**
   * The shutdown hook that a service registered, which it doesn't expose.
   */
  private static Object shutdownHook(LocalS3 localS3) throws ReflectiveOperationException {
    Field field = LocalS3.class.getDeclaredField("shutdownHook");
    field.setAccessible(true);
    return field.get(localS3);
  }

  /**
   * Delete a directory and everything in it; nothing if it doesn't exist.
   */
  private static void deleteDirectory(Path directory) throws IOException {
    if (!Files.exists(directory)) {
      return;
    }
    try (Stream<Path> paths = Files.walk(directory)) {
      for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }


  @Test
  void takesOverTheDataOfAStoppedInMemoryService() {
    List<String> previousChanges = new java.util.concurrent.CopyOnWriteArrayList<>();
    LocalS3 previous = LocalS3.builder().port(-1)
        .events(events -> events.listener(change -> previousChanges.add(change.bucketName())))
        .build();
    previous.start();
    previous.getS3Manager().bucketService().createBucket("kept");
    previous.getS3Manager().addChangeListener(change -> previousChanges.add(change.bucketName()));
    previous.shutdown();
    previousChanges.clear();

    List<String> changes = new java.util.concurrent.CopyOnWriteArrayList<>();
    LocalS3 next = LocalS3.builder().port(-1).buckets("configured")
        .events(events -> events.listener(change -> changes.add(change.bucketName())))
        .build();
    assertTrue(next.takeOverDataOf(previous));
    assertThrows(IllegalStateException.class, previous::getS3Manager, "The data is moved, not shared.");
    assertFalse(next.takeOverDataOf(previous), "Nothing is left to take over.");
    next.start();
    try {
      BucketService buckets = next.getS3Manager().bucketService();
      assertDoesNotThrow(() -> buckets.getBucket("kept"));
      assertDoesNotThrow(() -> buckets.getBucket("configured"));
      buckets.createBucket("after");
      assertTrue(changes.contains("after"));
      assertTrue(previousChanges.isEmpty(), "The listeners of the previous service no longer hear of the changes.");
    } finally {
      next.shutdown();
    }
  }

  @Test
  void refusesToTakeOverDataThatCannotBackTheService() throws IOException {
    LocalS3 running = LocalS3.builder().port(-1).build();
    running.start();
    try {
      assertFalse(LocalS3.builder().port(-1).build().takeOverDataOf(running), "A running service keeps its data.");
    } finally {
      running.shutdown();
    }
    assertFalse(LocalS3.builder().port(-1).storage(storage -> storage.maxInMemoryBytes(1024)).build().takeOverDataOf(running),
        "A manager is created with its in-memory limit.");
    Path dataPath = Files.createTempDirectory("local-s3");
    assertFalse(LocalS3.builder().port(-1).dataPath(dataPath.toString()).build().takeOverDataOf(running),
        "A manager starts from the initial data of its data path.");
    assertFalse(LocalS3.builder().port(-1).build().takeOverDataOf(LocalS3.builder().port(-1).build()),
        "A service that was never started holds no data.");
    assertTrue(LocalS3.builder().port(-1).build().takeOverDataOf(running));
  }
}
