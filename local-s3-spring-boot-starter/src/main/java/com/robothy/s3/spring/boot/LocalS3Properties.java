package com.robothy.s3.spring.boot;

import com.robothy.s3.core.storage.PersistencePolicy;
import com.robothy.s3.rest.LocalS3Config;
import com.robothy.s3.rest.LocalS3Cors;
import com.robothy.s3.rest.LocalS3Features;
import com.robothy.s3.rest.LocalS3IcebergCatalog;
import com.robothy.s3.rest.LocalS3Website;
import com.robothy.s3.rest.bootstrap.LocalS3Mode;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.unit.DataSize;

/**
 * The configuration of the LocalS3 service that a Spring Boot application embeds, under {@code local-s3.*}. Each
 * property maps to the option of {@linkplain com.robothy.s3.rest.LocalS3Builder} of the same name; the defaults are the
 * ones of an embedded service. A {@linkplain LocalS3BuilderCustomizer} sets the options that aren't properties.
 */
@ConfigurationProperties("local-s3")
public class LocalS3Properties {

  /**
   * Whether to embed a LocalS3 service in the application.
   */
  private boolean enabled = true;

  /**
   * Host or IP address that LocalS3 listens on; {@code 0.0.0.0} for every interface.
   */
  private String bindHost = "127.0.0.1";

  /**
   * Port that LocalS3 listens on; {@code 0} or {@code -1} for a random free port. Unless it is set, the service of a
   * {@code @SpringBootTest} listens on a random free port rather than on the default one, so that the contexts that the
   * test context framework caches side by side don't compete for it; {@code ${local.s3.endpoint}} names it.
   */
  private int port = 29090;

  /**
   * Whether the data is kept in memory or persisted to the data path.
   */
  private LocalS3Mode mode = LocalS3Mode.IN_MEMORY;

  /**
   * Data directory in {@code PERSISTENCE} mode, or the initial data of an {@code IN_MEMORY} service.
   */
  private String dataPath;

  /**
   * When the changes of a {@code PERSISTENCE} service reach the disk. {@code FAST}, the default of an embedded service,
   * commits them in the background, at most a second after a change, and on shutdown: a killed application loses the
   * changes of the last second, in exchange for far fewer writes. {@code DURABLE} commits every change, so that a killed
   * application loses nothing, which is the default of a standalone service.
   */
  private PersistencePolicy persistencePolicy = PersistencePolicy.FAST;

  /**
   * Buckets to create when LocalS3 starts.
   */
  private List<String> buckets = new ArrayList<>();

  /**
   * Buckets to create with versioning enabled when LocalS3 starts, e.g. to match production buckets that have
   * versioning enabled.
   */
  private List<String> versionedBuckets = new ArrayList<>();

  /**
   * Whether the initial data of an {@code IN_MEMORY} service is cached across services of the JVM.
   */
  private boolean initialDataCacheEnabled = true;

  /**
   * Whether the object of a completed multipart upload gets the entity tag of Amazon S3, with a -parts suffix.
   */
  private boolean compositeMultipartEtags = true;

  /**
   * Whether PutObject and UploadPart store a body sent with Transfer-Encoding: chunked and no Content-Length, which
   * Amazon S3 answers with 411 MissingContentLength.
   */
  private boolean acceptChunkedUploads = true;

  /**
   * With credentials, how far the time of a signed request may be from the clock of the service before it is answered
   * with 403 RequestTimeTooSkewed, e.g. 1h; 0 turns the time check off.
   */
  private Duration allowedClockSkew = LocalS3Config.DEFAULT_ALLOWED_CLOCK_SKEW;

  /**
   * Base domains of virtual-hosted-style requests besides the default ones, e.g. {@code s3.local}.
   */
  private List<String> virtualHostDomains = new ArrayList<>();

  private final InMemory inMemory = new InMemory();

  private final Lifecycle lifecycle = new Lifecycle();

  private final Credentials credentials = new Credentials();

  private final Threads threads = new Threads();

  private final Requests requests = new Requests();

  private final Seed seed = new Seed();

  private final Clients clients = new Clients();

  private final Events events = new Events();

  private final IcebergCatalog icebergCatalog = new IcebergCatalog();

  private final Website website = new Website();

  private final Features features = new Features();

  private final Cors cors = new Cors();

  private final Devtools devtools = new Devtools();

  public boolean isEnabled() {
    return enabled;
  }

  public void setEnabled(boolean enabled) {
    this.enabled = enabled;
  }

  public String getBindHost() {
    return bindHost;
  }

  public void setBindHost(String bindHost) {
    this.bindHost = bindHost;
  }

  public int getPort() {
    return port;
  }

  public void setPort(int port) {
    this.port = port;
  }

  public LocalS3Mode getMode() {
    return mode;
  }

  public void setMode(LocalS3Mode mode) {
    this.mode = mode;
  }

  public String getDataPath() {
    return dataPath;
  }

  public void setDataPath(String dataPath) {
    this.dataPath = dataPath;
  }

  public PersistencePolicy getPersistencePolicy() {
    return persistencePolicy;
  }

  public void setPersistencePolicy(PersistencePolicy persistencePolicy) {
    this.persistencePolicy = persistencePolicy;
  }

  public List<String> getBuckets() {
    return buckets;
  }

  public void setBuckets(List<String> buckets) {
    this.buckets = buckets;
  }

  public List<String> getVersionedBuckets() {
    return versionedBuckets;
  }

  public void setVersionedBuckets(List<String> versionedBuckets) {
    this.versionedBuckets = versionedBuckets;
  }

  public boolean isInitialDataCacheEnabled() {
    return initialDataCacheEnabled;
  }

  public void setInitialDataCacheEnabled(boolean initialDataCacheEnabled) {
    this.initialDataCacheEnabled = initialDataCacheEnabled;
  }

  public IcebergCatalog getIcebergCatalog() {
    return icebergCatalog;
  }

  public Website getWebsite() {
    return website;
  }

  public Features getFeatures() {
    return features;
  }

  public Cors getCors() {
    return cors;
  }

  public boolean isCompositeMultipartEtags() {
    return compositeMultipartEtags;
  }

  public void setCompositeMultipartEtags(boolean compositeMultipartEtags) {
    this.compositeMultipartEtags = compositeMultipartEtags;
  }

  public boolean isAcceptChunkedUploads() {
    return acceptChunkedUploads;
  }

  public void setAcceptChunkedUploads(boolean acceptChunkedUploads) {
    this.acceptChunkedUploads = acceptChunkedUploads;
  }

  public Duration getAllowedClockSkew() {
    return allowedClockSkew;
  }

  public void setAllowedClockSkew(Duration allowedClockSkew) {
    this.allowedClockSkew = allowedClockSkew;
  }

  public List<String> getVirtualHostDomains() {
    return virtualHostDomains;
  }

  public void setVirtualHostDomains(List<String> virtualHostDomains) {
    this.virtualHostDomains = virtualHostDomains;
  }

  public InMemory getInMemory() {
    return inMemory;
  }

  public Lifecycle getLifecycle() {
    return lifecycle;
  }

  public Credentials getCredentials() {
    return credentials;
  }

  public Threads getThreads() {
    return threads;
  }

  public Requests getRequests() {
    return requests;
  }

  public Seed getSeed() {
    return seed;
  }

  public Clients getClients() {
    return clients;
  }

  public Events getEvents() {
    return events;
  }

  public Devtools getDevtools() {
    return devtools;
  }

  /**
   * The restarts of Spring Boot DevTools, which close the application context and create a new one in the same JVM.
   */
  public static class Devtools {

    /**
     * Whether an IN_MEMORY service keeps its data across the restarts of DevTools: the service of the new context takes
     * over the buckets and objects of the closed one, if its mode, data path and in-memory limit are the same.
     */
    private boolean keepData = true;

    public boolean isKeepData() {
      return keepData;
    }

    public void setKeepData(boolean keepData) {
      this.keepData = keepData;
    }

  }

  /**
   * The heap that an {@code IN_MEMORY} service takes.
   */
  public static class InMemory {

    /**
     * Max size of the content, i.e. the objects and parts, that an IN_MEMORY service stores in the heap; storing more
     * is answered with 507 InsufficientStorage. Defaults to a quarter of the max heap, which the service shares with the
     * application; set a limit the application can spare, or use PERSISTENCE mode for large files.
     */
    private DataSize maxSize;

    public DataSize getMaxSize() {
      return maxSize;
    }

    public void setMaxSize(DataSize maxSize) {
      this.maxSize = maxSize;
    }

  }

  /**
   * When the service applies the lifecycle configurations of its buckets by itself.
   */
  public static class Lifecycle {

    /**
     * How often the service applies the lifecycle configurations of its buckets, once it has started, e.g. 1h, so that
     * what the rules expire doesn't pile up in a service that runs for a long time. Never if unset or 0, so that
     * nothing expires while a test runs.
     */
    private Duration interval;

    public Duration getInterval() {
      return interval;
    }

    public void setInterval(Duration interval) {
      this.interval = interval;
    }

  }

  /**
   * The static key pair that requests must be signed with; unsigned requests are accepted if it isn't set.
   */
  public static class Credentials {

    /**
     * Access key ID that requests must be signed with. Set together with the secret access key.
     */
    private String accessKeyId;

    /**
     * Secret access key that requests must be signed with. Set together with the access key ID.
     */
    private String secretAccessKey;

    public String getAccessKeyId() {
      return accessKeyId;
    }

    public void setAccessKeyId(String accessKeyId) {
      this.accessKeyId = accessKeyId;
    }

    public String getSecretAccessKey() {
      return secretAccessKey;
    }

    public void setSecretAccessKey(String secretAccessKey) {
      this.secretAccessKey = secretAccessKey;
    }

  }

  /**
   * The threads that serve the requests.
   */
  public static class Threads {

    /**
     * Whether every request is handled on a virtual thread of its own, rather than on a pool of platform threads.
     */
    private boolean virtual = true;

    /**
     * Whether the threads that serve the requests are daemon threads.
     */
    private boolean daemon = true;

    /**
     * Number of threads that accept connections.
     */
    private int nettyParentEventGroup = LocalS3Config.DEFAULT_NETTY_PARENT_EVENT_GROUP_THREAD_NUM;

    /**
     * Number of threads that read and write the connections.
     */
    private int nettyChildEventGroup = LocalS3Config.DEFAULT_NETTY_CHILD_EVENT_GROUP_THREAD_NUM;

    /**
     * Number of platform threads that handle the requests when virtual threads are disabled.
     */
    private int executor = LocalS3Config.DEFAULT_S3_EXECUTOR_THREAD_NUM;

    public boolean isVirtual() {
      return virtual;
    }

    public void setVirtual(boolean virtual) {
      this.virtual = virtual;
    }

    public boolean isDaemon() {
      return daemon;
    }

    public void setDaemon(boolean daemon) {
      this.daemon = daemon;
    }

    public int getNettyParentEventGroup() {
      return nettyParentEventGroup;
    }

    public void setNettyParentEventGroup(int nettyParentEventGroup) {
      this.nettyParentEventGroup = nettyParentEventGroup;
    }

    public int getNettyChildEventGroup() {
      return nettyChildEventGroup;
    }

    public void setNettyChildEventGroup(int nettyChildEventGroup) {
      this.nettyChildEventGroup = nettyChildEventGroup;
    }

    public int getExecutor() {
      return executor;
    }

    public void setExecutor(int executor) {
      this.executor = executor;
    }

  }

  /**
   * The limits of the requests and their connections.
   */
  public static class Requests {

    /**
     * Max size of a request body, at most 2GB - 1 byte.
     */
    private DataSize maxBodySize = DataSize.ofBytes(LocalS3Config.DEFAULT_MAX_REQUEST_BODY_SIZE);

    /**
     * Size above which a request body is buffered in a temporary file instead of the heap. In {@code IN_MEMORY} mode
     * the large body of an upload is received into the budget of the in-memory storage instead, which takes it over.
     */
    private DataSize bodyFileThreshold = DataSize.ofBytes(LocalS3Config.DEFAULT_REQUEST_BODY_FILE_THRESHOLD);

    /**
     * Max size of the header section of a request, and max length of its request line.
     */
    private DataSize maxHeaderSize = DataSize.ofBytes(LocalS3Config.DEFAULT_MAX_REQUEST_HEADER_SIZE);

    /**
     * Time after which a connection without reads or writes is closed, also in the middle of a request body, but not
     * while a request is handled; {@code 0} never closes it.
     */
    private Duration idleConnectionTimeout = Duration.ofSeconds(LocalS3Config.DEFAULT_IDLE_CONNECTION_TIMEOUT_SECONDS);

    public DataSize getMaxBodySize() {
      return maxBodySize;
    }

    public void setMaxBodySize(DataSize maxBodySize) {
      this.maxBodySize = maxBodySize;
    }

    public DataSize getBodyFileThreshold() {
      return bodyFileThreshold;
    }

    public void setBodyFileThreshold(DataSize bodyFileThreshold) {
      this.bodyFileThreshold = bodyFileThreshold;
    }

    public DataSize getMaxHeaderSize() {
      return maxHeaderSize;
    }

    public void setMaxHeaderSize(DataSize maxHeaderSize) {
      this.maxHeaderSize = maxHeaderSize;
    }

    public Duration getIdleConnectionTimeout() {
      return idleConnectionTimeout;
    }

    public void setIdleConnectionTimeout(Duration idleConnectionTimeout) {
      this.idleConnectionTimeout = idleConnectionTimeout;
    }

  }

  /**
   * The objects that the service starts with, besides the empty {@linkplain LocalS3Properties#getBuckets() buckets}.
   */
  public static class Seed {

    /**
     * Whether to seed the service, if a classpath location is set.
     */
    private boolean enabled = true;

    /**
     * Classpath location of a directory tree that is put into the service as {@code <bucket>/<key>}, e.g.
     * {@code s3-fixtures}, whose {@code s3-fixtures/uploads/a.txt} becomes the object {@code a.txt} of the bucket
     * {@code uploads}. Seeded when the service starts and after each reset; unset seeds nothing.
     */
    private String classpath;

    public boolean isEnabled() {
      return enabled;
    }

    public void setEnabled(boolean enabled) {
      this.enabled = enabled;
    }

    public String getClasspath() {
      return classpath;
    }

    public void setClasspath(String classpath) {
      this.classpath = classpath;
    }

  }

  /**
   * The {@code S3Client}, {@code S3AsyncClient} and {@code S3Presigner} beans that point at the embedded service.
   */
  public static class Clients {

    /**
     * Whether to define the client beans, unless the application defines its own. Unless it is set, they are left out
     * when the application is configured with another S3 endpoint, e.g. spring.cloud.aws.s3.endpoint or
     * AWS_ENDPOINT_URL; true defines them anyway.
     */
    private boolean enabled = true;

    /**
     * Region that the clients sign their requests for.
     */
    private String region = "us-east-1";

    public boolean isEnabled() {
      return enabled;
    }

    public void setEnabled(boolean enabled) {
      this.enabled = enabled;
    }

    public String getRegion() {
      return region;
    }

    public void setRegion(String region) {
      this.region = region;
    }

  }

  /**
   * The changes that LocalS3 commits, published as application events.
   */
  public static class Events {

    /**
     * Whether to publish the S3Change of LocalS3 to the application context.
     */
    private boolean enabled = true;

    /**
     * The executor that delivers the changes to the listeners of the service: direct, on the thread that made the
     * change, which a listener holds up; virtual, on a virtual thread of its own, one change after the other in the
     * order they were committed; or application, on the applicationTaskExecutor of Spring, which may deliver them out
     * of order.
     */
    private EventExecutor executor = EventExecutor.DIRECT;

    public boolean isEnabled() {
      return enabled;
    }

    public void setEnabled(boolean enabled) {
      this.enabled = enabled;
    }

    public EventExecutor getExecutor() {
      return executor;
    }

    public void setExecutor(EventExecutor executor) {
      this.executor = executor;
    }

  }

  /**
   * The executor that delivers the changes of LocalS3 to its listeners, see {@code local-s3.events.executor}.
   */
  public enum EventExecutor {

    /**
     * On the thread that made the change, before the S3 response is sent.
     */
    DIRECT,

    /**
     * On a virtual thread of its own, in the order the changes were committed.
     */
    VIRTUAL,

    /**
     * On the {@code applicationTaskExecutor} of Spring, in no particular order.
     */
    APPLICATION

  }


  /**
   * The static website hosting that LocalS3 serves beside its S3 API, on the same port: a browser that opens
   * {@code http://localhost:{port}/{bucket}/} gets the index document of the bucket, while the signed requests of an
   * S3 client keep their S3 semantics. Only a public bucket answers such a request, unless
   * {@code local-s3.website.all-buckets} is set.
   */
  public static class Website {

    /**
     * Whether to serve the buckets as static websites to the requests that carry no credentials.
     */
    private boolean enabled = true;

    /**
     * Whether to serve every bucket, not the public ones alone, which also lets an unsigned request read the objects
     * of a private bucket. Meant for local development.
     */
    private boolean allBuckets = false;

    /**
     * The index document of the buckets that have no WebsiteConfiguration of their own, e.g. index.html.
     */
    private String indexDocument = LocalS3Website.DEFAULT_INDEX_DOCUMENT;

    /**
     * The error document of the buckets that have no WebsiteConfiguration of their own, e.g. error.html; unset
     * answers a generic error page.
     */
    private String errorDocument;

    public boolean isEnabled() {
      return enabled;
    }

    public void setEnabled(boolean enabled) {
      this.enabled = enabled;
    }

    public boolean isAllBuckets() {
      return allBuckets;
    }

    public void setAllBuckets(boolean allBuckets) {
      this.allBuckets = allBuckets;
    }

    public String getIndexDocument() {
      return indexDocument;
    }

    public void setIndexDocument(String indexDocument) {
      this.indexDocument = indexDocument;
    }

    public String getErrorDocument() {
      return errorDocument;
    }

    public void setErrorDocument(String errorDocument) {
      this.errorDocument = errorDocument;
    }

  }

  /**
   * The default CORS rule of LocalS3, which answers the cross-origin requests of browsers where the bucket has no CORS
   * configuration of its own, and the requests that address no bucket, e.g. of the Iceberg REST catalog. It is off
   * unless {@code local-s3.cors.allowed-origins} is set. An allowed origin, and {@code *} above all, lets its pages
   * reach the data of the service from a browser, which is meant for local development.
   */
  public static class Cors {

    /**
     * The origins that are allowed, e.g. http://localhost:5173; each may contain one * wildcard, and * alone allows
     * every origin. Empty turns the default rule off.
     */
    private List<String> allowedOrigins = new ArrayList<>();

    /**
     * The methods that are allowed, among GET, PUT, POST, DELETE and HEAD; empty for all of them.
     */
    private List<String> allowedMethods = new ArrayList<>();

    /**
     * The request headers that are allowed; empty for every header.
     */
    private List<String> allowedHeaders = new ArrayList<>();

    /**
     * The response headers that the pages may read; empty for the ones that the clients of a browser read, e.g. ETag.
     */
    private List<String> exposeHeaders = new ArrayList<>();

    /**
     * How long a browser may cache a preflight response; unset for the browser's default.
     */
    private Duration maxAge;

    public List<String> getAllowedOrigins() {
      return allowedOrigins;
    }

    public void setAllowedOrigins(List<String> allowedOrigins) {
      this.allowedOrigins = allowedOrigins;
    }

    public List<String> getAllowedMethods() {
      return allowedMethods;
    }

    public void setAllowedMethods(List<String> allowedMethods) {
      this.allowedMethods = allowedMethods;
    }

    public List<String> getAllowedHeaders() {
      return allowedHeaders;
    }

    public void setAllowedHeaders(List<String> allowedHeaders) {
      this.allowedHeaders = allowedHeaders;
    }

    public List<String> getExposeHeaders() {
      return exposeHeaders;
    }

    public void setExposeHeaders(List<String> exposeHeaders) {
      this.exposeHeaders = exposeHeaders;
    }

    public Duration getMaxAge() {
      return maxAge;
    }

    public void setMaxAge(Duration maxAge) {
      this.maxAge = maxAge;
    }

    /**
     * These properties as the default CORS rule of the service.
     *
     * @return the rule; {@linkplain LocalS3Cors#disabled()} without an allowed origin.
     */
    LocalS3Cors toLocalS3Cors() {
      return new LocalS3Cors(allowedOrigins, allowedMethods, allowedHeaders, exposeHeaders,
          maxAge == null ? null : Math.toIntExact(maxAge.toSeconds()));
    }

  }

  /**
   * The Iceberg REST catalog that LocalS3 can serve beside its S3 API, under {@code /iceberg/v1} on the same port, so
   * that an application or a test of Apache Iceberg needs no catalog of its own. It is off unless
   * {@code local-s3.iceberg-catalog.enabled} is set.
   */
  public static class IcebergCatalog {

    /**
     * Whether to serve an Iceberg REST catalog at {@code /iceberg/v1}.
     */
    private boolean enabled = false;

    /**
     * Warehouse location of the catalog: an s3:// URI of a bucket of this service, which the tables created without
     * a location of their own are placed under.
     */
    private String warehouse = LocalS3IcebergCatalog.DEFAULT_WAREHOUSE;

    /**
     * Whether to create the warehouse bucket when LocalS3 starts, if it doesn't exist.
     */
    private boolean createWarehouseBucket = true;

    /**
     * Whether a loaded table carries the endpoint and the credentials of LocalS3, so that an engine configured with
     * the catalog URI alone reaches the storage too.
     */
    private boolean credentialVending = true;

    /**
     * Whether the default location of a table ends in a random suffix rather than in the name of the table, which is
     * the unique-table-location of the Iceberg catalogs.
     */
    private boolean uniqueTableLocation = false;

    public boolean isEnabled() {
      return enabled;
    }

    public void setEnabled(boolean enabled) {
      this.enabled = enabled;
    }

    public String getWarehouse() {
      return warehouse;
    }

    public void setWarehouse(String warehouse) {
      this.warehouse = warehouse;
    }

    public boolean isCreateWarehouseBucket() {
      return createWarehouseBucket;
    }

    public void setCreateWarehouseBucket(boolean createWarehouseBucket) {
      this.createWarehouseBucket = createWarehouseBucket;
    }

    public boolean isCredentialVending() {
      return credentialVending;
    }

    public void setCredentialVending(boolean credentialVending) {
      this.credentialVending = credentialVending;
    }

    public boolean isUniqueTableLocation() {
      return uniqueTableLocation;
    }

    public void setUniqueTableLocation(boolean uniqueTableLocation) {
      this.uniqueTableLocation = uniqueTableLocation;
    }
  }

  /**
   * The optional capabilities that LocalS3 serves beside its S3 API. An application usually embeds LocalS3 to receive
   * files, so only the console is on by default, unlike a {@code LocalS3} built without the starter; one that is off
   * has no routes at all, e.g. {@code local-s3.features.vector=true} turns the S3 Vectors API on.
   */
  public static class Features {

    /**
     * Whether to serve the S3 Vectors API.
     */
    private boolean vector = false;

    /**
     * Whether to serve the S3 Tables API.
     */
    private boolean s3Tables = false;

    /**
     * Whether to serve the AWS KMS endpoint.
     */
    private boolean kms = false;

    /**
     * Whether to serve the AWS STS endpoint.
     */
    private boolean sts = false;

    /**
     * Whether to serve the built-in console under /_admin/ui.
     */
    private boolean console = true;

    /**
     * Whether to serve the built-in MCP server under /_mcp, which lets AI agents read and write objects.
     */
    private boolean mcp = false;

    public boolean isVector() {
      return vector;
    }

    public void setVector(boolean vector) {
      this.vector = vector;
    }

    public boolean isS3Tables() {
      return s3Tables;
    }

    public void setS3Tables(boolean s3Tables) {
      this.s3Tables = s3Tables;
    }

    public boolean isKms() {
      return kms;
    }

    public void setKms(boolean kms) {
      this.kms = kms;
    }

    public boolean isSts() {
      return sts;
    }

    public void setSts(boolean sts) {
      this.sts = sts;
    }

    public boolean isConsole() {
      return console;
    }

    public void setConsole(boolean console) {
      this.console = console;
    }

    public boolean isMcp() {
      return mcp;
    }

    public void setMcp(boolean mcp) {
      this.mcp = mcp;
    }

    LocalS3Features toLocalS3Features() {
      return new LocalS3Features(vector, s3Tables, kms, sts, console, mcp);
    }
  }

}
