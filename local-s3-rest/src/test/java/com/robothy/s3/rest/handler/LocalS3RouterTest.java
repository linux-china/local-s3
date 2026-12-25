package com.robothy.s3.rest.handler;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import com.robothy.netty.http.RouterHttpRequest;
import com.robothy.netty.http.RouterHttpRequestHandler;
import com.robothy.netty.router.Route;
import com.robothy.s3.core.exception.LocalS3RequestException;
import com.robothy.s3.core.exception.S3ErrorCode;
import com.robothy.s3.rest.netty.OperationHandler;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class LocalS3RouterTest {

  @Test
  void match() throws IllegalAccessException {
    LocalS3Router localS3Router = new LocalS3Router();

    RouterHttpRequestHandler handler1 = mock(RouterHttpRequestHandler.class, "handler1");
    localS3Router.route(Route.builder()
        .method(HttpMethod.GET).path("/a")
        .paramMatcher(params -> params.containsKey("versioning"))
        .handler(handler1)
        .build());

    RouterHttpRequestHandler handler2 = mock(RouterHttpRequestHandler.class, "handler2");
    localS3Router.route(Route.builder()
        .method(HttpMethod.GET).path("/a")
        .paramMatcher(params -> params.containsKey("versioning"))
        .headerMatcher(headers -> headers.containsKey("x-header"))
        .handler(handler2)
        .build());

    RouterHttpRequestHandler matchedHandler1 = localS3Router.match(RouterHttpRequest.builder()
        .method(HttpMethod.GET).path("/a")
        .params(Map.of("versioning", List.of("true")))
        .build());
    assertSame(handler1, ((OperationHandler) matchedHandler1).handler());

    RouterHttpRequestHandler matchedHandler2 = localS3Router.match(RouterHttpRequest.builder()
        .method(HttpMethod.GET).path("/a")
        .params(Map.of("versioning", List.of("true")))
        .headers(Map.of("x-header", "value"))
        .build());
    assertSame(handler2, ((OperationHandler) matchedHandler2).handler());
  }

  @Test
  void matchPath() {
    LocalS3Router localS3Router = new LocalS3Router();
    Map<String, List<Route>> rules = new HashMap<>();

    List<Route> pathRule1 = mock(List.class, "pathRule1");
    List<Route> objectPathRule = mock(List.class, "objectPathRule");
    List<Route> bucketPathRule = mock(List.class, "bucketPathRule");
    rules.put("/a/b", pathRule1);
    rules.put(LocalS3Router.BUCKET_KEY_PATH, objectPathRule);
    rules.put(LocalS3Router.BUCKET_PATH, bucketPathRule);

    assertSame(pathRule1, localS3Router.matchPath(rules, RouterHttpRequest.builder().path("/a/b/").build()));
    assertSame(pathRule1, localS3Router.matchPath(rules, RouterHttpRequest.builder().path("/a/b").build()));

    RouterHttpRequest bucketOperation1 = RouterHttpRequest.builder().path("/a").build();
    assertSame(bucketPathRule, localS3Router.matchPath(rules, bucketOperation1));
    assertEquals("a", bucketOperation1.parameter("bucket").get());
    assertTrue(bucketOperation1.parameter("key").isEmpty());

    RouterHttpRequest bucketOperation2 = RouterHttpRequest.builder().path("/a/").build();
    assertSame(bucketPathRule, localS3Router.matchPath(rules, bucketOperation2));
    assertEquals("a", bucketOperation2.parameter("bucket").get());
    assertTrue(bucketOperation2.parameter("key").isEmpty());

    List<Route> listBucketsRule = mock(List.class, "listBucketsRule");
    rules.put("/", listBucketsRule);
    assertSame(listBucketsRule, localS3Router.matchPath(rules, RouterHttpRequest.builder().path("/")
        .headers(new HashMap<>(Map.of(HttpHeaderNames.HOST.toString(), "localhost:29090"))).build()));

    RouterHttpRequest bucketOperation3 = RouterHttpRequest.builder().path("/")
        .headers(Map.of(HttpHeaderNames.HOST.toString(), "images.example.com.s3.us-east-1.amazonaws.com")).build();
    assertSame(bucketPathRule, localS3Router.matchPath(rules, bucketOperation3));
    assertEquals("images.example.com", bucketOperation3.parameter("bucket").get());
    assertFalse(bucketOperation3.parameter("key").isPresent());

    RouterHttpRequest objectOperation1 = RouterHttpRequest.builder().path("/a/key").build();
    assertSame(objectPathRule, localS3Router.matchPath(rules, objectOperation1));
    assertEquals("a", objectOperation1.parameter("bucket").get());
    assertEquals("key", objectOperation1.parameter("key").get());

    RouterHttpRequest objectOperation2 = RouterHttpRequest.builder().path("/a/key/").build();
    assertSame(objectPathRule, localS3Router.matchPath(rules, objectOperation2));
    assertEquals("a", objectOperation2.parameter("bucket").get());
    assertEquals("key/", objectOperation2.parameter("key").get());

    RouterHttpRequest objectOperation3 = RouterHttpRequest.builder().path("/a/dir/a.txt").build();
    assertSame(objectPathRule, localS3Router.matchPath(rules, objectOperation3));
    assertEquals("a", objectOperation3.parameter("bucket").get());
    assertEquals("dir/a.txt", objectOperation3.parameter("key").get());

    RouterHttpRequest objectOperation4 = RouterHttpRequest.builder().path("/a/dir/sub-dir/").build();
    assertSame(objectPathRule, localS3Router.matchPath(rules, objectOperation4));
    assertEquals("a", objectOperation4.parameter("bucket").get());
    assertEquals("dir/sub-dir/", objectOperation4.parameter("key").get());

    RouterHttpRequest objectOperation5 = RouterHttpRequest.builder().path("/a/dir/sub-dir/")
        .headers(Map.of(HttpHeaderNames.HOST.toString(), "bucket1.s3.localhost")).build();
    assertSame(objectPathRule, localS3Router.matchPath(rules, objectOperation5));
    assertEquals("bucket1.s3", objectOperation5.parameter("bucket").get());
    assertEquals("a/dir/sub-dir/", objectOperation5.parameter("key").get());

    // A virtual-hosted request whose key happens to be a path of the service is an object operation.
    RouterHttpRequest objectOperation6 = RouterHttpRequest.builder().path("/a/b")
        .headers(Map.of(HttpHeaderNames.HOST.toString(), "bucket1.localhost")).build();
    assertSame(objectPathRule, localS3Router.matchPath(rules, objectOperation6));
    assertEquals("bucket1", objectOperation6.parameter("bucket").get());
    assertEquals("a/b", objectOperation6.parameter("key").get());

    // Only "/" itself is the bucket of the Host: "//" names the key "/".
    RouterHttpRequest objectOperation7 = RouterHttpRequest.builder().path("//")
        .headers(Map.of(HttpHeaderNames.HOST.toString(), "bucket1.localhost")).build();
    assertSame(objectPathRule, localS3Router.matchPath(rules, objectOperation7));
    assertEquals("bucket1", objectOperation7.parameter("bucket").get());
    assertEquals("/", objectOperation7.parameter("key").get());
  }

  @Test
  void virtualHostedHealthCheckKeepsItsPath() {
    LocalS3Router localS3Router = new LocalS3Router();
    Map<String, List<Route>> rules = new HashMap<>();
    List<Route> healthCheckRule = mock(List.class, "healthCheckRule");
    rules.put(LocalS3Router.HEALTH_CHECK_PATH, healthCheckRule);
    rules.put(LocalS3Router.BUCKET_KEY_PATH, mock(List.class, "objectPathRule"));

    assertSame(healthCheckRule, localS3Router.matchPath(rules, RouterHttpRequest.builder().path("/_health")
        .headers(Map.of(HttpHeaderNames.HOST.toString(), "bucket1.localhost")).build()));
  }

  @Test
  void trimPath() {
    LocalS3Router localS3Router = new LocalS3Router();
    localS3Router.trimPath("/").equals("");
    localS3Router.trimPath("/a").equals("/a");
    localS3Router.trimPath("/a/").equals("/a");
    localS3Router.trimPath("/a/b").equals("/a/b");
    localS3Router.trimPath("/a/b/ ").equals("/a/b");
  }


  @Test
  void verifyRoutesRejectsRoutesWithTheSameConditions() {
    LocalS3Router router = new LocalS3Router();
    router.route("GetBucketLifecycle", route(HttpMethod.GET, ParamCondition.has("lifecycle"), null));
    router.route("GetBucketLifecycleConfiguration", route(HttpMethod.GET, ParamCondition.has("lifecycle"), null));

    IllegalStateException thrown = assertThrows(IllegalStateException.class, router::verifyRoutes);
    assertTrue(thrown.getMessage().contains("GetBucketLifecycle and GetBucketLifecycleConfiguration"),
        thrown.getMessage());
  }

  /**
   * {@code GetBucketAnalyticsConfiguration} and {@code ListBucketAnalyticsConfigurations} differ by the {@code id}
   * of the configuration, which conditions on the subresource alone don't tell apart.
   */
  @Test
  void verifyRoutesAcceptsRoutesThatAParameterTellsApart() {
    LocalS3Router ambiguous = new LocalS3Router();
    ambiguous.route("GetBucketAnalyticsConfiguration", route(HttpMethod.GET, ParamCondition.has("analytics"), null));
    ambiguous.route("ListBucketAnalyticsConfigurations", route(HttpMethod.GET, ParamCondition.has("analytics"), null));
    assertThrows(IllegalStateException.class, ambiguous::verifyRoutes);

    LocalS3Router router = new LocalS3Router();
    RouterHttpRequestHandler get = mock(RouterHttpRequestHandler.class, "get");
    RouterHttpRequestHandler list = mock(RouterHttpRequestHandler.class, "list");
    router.route("GetBucketAnalyticsConfiguration", Route.builder().method(HttpMethod.GET).path("/a")
        .paramMatcher(ParamCondition.has("analytics", "id")).handler(get).build());
    router.route("ListBucketAnalyticsConfigurations", Route.builder().method(HttpMethod.GET).path("/a")
        .paramMatcher(ParamCondition.has("analytics").andHasNot("id")).handler(list).build());
    assertDoesNotThrow(router::verifyRoutes);

    OperationHandler matchedGet =
        (OperationHandler) router.match(request(Map.of("analytics", List.of(""), "id", List.of("1")), Map.of()));
    assertSame(get, matchedGet.handler());
    assertEquals("GetBucketAnalyticsConfiguration", matchedGet.operation(), "The handler names its operation.");
    OperationHandler matchedList = (OperationHandler) router.match(request(Map.of("analytics", List.of("")), Map.of()));
    assertSame(list, matchedList.handler());
    assertEquals("ListBucketAnalyticsConfigurations", matchedList.operation());
  }

  @Test
  void verifyRoutesRejectsARouteThatAnotherOneShadows() {
    LocalS3Router router = new LocalS3Router();
    router.route("Broad", route(HttpMethod.GET, ParamCondition.has("a"), null));
    router.route("Narrow", route(HttpMethod.GET, ParamCondition.has("a"), HeaderCondition.hasNot("x-header")));

    IllegalStateException thrown = assertThrows(IllegalStateException.class, router::verifyRoutes);
    assertTrue(thrown.getMessage().contains("Broad of GET /a is shadowed by Narrow"), thrown.getMessage());
  }

  @Test
  void verifyRoutesRejectsConditionsThatCantBeChecked() {
    LocalS3Router router = new LocalS3Router();
    router.route("Declared", route(HttpMethod.GET, ParamCondition.has("a"), null));
    router.route("Coded", Route.builder().method(HttpMethod.GET).path("/a")
        .paramMatcher(params -> params.containsKey("b")).handler(mock(RouterHttpRequestHandler.class)).build());

    IllegalStateException thrown = assertThrows(IllegalStateException.class, router::verifyRoutes);
    assertTrue(thrown.getMessage().contains("Coded has a condition that can't be checked"), thrown.getMessage());
  }

  /**
   * A request that matches several routes equally, e.g. one that combines two subresources, is rejected, whichever
   * order the routes were registered in.
   */
  @Test
  void aRequestThatMatchesSeveralRoutesEquallyIsRejected() {
    for (boolean aclFirst : new boolean[] {true, false}) {
      LocalS3Router router = new LocalS3Router();
      Route acl = route(HttpMethod.GET, ParamCondition.has("acl"), null);
      Route tagging = route(HttpMethod.GET, ParamCondition.has("tagging"), null);
      if (aclFirst) {
        router.route("GetBucketAcl", acl).route("GetBucketTagging", tagging);
      } else {
        router.route("GetBucketTagging", tagging).route("GetBucketAcl", acl);
      }
      assertDoesNotThrow(router::verifyRoutes);
      assertSame(acl.getHandler(),
          ((OperationHandler) router.match(request(Map.of("acl", List.of("")), Map.of()))).handler());

      RouterHttpRequestHandler handler = router.match(request(Map.of("acl", List.of(""), "tagging", List.of("")), Map.of()));
      assertEquals(LocalS3Router.AMBIGUOUS_OPERATION, ((OperationHandler) handler).operation());
      LocalS3RequestException thrown = assertThrows(LocalS3RequestException.class,
          () -> handler.handle(null, null));
      assertEquals(S3ErrorCode.InvalidRequest, thrown.getS3ErrorCode());
      assertTrue(thrown.getMessage().contains("GetBucketAcl") && thrown.getMessage().contains("GetBucketTagging"),
          thrown.getMessage());
    }
  }

  @Test
  void conditionsMatchTheRequestsTheyDeclare() {
    ParamCondition listV2 = ParamCondition.equalTo("list-type", "2");
    assertTrue(listV2.test(Map.of("list-type", List.of("2"))));
    assertFalse(listV2.test(Map.of("list-type", List.of("1"))));
    assertFalse(listV2.test(Map.of("list-type", List.of())));
    assertFalse(listV2.test(Map.of()));
    assertThrows(IllegalArgumentException.class, () -> ParamCondition.has("id").andHasNot("id"));

    HeaderCondition copy = HeaderCondition.has("X-Amz-Copy-Source");
    assertTrue(copy.test(Map.of("x-amz-copy-source", "/b/k")));
    assertTrue(copy.test(Map.of("X-AMZ-COPY-SOURCE", "/b/k")), "Header names are compared ignoring case.");
    assertFalse(copy.test(Map.of()));
    assertTrue(HeaderCondition.hasNot("x-amz-object-attributes").test(Map.of()));
  }

  private static Route route(HttpMethod method, ParamCondition params, HeaderCondition headers) {
    Route.Builder builder = Route.builder().method(method).path("/a").handler(mock(RouterHttpRequestHandler.class));
    if (params != null) {
      builder.paramMatcher(params);
    }
    if (headers != null) {
      builder.headerMatcher(headers);
    }
    return builder.build();
  }

  private static RouterHttpRequest request(Map<String, List<String>> params, Map<String, String> headers) {
    return RouterHttpRequest.builder().method(HttpMethod.GET).path("/a")
        .params(new HashMap<>(params)).headers(new HashMap<>(headers)).build();
  }

}
