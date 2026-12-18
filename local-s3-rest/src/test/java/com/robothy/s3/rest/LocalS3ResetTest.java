package com.robothy.s3.rest;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.robothy.s3.core.event.S3ChangeType;
import com.robothy.s3.rest.bootstrap.LocalS3Mode;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * A reset replaces the data of several managers one after the other, then applies the default buckets and the seeders
 * again; see {@code docs/deployment.md#admin-endpoints}. A request sees the service before it or after it, never in
 * between.
 */
class LocalS3ResetTest {

  private final HttpClient client = HttpClient.newHttpClient();

  /**
   * A request that arrives while the seeders run again waits for them, rather than finding the seeded object gone.
   */
  @Test
  void aRequestThatArrivesDuringAResetWaitsForTheWholeReset() throws Exception {
    CountDownLatch seeding = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    AtomicInteger runs = new AtomicInteger();
    LocalS3 localS3 = LocalS3.builder().port(-1).mode(LocalS3Mode.IN_MEMORY)
        .seeder(fixtures -> {
          if (runs.incrementAndGet() > 1) {
            // The reset: the data of the managers is replaced, and the seeded object isn't put back yet.
            seeding.countDown();
            await(release);
          }
          fixtures.object("fixtures", "hello.txt", "Hello!".getBytes(UTF_8));
        })
        .build();
    localS3.start();
    try {
      assertEquals(200, get(localS3, "/fixtures/hello.txt").statusCode());

      // Requested over HTTP, so that the reset request is itself one that the gate lets through.
      CompletableFuture<HttpResponse<String>> reset = client.sendAsync(
          HttpRequest.newBuilder(endpoint(localS3, "/_admin/reset")).POST(HttpRequest.BodyPublishers.noBody()).build(),
          HttpResponse.BodyHandlers.ofString());
      assertTrue(seeding.await(10, TimeUnit.SECONDS), "The reset runs the seeder again.");

      CompletableFuture<HttpResponse<String>> object = client.sendAsync(
          HttpRequest.newBuilder(endpoint(localS3, "/fixtures/hello.txt")).GET().build(),
          HttpResponse.BodyHandlers.ofString());
      CompletableFuture<HttpResponse<String>> bucket = client.sendAsync(
          HttpRequest.newBuilder(endpoint(localS3, "/fixtures")).method("HEAD", HttpRequest.BodyPublishers.noBody())
              .build(),
          HttpResponse.BodyHandlers.ofString());
      assertThrows(TimeoutException.class, () -> object.get(500, TimeUnit.MILLISECONDS),
          "A request waits for the reset in progress.");
      assertFalse(bucket.isDone(), "Every request waits, not only the ones of the object.");

      release.countDown();
      assertEquals(200, reset.get(10, TimeUnit.SECONDS).statusCode());
      HttpResponse<String> response = object.get(10, TimeUnit.SECONDS);
      assertEquals(200, response.statusCode(), "Answered once the seeder put the object back: " + response.body());
      assertEquals("Hello!", response.body());
      assertEquals(200, bucket.get(10, TimeUnit.SECONDS).statusCode());
    } finally {
      release.countDown();
      localS3.shutdown();
    }
  }

  /**
   * A listener that runs on the thread of the reset, and calls the service over HTTP when it hears of a seeded object,
   * hears of it once the reset is done, rather than waiting for a reset that waits for it.
   */
  @Test
  void aListenerThatCallsTheServiceDuringAResetHearsOfTheChangesOnceTheResetIsDone() throws Exception {
    List<Integer> statuses = new CopyOnWriteArrayList<>();
    LocalS3[] service = new LocalS3[1];
    LocalS3 localS3 = LocalS3.builder().port(-1).mode(LocalS3Mode.IN_MEMORY).buckets("bucket")
        .seeder(fixtures -> fixtures.object("fixtures", "hello.txt", "Hello!".getBytes(UTF_8)))
        .events(events -> events.listener(change -> {
          // The changes of the start are delivered before the server listens.
          if (change.type() == S3ChangeType.OBJECT_CREATED && service[0].isRunning()) {
            try {
              statuses.add(client.send(
                  HttpRequest.newBuilder(endpoint(service[0], "/fixtures/hello.txt")).GET()
                      .timeout(Duration.ofSeconds(30)).build(),
                  HttpResponse.BodyHandlers.discarding()).statusCode());
            } catch (IOException e) {
              throw new UncheckedIOException(e);
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
              throw new UncheckedIOException(new InterruptedIOException());
            }
          }
        }))
        .build();
    service[0] = localS3;
    localS3.start();
    try {
      CompletableFuture<Void> reset = CompletableFuture.runAsync(localS3::reset);
      reset.get(20, TimeUnit.SECONDS);

      assertEquals(List.of(200), statuses, "The listener found the service reset, with the seeded object.");
    } finally {
      localS3.shutdown();
    }
  }

  /**
   * A listener that runs on the thread of a request, and calls the service over HTTP, doesn't hold off a reset that
   * another thread requests meanwhile: the reset would wait for the request, which waits for the listener, whose call
   * waits for the reset. The changes of a request are delivered once it no longer holds the reset off.
   */
  @Test
  void aListenerThatCallsTheServiceOnTheThreadOfARequestDoesNotHoldOffAReset() throws Exception {
    CountDownLatch listening = new CountDownLatch(1);
    CountDownLatch call = new CountDownLatch(1);
    List<Object> calls = new CopyOnWriteArrayList<>();
    LocalS3[] service = new LocalS3[1];
    LocalS3 localS3 = LocalS3.builder().port(-1).mode(LocalS3Mode.IN_MEMORY).buckets("bucket")
        .events(events -> events.listener(change -> {
          if (change.type() != S3ChangeType.OBJECT_CREATED || !"a.txt".equals(change.key())) {
            return;
          }
          listening.countDown();
          await(call);
          try {
            // Bounded, so that the test fails rather than hangs if the call waits for the reset.
            calls.add(client.send(HttpRequest.newBuilder(endpoint(service[0], "/bucket/a.txt")).GET()
                .timeout(Duration.ofSeconds(10)).build(), HttpResponse.BodyHandlers.discarding()).statusCode());
          } catch (IOException e) {
            calls.add(e);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            calls.add(e);
          }
        }))
        .build();
    service[0] = localS3;
    localS3.start();
    try {
      CompletableFuture<HttpResponse<String>> put = client.sendAsync(
          HttpRequest.newBuilder(endpoint(localS3, "/bucket/a.txt")).PUT(HttpRequest.BodyPublishers.ofString("a"))
              .timeout(Duration.ofSeconds(30)).build(),
          HttpResponse.BodyHandlers.ofString());
      assertTrue(listening.await(10, TimeUnit.SECONDS), "The listener hears of the object.");

      CompletableFuture<Void> reset = CompletableFuture.runAsync(localS3::reset);
      // Done while the listener still runs on the thread of the request, rather than once the listener is done.
      reset.get(10, TimeUnit.SECONDS);

      call.countDown();
      HttpResponse<String> response = put.get(20, TimeUnit.SECONDS);
      assertEquals(200, response.statusCode(), response.body());
      assertEquals(List.of(404), calls, "The listener found the service reset, without the object.");
    } finally {
      call.countDown();
      localS3.shutdown();
    }
  }

  /**
   * A listener that runs on the thread of a request may reset the service: it runs once the request no longer holds a
   * reset off, so the reset doesn't wait for the request, i.e. for itself.
   */
  @Test
  void aListenerOnTheThreadOfARequestMayResetTheService() throws Exception {
    List<Throwable> failures = new CopyOnWriteArrayList<>();
    LocalS3[] service = new LocalS3[1];
    LocalS3 localS3 = LocalS3.builder().port(-1).mode(LocalS3Mode.IN_MEMORY)
        .events(events -> events.listener(change -> {
          if (change.type() == S3ChangeType.OBJECT_CREATED) {
            try {
              service[0].reset();
            } catch (RuntimeException e) {
              failures.add(e);
            }
          }
        }))
        .buckets("bucket")
        .build();
    service[0] = localS3;
    localS3.start();
    try {
      HttpResponse<String> put = client.send(HttpRequest.newBuilder(endpoint(localS3, "/bucket/a.txt"))
          .PUT(HttpRequest.BodyPublishers.ofString("a")).timeout(Duration.ofSeconds(20)).build(),
          HttpResponse.BodyHandlers.ofString());

      assertEquals(200, put.statusCode(), put.body());
      assertEquals(List.of(), failures, "The listener reset the service.");
      assertEquals(404, get(localS3, "/bucket/a.txt").statusCode(), "The object was dropped by the reset.");
      assertEquals(200, client.send(HttpRequest.newBuilder(endpoint(localS3, "/bucket"))
          .method("HEAD", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.discarding())
          .statusCode(), "The default bucket was created again.");
    } finally {
      localS3.shutdown();
    }
  }

  private static void await(CountDownLatch latch) {
    try {
      if (!latch.await(20, TimeUnit.SECONDS)) {
        throw new IllegalStateException("Not released.");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  private HttpResponse<String> get(LocalS3 localS3, String path) throws Exception {
    return client.send(HttpRequest.newBuilder(endpoint(localS3, path)).GET().build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private static URI endpoint(LocalS3 localS3, String path) {
    return URI.create("http://localhost:" + localS3.getPort() + path);
  }

}
