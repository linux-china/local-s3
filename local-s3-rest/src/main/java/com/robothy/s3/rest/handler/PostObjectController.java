package com.robothy.s3.rest.handler;

import com.robothy.netty.http.RouterHttpRequest;
import com.robothy.s3.core.util.S3ObjectUtils;
import com.robothy.netty.http.RouterHttpRequestHandler;
import com.robothy.netty.http.RouterHttpResponse;
import com.robothy.s3.core.exception.LocalS3InvalidArgumentException;
import com.robothy.s3.core.exception.LocalS3RequestException;
import com.robothy.s3.core.exception.S3ErrorCode;
import com.robothy.s3.core.model.answers.PutObjectAns;
import com.robothy.s3.core.model.internal.CustomerEncryption;
import com.robothy.s3.core.model.request.PutObjectOptions;
import com.robothy.s3.core.service.ObjectService;
import com.robothy.s3.datatypes.Tagging;
import com.robothy.s3.datatypes.response.PostResponse;
import com.robothy.s3.rest.LocalS3Config;
import com.robothy.s3.rest.assertions.RequestAssertions;
import com.robothy.s3.rest.constants.AmzHeaderNames;
import com.robothy.s3.rest.netty.ConnectionSchemes;
import com.robothy.s3.rest.service.ServiceFactory;
import com.robothy.s3.rest.utils.CustomerEncryptionHeaders;
import com.robothy.s3.rest.utils.HeaderValues;
import com.robothy.s3.rest.utils.MultipartFormData;
import com.robothy.s3.rest.utils.ResponseUtils;
import com.robothy.s3.rest.utils.ServerSideEncryptionHeaders;
import com.robothy.s3.rest.utils.SystemMetadataHeaders;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufInputStream;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpResponseStatus;
import java.net.URI;
import java.net.URISyntaxException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.regex.Pattern;
import tools.jackson.core.JacksonException;
import tools.jackson.dataformat.xml.XmlMapper;

/**
 * See {@code docs/semantics.md#browser-form-uploads-post-object}. A form that carries a policy has it checked even if
 * the service doesn't require signatures, so a form can be debugged against such a service.
 */
class PostObjectController implements RouterHttpRequestHandler {

  static final String OPERATION = "PostObject";

  private static final String FILENAME_VARIABLE = "${filename}";

  // A token (RFC 9110, section 5.6.2).
  private static final Pattern HEADER_NAME = Pattern.compile("[!#$%&'*+.^_`|~0-9A-Za-z-]+");

  private final ObjectService objectService;

  private final XmlMapper xmlMapper;

  private final AwsSignatureV4Verifier signatureVerifier;

  private final Clock clock;

  // A port that answers both HTTP and HTTPS is told by the request, see ConnectionSchemes.
  private final String defaultScheme;

  PostObjectController(ServiceFactory serviceFactory, AwsSignatureV4Verifier signatureVerifier) {
    this(serviceFactory, signatureVerifier, Clock.systemUTC());
  }

  PostObjectController(ServiceFactory serviceFactory, AwsSignatureV4Verifier signatureVerifier, Clock clock) {
    this.objectService = serviceFactory.getInstance(ObjectService.class);
    this.xmlMapper = serviceFactory.getInstance(XmlMapper.class);
    this.signatureVerifier = signatureVerifier;
    this.clock = Objects.requireNonNull(clock);
    this.defaultScheme = serviceFactory.containsInstance(LocalS3Config.class)
        && serviceFactory.getInstance(LocalS3Config.class).tlsEnabled()
        ? ConnectionSchemes.HTTPS : ConnectionSchemes.HTTP;
  }

  @Override
  public void handle(RouterHttpRequest request, RouterHttpResponse response) throws Exception {
    String bucketName = RequestAssertions.assertBucketNameProvided(request);
    MultipartFormData form = MultipartFormData.parse(request.header(HttpHeaderNames.CONTENT_TYPE).orElse(null),
        request.getBody());
    ByteBuf file = form.file().content();

    Optional<String> policy = form.field("policy").filter(value -> !value.isBlank());
    if (signatureVerifier != null) {
      if (policy.isEmpty()) {
        throw new LocalS3RequestException(S3ErrorCode.AccessDenied,
            "Bucket POST must contain a field named 'policy' and its signature.");
      }
      AwsSignatureV4Verifier.VerificationResult result = signatureVerifier.verifyPostPolicy(policy.get(), form::field);
      if (!result.authenticated()) {
        throw new LocalS3RequestException(result.errorCode(), result.message());
      }
    }
    // The key with ${filename} replaced by the name of the file, which is also what the policy is checked against,
    // like Amazon S3 does.
    Optional<String> formKey = form.field("key")
        .map(value -> value.replace(FILENAME_VARIABLE, form.file().filename()));
    if (policy.isPresent()) {
      List<String> fieldNames = new ArrayList<>();
      form.fields().forEach(field -> fieldNames.add(field.name()));
      PostPolicy.parse(policy.get()).check(clock.instant(), bucketName, fieldNames,
          name -> "key".equalsIgnoreCase(name) ? formKey : form.field(name), file.readableBytes());
    }

    String key = formKey
        .filter(value -> !value.isEmpty())
        .orElseThrow(() -> new LocalS3InvalidArgumentException("key", "",
            "Bucket POST must contain a field named 'key'.  If it is specified, please check the order of the "
                + "fields."));

    Function<String, String> values =
        name -> HeaderValues.requireNoControlCharacter(name, form.field(name).orElse(null));
    CustomerEncryption customerEncryption = CustomerEncryptionHeaders.fromValues(values);
    PutObjectOptions options = PutObjectOptions.builder()
        .operation(OPERATION)
        .contentType(values.apply("Content-Type"))
        .systemMetadata(SystemMetadataHeaders.fromValues(values))
        .size(file.readableBytes())
        .content(new ByteBufInputStream(file.duplicate()))
        .tagging(tagging(form))
        .userMetadata(userMetadata(form))
        .customerEncryption(customerEncryption)
        .serverSideEncryption(ServerSideEncryptionHeaders.fromValues(values, customerEncryption))
        .build();
    PutObjectAns ans = objectService.putObject(bucketName, key, options);

    String etag = ResponseUtils.quoteEtag(ans.getEtag());
    ResponseUtils.addCommonHeaders(response);
    ResponseUtils.putWrittenVersionId(response, ans.getVersionId());
    ResponseUtils.addETag(response, ans.getEtag());
    CustomerEncryptionHeaders.addHeaders(response, customerEncryption);
    ServerSideEncryptionHeaders.addHeaders(response, ans.getServerSideEncryption(), true);
    Optional<URI> redirect = form.field("success_action_redirect").or(() -> form.field("redirect"))
        .flatMap(PostObjectController::redirectUri);
    if (redirect.isPresent()) {
      response.status(HttpResponseStatus.SEE_OTHER)
          .putHeader(HttpHeaderNames.LOCATION.toString(), redirectLocation(redirect.get(), bucketName, key, etag));
      return;
    }

    String location = objectLocation(request, bucketName, key);
    response.putHeader(HttpHeaderNames.LOCATION.toString(), location);

    switch (form.field("success_action_status").orElse("")) {
      case "200" -> response.status(HttpResponseStatus.OK);
      case "201" -> response.status(HttpResponseStatus.CREATED)
          .putHeader(HttpHeaderNames.CONTENT_TYPE.toString(), HttpHeaderValues.APPLICATION_XML)
          .write(xmlMapper.writeValueAsString(new PostResponse(location, bucketName, key, etag)));
      default -> response.status(HttpResponseStatus.NO_CONTENT);
    }
  }

  private String[][] tagging(MultipartFormData form) {
    Optional<String> tagging = form.field("tagging").filter(value -> !value.isBlank());
    if (tagging.isEmpty()) {
      return null;
    }
    try {
      return RequestAssertions.assertTagSetProvided(xmlMapper.readValue(tagging.get(), Tagging.class)).toArrays();
    } catch (JacksonException _) {
      throw new LocalS3RequestException(S3ErrorCode.MalformedXML);
    }
  }

  private static Map<String, String> userMetadata(MultipartFormData form) {
    Map<String, String> userMetadata = new HashMap<>();
    form.fields().forEach(field -> {
      String name = field.name().toLowerCase(Locale.ROOT);
      if (name.startsWith(AmzHeaderNames.X_AMZ_META_PREFIX)) {
        String metadataName = RequestAssertions.assertUserMetadataHeaderIsValid(name);
        if (!HEADER_NAME.matcher(name).matches()) {
          throw new LocalS3InvalidArgumentException(AmzHeaderNames.X_AMZ_META_PREFIX, null,
              "The name of a field of user-defined metadata has a character that the name of a header can't have.");
        }
        userMetadata.put(metadataName, HeaderValues.requireNoControlCharacter(name, field.value()));
      }
    });
    return userMetadata;
  }

  private String objectLocation(RouterHttpRequest request, String bucketName, String key) {
    String path = request.getPath() == null ? "/" : request.getPath();
    boolean bucketInPath = !path.replace("/", "").isEmpty();
    return ResponseUtils.objectUrl(request, defaultScheme, bucketName, key, bucketInPath);
  }

  private static Optional<URI> redirectUri(String value) {
    try {
      URI uri = new URI(value.trim());
      return uri.isAbsolute() && uri.getHost() != null ? Optional.of(uri) : Optional.empty();
    } catch (URISyntaxException _) {
      return Optional.empty();
    }
  }

  private static String redirectLocation(URI redirect, String bucketName, String key, String etag) {
    String value = redirect.toString();
    int fragment = value.indexOf('#');
    String base = fragment < 0 ? value : value.substring(0, fragment);
    String query = "bucket=" + encodeQuery(bucketName) + "&key=" + encodeQuery(key) + "&etag=" + encodeQuery(etag);
    return base + (redirect.getRawQuery() == null ? "?" : "&") + query + (fragment < 0 ? "" : value.substring(fragment));
  }

  private static String encodeQuery(String value) {
    return S3ObjectUtils.urlEncode(value, false);
  }

}
