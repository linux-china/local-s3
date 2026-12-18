package com.robothy.s3.rest.handler;

import com.robothy.netty.http.RouterHttpRequest;
import com.robothy.s3.core.util.S3ObjectUtils;
import com.robothy.netty.http.RouterHttpRequestHandler;
import com.robothy.netty.http.RouterHttpResponse;
import com.robothy.s3.core.exception.LocalS3Exception;
import com.robothy.s3.core.exception.S3ErrorCode;
import com.robothy.s3.core.model.StoredBucketConfiguration;
import com.robothy.s3.core.model.internal.SystemMetadata;
import com.robothy.s3.core.model.request.GetObjectOptions;
import com.robothy.s3.core.service.BucketService;
import com.robothy.s3.core.service.ObjectService;
import com.robothy.s3.datatypes.WebsiteConfiguration;
import com.robothy.s3.rest.LocalS3Website;
import com.robothy.s3.rest.assertions.RequestAssertions;
import com.robothy.s3.rest.netty.ConnectionSchemes;
import com.robothy.s3.rest.service.ServiceFactory;
import com.robothy.s3.rest.utils.ResponseUtils;
import com.robothy.s3.rest.utils.XmlUtils;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Serves a bucket as a
 * <a href="https://docs.aws.amazon.com/AmazonS3/latest/userguide/WebsiteHosting.html">static website</a>: index and
 * error documents, directory redirects, routing rules and website redirect locations; see
 * {@code docs/semantics.md#static-website-hosting}.
 *
 * <p>Amazon S3 serves a website on an endpoint of its own; LocalS3 serves it on the port of its S3 API and tells the
 * requests apart by their credentials, so an unsigned (browser) request is a website request and a signed one keeps its
 * S3 semantics. The root of a bucket without an index document is answered by {@code ListObjects}, which is what an
 * unsigned listing of a public bucket asks for.
 */
class StaticWebsiteController implements RouterHttpRequestHandler {

  /**
   * The operation that the requests of the website are recorded as, see {@linkplain com.robothy.s3.rest.admin.LocalS3Admin}.
   */
  static final String OPERATION = "WebsiteGetObject";

  /**
   * The query parameters that make a request an operation of the S3 API rather than one of a website: the
   * subresources, e.g. {@code ?acl}, and the parameters of the listings, e.g. {@code ?prefix=}. A website URL may
   * carry query parameters of its own, e.g. {@code ?v=3} of a cache-busting link, which Amazon S3 ignores as well.
   */
  private static final Set<String> S3_OPERATION_PARAMETERS = Stream.concat(S3Subresources.NAMES.stream(), Stream.of(
      "partNumber", "versionId",
      // The parameters of ListObjects, ListObjectsV2 and ListObjectVersions, which address the bucket itself.
      "continuation-token", "delimiter", "encoding-type", "fetch-owner", "key-marker", "list-type", "marker",
      "max-keys", "prefix", "start-after")).collect(Collectors.toUnmodifiableSet());

  /**
   * The max number of parsed {@code WebsiteConfiguration}s kept, so that a service with many configured buckets
   * doesn't parse one per request, and one whose configurations keep changing doesn't grow a cache without end.
   */
  private static final int MAX_CACHED_CONFIGURATIONS = 64;

  private static final List<String> IGNORED_BY_ERROR_DOCUMENT = Stream.of(HttpHeaderNames.RANGE,
          HttpHeaderNames.IF_RANGE, HttpHeaderNames.IF_MATCH, HttpHeaderNames.IF_NONE_MATCH,
          HttpHeaderNames.IF_MODIFIED_SINCE, HttpHeaderNames.IF_UNMODIFIED_SINCE)
      .map(CharSequence::toString).toList();

  private final LocalS3Website settings;

  private final BucketService bucketService;

  private final ObjectService objectService;

  private final GetObjectController getObject;

  private final HeadObjectController headObject;

  /**
   * The parsed configurations by the document they were parsed from, so that a document that hasn't changed is parsed
   * once. Keyed by the document itself, so an entry can't be stale.
   */
  private final Map<String, WebsiteConfiguration> configurations = new ConcurrentHashMap<>();

  StaticWebsiteController(ServiceFactory serviceFactory, LocalS3Website settings) {
    this.settings = Objects.requireNonNull(settings, "settings");
    this.bucketService = serviceFactory.getInstance(BucketService.class);
    this.objectService = serviceFactory.getInstance(ObjectService.class);
    this.getObject = new GetObjectController(serviceFactory);
    this.headObject = new HeadObjectController(serviceFactory);
  }

  /*
   * What the router asks before it dispatches a request.
   */

  /**
   * Whether a request is answered although it carries no credentials, because the bucket it reads is public or the
   * service serves every bucket as a website, see {@linkplain LocalS3Website#allBuckets()}.
   *
   * <p>Only reading is anonymous, and only of an object: the root of a bucket is anonymous when it is a website
   * request, i.e. when an index document is served in place of the listing, so that a public bucket doesn't list its
   * objects to a request that isn't allowed to.
   *
   * @param request the request.
   * @param bucket the bucket it addresses.
   * @param key the object key it addresses; empty for the bucket itself.
   * @return {@code true} if the request is answered without a signature.
   */
  boolean servesAnonymously(RouterHttpRequest request, String bucket, String key) {
    return isEligible(request) && isAllowed(bucket, key) && (!key.isEmpty() || hasWebsiteSemantics(bucket, key));
  }

  /**
   * Whether a request is answered with the semantics of a website rather than by the S3 API.
   *
   * @param request the request.
   * @param bucket the bucket it addresses.
   * @param key the object key it addresses; empty for the bucket itself.
   * @return {@code true} if this controller answers the request.
   */
  boolean isWebsiteRequest(RouterHttpRequest request, String bucket, String key) {
    return isEligible(request) && isAllowed(bucket, key) && hasWebsiteSemantics(bucket, key);
  }

  /**
   * Whether a request could be one of a website at all: a read that carries no credentials and names no operation of
   * the S3 API. The bucket isn't consulted yet, so that the check that every request runs stays cheap.
   */
  private boolean isEligible(RouterHttpRequest request) {
    if (!settings.enabled()) {
      return false;
    }
    HttpMethod method = request.getMethod();
    if (!HttpMethod.GET.equals(method) && !HttpMethod.HEAD.equals(method)) {
      return false;
    }
    if (isSigned(request)) {
      return false;
    }
    return request.getParams().keySet().stream()
        .map(CharSequence::toString)
        .noneMatch(S3_OPERATION_PARAMETERS::contains);
  }

  /**
   * Whether a request carries AWS credentials, i.e. an {@code Authorization} header or the signature of a presigned
   * URL. Such a request belongs to an S3 client, and is verified and answered like every signed request.
   */
  private static boolean isSigned(RouterHttpRequest request) {
    return request.header(HttpHeaderNames.AUTHORIZATION.toString()).isPresent()
        || Objects.toString(request.getUri(), "").contains("X-Amz-Algorithm=");
  }

  /**
   * Whether the bucket lets an anonymous request read the key.
   */
  private boolean isAllowed(String bucket, String key) {
    if (settings.allBuckets()) {
      return bucketExists(bucket);
    }
    return bucketService.allowsAnonymousRead(bucket, key);
  }

  /**
   * Whether an anonymous request may read a key of a bucket that it was allowed into, i.e. one that
   * {@linkplain #isAllowed} accepted for the key of the request.
   */
  private boolean readsAnonymously(String bucket, String key) {
    return settings.allBuckets() || bucketService.allowsAnonymousRead(bucket, key);
  }

  /**
   * Whether the request is answered with the semantics of a website: the index document of a directory, the redirect
   * to a directory, the error document of a key that isn't there, and the content type of a file that was stored
   * without one. An object that exists is served by {@code GetObject} either way, so only the root of a bucket that
   * has neither a {@code WebsiteConfiguration} nor an index document is left to the S3 API.
   */
  private boolean hasWebsiteSemantics(String bucket, String key) {
    if (!key.isEmpty() || configuration(bucket).isPresent()) {
      return true;
    }
    // The root of a bucket that was never configured as a website is a ListObjects, which servesAnonymously leaves to
    // be signed, unless the bucket has an index document to serve instead; see
    // {@code docs/semantics.md#which-requests-are-served-as-a-website}.
    return objectExists(bucket, settings.indexDocument());
  }

  /*
   * Answering a request.
   */

  @Override
  public void handle(RouterHttpRequest request, RouterHttpResponse response) throws Exception {
    String bucket = RequestAssertions.assertBucketNameProvided(request);
    String key = request.parameter("key").orElse("");
    WebsiteConfiguration configuration = configuration(bucket).orElseGet(WebsiteConfiguration::new);

    // A configuration that redirects everything has no documents of its own; nothing of the bucket is read.
    WebsiteConfiguration.RedirectAllRequestsTo redirectAll = configuration.getRedirectAllRequestsTo();
    if (redirectAll != null && isNotBlank(redirectAll.getHostName())) {
      redirect(response, HttpResponseStatus.MOVED_PERMANENTLY,
          location(request, redirectAll.getProtocol(), redirectAll.getHostName(), key));
      return;
    }

    if (redirectByRule(request, response, configuration, key, null)) {
      return;
    }

    String indexDocument = configuration.indexDocumentSuffix().orElse(settings.indexDocument());
    // A request for a directory is answered with the index document of that directory.
    String target = key.isEmpty() || key.endsWith("/") ? key + indexDocument : key;
    // The key of the request was checked by the router; the object served in its place may be one that isn't public.
    if (readsAnonymously(bucket, target) && objectExists(bucket, target)) {
      // An object stored with a website redirect location redirects instead of serving its content, like the website
      // endpoint of Amazon S3 does.
      Optional<String> redirectLocation = websiteRedirectLocation(bucket, target);
      if (redirectLocation.isPresent()) {
        redirect(response, HttpResponseStatus.MOVED_PERMANENTLY, redirectLocation.get());
      } else {
        serve(request, response, target);
      }
      return;
    }

    // A key that names a directory is redirected to it with a trailing slash, so that the relative links of its
    // index document resolve under the directory rather than beside it.
    if (!key.isEmpty() && !key.endsWith("/") && readsAnonymously(bucket, key + "/")
        && hasObjectsUnder(bucket, key + "/")) {
      redirect(response, HttpResponseStatus.FOUND, encodePath(request.getPath()) + "/" + rawQuery(request));
      return;
    }

    notFound(request, response, bucket, key, configuration);
  }

  /**
   * Answer a key that the bucket doesn't hold: with the redirect of a routing rule that names the status, with the
   * error document of the bucket, or with a generic error page.
   */
  private void notFound(RouterHttpRequest request, RouterHttpResponse response, String bucket, String key,
                        WebsiteConfiguration configuration) throws Exception {
    HttpResponseStatus status = HttpResponseStatus.NOT_FOUND;
    if (redirectByRule(request, response, configuration, key, status)) {
      return;
    }

    String errorDocument = configuration.errorDocumentKey().orElse(settings.errorDocument());
    if (errorDocument != null && readsAnonymously(bucket, errorDocument) && objectExists(bucket, errorDocument)) {
      serve(withoutRangeAndPreconditions(request), response, errorDocument);
      // After the object is served: it is answered with the status of the failure, not with its own 200.
      response.status(status);
      return;
    }
    errorPage(request, response, status, S3ErrorCode.NoSuchKey.code(), S3ErrorCode.NoSuchKey.description(), key);
  }

  /**
   * The request without the headers that would read a range of the error document, or answer it with a {@code 304} or
   * a {@code 412}: they validate the page that wasn't found, not the error document, and a status of its own would be
   * replaced by the {@code 404} afterwards.
   */
  private static RouterHttpRequest withoutRangeAndPreconditions(RouterHttpRequest request) {
    Map<String, String> headers = new HashMap<>(request.getHeaders());
    IGNORED_BY_ERROR_DOCUMENT.forEach(headers::remove);
    return RouterHttpRequest.builder()
        .headers(headers)
        .params(request.getParams())
        .pathVariables(request.getPathVariables())
        .path(request.getPath())
        .uri(request.getUri())
        .method(request.getMethod())
        .body(request.getBody())
        .httpVersion(request.getHttpVersion())
        .build();
  }

  /**
   * Serve an object of the bucket, through the controller that answers {@code GetObject} so that the content, the
   * entity tag, the ranges and the conditional requests are the ones of the S3 API. Only the content type may
   * differ, see {@linkplain WebsiteContentTypes}.
   */
  private void serve(RouterHttpRequest request, RouterHttpResponse response, String key) throws Exception {
    request.putParameter("key", List.of(key));
    if (HttpMethod.HEAD.equals(request.getMethod())) {
      headObject.handle(request, response);
    } else {
      getObject.handle(request, response);
    }
    applyGuessedContentType(response, key);
  }

  /**
   * Give an object that was stored without a content type the one of its extension, so that a browser renders a page
   * instead of downloading it. An object that names its own content type keeps it.
   */
  private static void applyGuessedContentType(RouterHttpResponse response, String key) {
    String contentType = response.getHeaders().get(HttpHeaderNames.CONTENT_TYPE.toString());
    if (contentType == null || contentType.startsWith("binary/octet-stream")) {
      WebsiteContentTypes.of(key).ifPresent(
          guessed -> response.putHeader(HttpHeaderNames.CONTENT_TYPE.toString(), guessed));
    }
  }

  /*
   * Redirects.
   */

  /**
   * Answer a request with the redirect of the first routing rule that matches it, if one does.
   *
   * @param status the status that the request would be answered with, which a rule may name in its condition;
   *     {@code null} while the request hasn't failed, where only the rules that name a key prefix alone apply.
   * @return {@code true} if the request was answered with a redirect.
   */
  private boolean redirectByRule(RouterHttpRequest request, RouterHttpResponse response, WebsiteConfiguration configuration,
                                 String key, HttpResponseStatus status) {
    for (WebsiteConfiguration.RoutingRule rule : configuration.rules()) {
      WebsiteConfiguration.Redirect redirect = rule.getRedirect();
      if (redirect == null || !matches(rule.getCondition(), key, status)) {
        continue;
      }
      String prefix = rule.getCondition() == null ? null : rule.getCondition().getKeyPrefixEquals();
      redirect(response, redirectStatus(redirect),
          location(request, redirect.getProtocol(), redirect.getHostName(), redirectedKey(redirect, key, prefix)));
      return true;
    }
    return false;
  }

  /**
   * Whether the condition of a routing rule matches the request. A rule without a condition matches every request that
   * hasn't failed; a rule whose condition names a status only matches a request that failed with it.
   */
  private static boolean matches(WebsiteConfiguration.Condition condition, String key, HttpResponseStatus status) {
    if (condition == null) {
      return status == null;
    }
    String errorCode = condition.getHttpErrorCodeReturnedEquals();
    if (isNotBlank(errorCode)) {
      if (status == null || !errorCode.trim().equals(String.valueOf(status.code()))) {
        return false;
      }
    } else if (status != null) {
      // A rule on the key prefix alone was applied before the request was answered.
      return false;
    }
    String prefix = condition.getKeyPrefixEquals();
    return !isNotBlank(prefix) || key.startsWith(prefix);
  }

  /**
   * The key that a redirect sends the client to: the one it names, the one of the request with its matched prefix
   * replaced, or the one of the request.
   */
  private static String redirectedKey(WebsiteConfiguration.Redirect redirect, String key, String matchedPrefix) {
    if (isNotBlank(redirect.getReplaceKeyWith())) {
      return redirect.getReplaceKeyWith();
    }
    String replacement = redirect.getReplaceKeyPrefixWith();
    // A condition without a key prefix matches the empty one, so the replacement is prepended to the key, as AWS does.
    String prefix = isNotBlank(matchedPrefix) ? matchedPrefix : "";
    if (replacement != null && key.startsWith(prefix)) {
      return replacement + key.substring(prefix.length());
    }
    return key;
  }

  private static HttpResponseStatus redirectStatus(WebsiteConfiguration.Redirect redirect) {
    String code = redirect.getHttpRedirectCode();
    if (isNotBlank(code)) {
      try {
        int status = Integer.parseInt(code.trim());
        // Checked here rather than at PutBucketWebsite, which stores the configuration as is; anything else than a
        // 3xx, e.g. a negative number that HttpResponseStatus.valueOf rejects, would otherwise fail the request.
        if (status >= 300 && status < 400) {
          return HttpResponseStatus.valueOf(status);
        }
      } catch (NumberFormatException _) {
        // Same as an out-of-range status: the default one is answered instead.
      }
    }
    return HttpResponseStatus.MOVED_PERMANENTLY;
  }

  /**
   * The {@code Location} of a redirect that names a host: the parts a redirect leaves out are the ones of the request.
   */
  private String location(RouterHttpRequest request, String protocol, String hostName, String key) {
    String scheme = isNotBlank(protocol) ? protocol.trim()
        : ConnectionSchemes.of(request).orElse(ConnectionSchemes.HTTP);
    if (isNotBlank(hostName)) {
      return scheme + "://" + hostName.trim() + "/" + encodePath(key);
    }
    String host = Objects.toString(request.getHeaders().get(HttpHeaderNames.HOST.toString()), "");
    return scheme + "://" + host + bucketSegment(request) + "/" + encodePath(key);
  }

  /**
   * The {@code /<bucket>} segment of a path-style request, which a redirect on its own host has to keep so as not to
   * land on another bucket; empty for a virtual-hosted request. The router takes the key of a virtual-hosted request
   * as its whole path, so only that request has a path of {@code "/" + key}.
   */
  private static String bucketSegment(RouterHttpRequest request) {
    String path = Objects.toString(request.getPath(), "");
    String key = request.parameter("key").orElse("");
    if (path.equals("/" + key) || path.isEmpty()) {
      return "";
    }
    return "/" + encodePath(request.parameter("bucket").orElse(""));
  }

  private static void redirect(RouterHttpResponse response, HttpResponseStatus status, String location) {
    ResponseUtils.addCommonHeaders(response)
        .status(status)
        .putHeader(HttpHeaderNames.LOCATION.toString(), location)
        .putHeader(HttpHeaderNames.CONTENT_LENGTH.toString(), 0);
  }

  /**
   * Percent-encode the segments of a key, which the path of a request arrives decoded in, so that a key with a space
   * or a {@code ?} in it is redirected to correctly.
   */
  private static String encodePath(String key) {
    return S3ObjectUtils.urlEncode(key, true);
  }

  /**
   * The query of the request as it was sent, with its {@code ?}; empty if it has none. The raw one is kept rather than
   * re-encoding the decoded parameters, which would change how the page reads them.
   */
  private static String rawQuery(RouterHttpRequest request) {
    String uri = Objects.toString(request.getUri(), "");
    int start = uri.indexOf('?');
    if (start < 0) {
      return "";
    }
    int end = uri.indexOf('#', start);
    String query = end < 0 ? uri.substring(start) : uri.substring(start, end);
    return query.length() > 1 ? query : "";
  }

  /*
   * The error page of a website that has no error document.
   */

  /**
   * Answer with the generic error page of the website endpoint, which names what failed like the Amazon S3 one does.
   */
  private static void errorPage(RouterHttpRequest request, RouterHttpResponse response, HttpResponseStatus status, String code,
                                String message, String key) {
    String title = status.code() + " " + status.reasonPhrase();
    String page = "<!DOCTYPE html>\n<html>\n<head><title>" + title + "</title>"
        + "<meta charset=\"utf-8\"/></head>\n<body>\n<h1>" + title + "</h1>\n<ul>\n"
        + "<li>Code: " + escape(code) + "</li>\n"
        + "<li>Message: " + escape(message) + "</li>\n"
        + (key.isEmpty() ? "" : "<li>Key: " + escape(key) + "</li>\n")
        + "</ul>\n</body>\n</html>\n";
    byte[] body = page.getBytes(StandardCharsets.UTF_8);
    ResponseUtils.addCommonHeaders(response)
        .status(status)
        .putHeader(HttpHeaderNames.CONTENT_TYPE.toString(), "text/html; charset=utf-8")
        .putHeader(HttpHeaderNames.CONTENT_LENGTH.toString(), body.length);
    // A response to a HEAD request carries the headers of the page without the page itself.
    if (!HttpMethod.HEAD.equals(request.getMethod())) {
      response.write(body);
    }
  }

  /**
   * Escape the characters that would otherwise be read as markup, so that a key of a request can't put anything into
   * the error page.
   */
  private static String escape(String text) {
    return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;").replace("'", "&#39;");
  }

  /*
   * The bucket.
   */

  /**
   * The {@code WebsiteConfiguration} of a bucket.
   *
   * @return the configuration; empty if the bucket has none, or doesn't exist.
   */
  private Optional<WebsiteConfiguration> configuration(String bucket) {
    Optional<String> document = findWebsiteConfiguration(bucket);
    if (document.isEmpty()) {
      return Optional.empty();
    }
    WebsiteConfiguration cached = configurations.get(document.get());
    if (cached != null) {
      return Optional.of(cached);
    }
    WebsiteConfiguration parsed;
    try {
      parsed = XmlUtils.fromXml(document.get(), WebsiteConfiguration.class);
    } catch (RuntimeException _) {
      // A document that was stored without being checked beyond its root element. The bucket is served with the
      // defaults rather than failing every request of it.
      parsed = new WebsiteConfiguration();
    }
    if (configurations.size() >= MAX_CACHED_CONFIGURATIONS) {
      configurations.clear();
    }
    configurations.put(document.get(), parsed);
    return Optional.of(parsed);
  }

  private Optional<String> findWebsiteConfiguration(String bucket) {
    try {
      return bucketService.findBucketConfiguration(bucket, StoredBucketConfiguration.WEBSITE);
    } catch (LocalS3Exception _) {
      return Optional.empty();
    }
  }

  private boolean bucketExists(String bucket) {
    try {
      bucketService.getBucket(bucket);
      return true;
    } catch (LocalS3Exception _) {
      return false;
    }
  }

  /**
   * Whether a bucket holds an object under a key, i.e. whether the website has something to serve for it.
   */
  private boolean objectExists(String bucket, String key) {
    if (key.isEmpty()) {
      return false;
    }
    try {
      return !objectService.headObject(bucket, key, GetObjectOptions.builder().build()).isDeleteMarker();
    } catch (LocalS3Exception _) {
      return false;
    }
  }

  /**
   * The {@code x-amz-website-redirect-location} that an object was stored with.
   *
   * @return the location; empty if the object has none, or doesn't exist.
   */
  private Optional<String> websiteRedirectLocation(String bucket, String key) {
    try {
      SystemMetadata systemMetadata =
          objectService.headObject(bucket, key, GetObjectOptions.builder().build()).getSystemMetadata();
      return Optional.ofNullable(systemMetadata).map(SystemMetadata::getWebsiteRedirectLocation);
    } catch (LocalS3Exception _) {
      return Optional.empty();
    }
  }

  /**
   * Whether a bucket holds any object under a prefix, i.e. whether the key that the prefix was built from names a
   * directory.
   */
  private boolean hasObjectsUnder(String bucket, String prefix) {
    try {
      return objectService.listObjectsV2(bucket, null, "/", null, false, 1, prefix, null).getKeyCount() > 0;
    } catch (LocalS3Exception _) {
      return false;
    }
  }

  private static boolean isNotBlank(String value) {
    return value != null && !value.isBlank();
  }

}
