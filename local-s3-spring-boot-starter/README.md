# local-s3-spring-boot-starter

`local-s3-spring-boot-starter` embeds LocalS3 in a Spring Boot application. One artifact serves **Spring Boot 3 and
Spring Boot 4**: see [Spring Boot 3](#spring-boot-3) for what an application on Spring Boot 3 has to set.

> [!WARNING]
> Keep the starter out of the production artifact. It is on by default (`local-s3.enabled` defaults to `true`), so
> an application jar that includes it starts an S3 service on port 29090 and, with the AWS SDK, registers an
> `S3Client` that points at it. Unless the application defines its own client, its S3 traffic goes to the embedded
> service without any warning. Declare the starter for development and tests only, as shown below, or set
> `local-s3.enabled=false` in the production configuration (see
> [LocalS3 locally, Amazon S3 in production](#locals3-locally-amazon-s3-in-production)).

Once the application context starts, the service logs a one-line summary at `INFO` (`Embedded LocalS3: endpoint ...,
bound to ..., signed requests ..., mode ..., data path ...; S3Client, S3Presigner point at it`), which names the client
beans of the starter that point at it; a client bean created later, e.g. a `@Lazy` one, is logged on a line of its own
when it is created. It warns when it binds an address other than loopback, e.g. `local-s3.bind-host=0.0.0.0`,
without `local-s3.credentials.*`: every host that reaches the port can then read, write and delete the data. It only
warns; an application that embeds the service for other processes on purpose may keep it that way.

With Gradle and the Spring Boot plugin, use `developmentOnly`, which `bootRun` sees and `bootJar`/`bootWar` leave
out. Use `testAndDevelopmentOnly` (Spring Boot 3.2+) to put it on the test classpath too:

```groovy
dependencies {
    testAndDevelopmentOnly 'org.mvnsearch:local-s3-spring-boot-starter:last_version'
    // or only for tests:
    // testImplementation 'org.mvnsearch:local-s3-spring-boot-starter:last_version'
}
```

With Maven, use `test` scope for tests. For local runs, put the dependency in a profile that is off by default, e.g.
`mvn spring-boot:run -Plocal-s3`. `<optional>true</optional>` alone isn't enough, because `spring-boot:repackage`
still puts optional dependencies into the fat jar:

```xml
<!-- tests -->
<dependency>
    <groupId>org.mvnsearch</groupId>
    <artifactId>local-s3-spring-boot-starter</artifactId>
    <version>last_version</version>
    <scope>test</scope>
</dependency>

<!-- local runs: mvn spring-boot:run -Plocal-s3 -->
<profiles>
    <profile>
        <id>local-s3</id>
        <dependencies>
            <dependency>
                <groupId>org.mvnsearch</groupId>
                <artifactId>local-s3-spring-boot-starter</artifactId>
                <version>last_version</version>
            </dependency>
        </dependencies>
    </profile>
</profiles>
```

With these declarations, `src/main` can't reference starter types such as `LocalS3Seeder` or `S3Change`. Put code
that needs them in test sources, or in a `@Configuration` that only the development classpath contains. Use a plain
`implementation`/compile dependency only when the embedded service is part of the product, for example an application
that serves S3 to DuckDB or Spark on the same host.

The starter only brings LocalS3 itself: an application that embeds the service for other processes, e.g. DuckDB or a
Spark job, doesn't get the AWS SDK. To have the starter define the clients that point at the service, add the AWS SDK
too:

```xml
<!-- S3Client and S3Presigner -->
<dependency>
    <groupId>software.amazon.awssdk</groupId>
    <artifactId>s3</artifactId>
</dependency>
<!-- S3AsyncClient, optional: netty-nio-client, or aws-crt-client, or aws-crt for an S3CrtAsyncClient -->
<dependency>
    <groupId>software.amazon.awssdk</groupId>
    <artifactId>netty-nio-client</artifactId>
</dependency>
<!-- S3VectorsClient, optional -->
<dependency>
    <groupId>software.amazon.awssdk</groupId>
    <artifactId>s3vectors</artifactId>
</dependency>
<!-- S3TablesClient, optional -->
<dependency>
    <groupId>software.amazon.awssdk</groupId>
    <artifactId>s3tables</artifactId>
</dependency>
<!-- S3TransferManager, optional, with one of the S3AsyncClient dependencies above -->
<dependency>
    <groupId>software.amazon.awssdk</groupId>
    <artifactId>s3-transfer-manager</artifactId>
</dependency>
```

The `S3AsyncClient` is built on the asynchronous HTTP client of the AWS SDK that the application brings,
`netty-nio-client` or `aws-crt-client`. With neither, but with the AWS Common Runtime (`software.amazon.awssdk.crt:aws-crt`),
e.g. for the `S3CrtAsyncClient` of Spring Cloud AWS, it is an `S3CrtAsyncClient` of `S3AsyncClient.crtBuilder()`, which
uploads and downloads in parts of its own; the `S3TransferManager` is built on the same.

The versions come from the AWS SDK BOM (`software.amazon.awssdk:bom`), or set them explicitly. LocalS3 runs on Netty
4.1 and 4.2, but every Netty module must be on the same version: let the dependency management of Spring Boot (the
`spring-boot-starter-parent` or the `spring-boot-dependencies` BOM) pick the Netty version, rather than the nearest
declaration, or a mix of 4.1 and 4.2 modules fails with a `NoClassDefFoundError`. Spring Boot 4 manages Netty 4.2, and
Spring Boot 3 manages Netty 4.1.

## Spring Boot 3

The starter is compiled against Spring Boot 4 and runs on Spring Boot 3.x as well. The auto-configurations only use the
annotations that both lines have in the same packages, and the integrations that Spring Boot 4 moved to modules of its
own ship with an adapter per layout, of which only the one whose API is on the classpath is ever loaded:

| Integration                         | Spring Boot 3                     | Spring Boot 4            |
|-------------------------------------|-----------------------------------|--------------------------|
| Actuator health (`localS3`)         | `spring-boot-actuator`            | `spring-boot-health`     |
| Actuator endpoint (`locals3`)       | `spring-boot-actuator`            | `spring-boot-actuator`   |
| `@AutoConfigureLocalS3` properties  | `spring-boot-test-autoconfigure`  | `spring-boot-test`       |

Spring Boot 3 pins Netty to 4.1, which LocalS3 runs on as it is. An application that wants Netty 4.2 instead raises
every Netty module at once. With Maven, in the properties of the POM that inherits `spring-boot-starter-parent`:

```xml
<properties>
    <netty.version>4.2.18.Final</netty.version>
</properties>
```

With Gradle and the Spring Boot plugin:

```groovy
ext['netty.version'] = '4.2.18.Final'
```

The POM of the starter names `spring-boot-autoconfigure` at the Spring Boot 4 version, as the version it was built
against. The dependency management of the application — `spring-boot-starter-parent`, the `spring-boot-dependencies`
BOM or the Gradle plugin — pins it back to the version of the application, as it does for every other Spring module;
keep it in place rather than resolving the starter on its own.

Nothing else differs: `local-s3.*`, the beans, the events, the seeding and `@AutoConfigureLocalS3` behave the same. The
one exception is that `@AutoConfigureLocalS3(reset = ...)` also shows up as a `local-s3.reset` property on Spring Boot 3,
which the binding of `LocalS3Properties` ignores.

```yaml
local-s3:
  port: 29090            # 0 for a random port
  buckets: [uploads, reports]
  versioned-buckets: [audit]   # created with versioning enabled, like the production bucket
  mode: in-memory        # or persistence, with data-path
  in-memory:
    max-size: 256MB      # the heap the objects take; a quarter of the max heap if unset, see Memory
  persistence-policy: fast   # persistence mode; durable commits every change
  lifecycle:
    interval: 1h         # apply the lifecycle rules of the buckets every hour; off if unset
  seed:
    classpath: s3-fixtures   # the objects the service starts with
  events:
    executor: virtual    # direct (default), virtual or application; see the events below
  # credentials:
  #   access-key-id: ...
  #   secret-access-key: ...
```

The starter defines:

+ a `LocalS3` bean, configured by the `local-s3.*` properties, which map to the options of `LocalS3Builder` (the IDE
  completes them), and by the `LocalS3BuilderCustomizer` beans for anything else. `LocalS3Lifecycle` starts and stops it
  with the application context, in a phase before the web server, and without a JVM shutdown hook of its own;
+ the buckets and objects of `local-s3.seed.classpath`, and of the `LocalS3Seeder` beans of the application, put into
  the service before it accepts the first request, and again after every reset. See
  [Initial data](#initial-data);
+ with the AWS SDK, an `S3Client`, an `S3AsyncClient` (with `netty-nio-client`) and an `S3Presigner` that point at the
  service, with path-style requests and the
  credentials of the service, and, with their modules, an `S3VectorsClient` (`s3vectors`) and an `S3TablesClient`
  (`s3tables`), once `local-s3.features.vector` and `local-s3.features.s3-tables` turn their APIs on, see
  [Features](#features), and an `S3TransferManager` (`s3-transfer-manager` and `netty-nio-client`, over an `S3AsyncClient` of its
  own with multipart transfers enabled). Creating one starts the service, so a bean can use it while it is initialized, even with a
  random port. The starter backs off from a client that the application defines itself, from all of them with
  `local-s3.clients.enabled=false`, and from all of them, with a warning, when the application is configured with
  [another S3 endpoint](#another-s3-endpoint). It is ordered before the S3 auto-configurations of
  [Spring Cloud AWS](https://github.com/awspring/spring-cloud-aws) (`spring-cloud-aws-starter-s3`), so these back off
  from the clients of the starter, and `S3Template` uses them. Its `s3VectorsClient`, which it defines whatever the
  application defines, is built with the `S3VectorsClientBuilder` of the starter, so it points at the service too;
+ the `S3Change`s that the service commits as application events. By default they are published on the thread that
  made the change, so a change that the application makes through `localS3.getS3Manager()` in a transaction reaches a
  `@TransactionalEventListener` once the transaction commits, and a slow listener holds up the S3 response:
  `local-s3.events.executor=virtual` delivers them in order on a virtual thread instead, and `application` on the
  `applicationTaskExecutor` of Spring Boot, in no particular order. See
  [Events of the Spring Boot starter](../docs/embedding.md#events-of-the-spring-boot-starter), with how a
  `@TransactionalEventListener` behaves then. Changes made while the context is refreshed, e.g. of the default buckets,
  are published once it is refreshed;
+ with Actuator, a `localS3` health indicator (`management.health.local-s3.enabled`), which checks `/_health` and
  reports the endpoint and the amount of data;
+ with Actuator, a `locals3` endpoint, `GET /actuator/locals3`, which reports the configuration of the service (mode,
  bind host, data path, whether signed requests are required), its totals and every bucket with its number of objects
  and storage in bytes. Like any endpoint besides `health`, it has to be exposed:
  `management.endpoints.web.exposure.include=health,locals3`. Each request counts the data, like `/_admin/stats`;
+ with Micrometer, the timer `local.s3.requests` (tagged with `operation`, `status` and `outcome`) and gauges of the data
  that `/_admin/stats` reports, e.g. `local.s3.objects`, `local.s3.objects.size` and `local.s3.requests.active`.

```java
@Component
class UploadIndexer {

  @EventListener
  void onObjectCreated(S3Change change) {
    if (change.type() == S3ChangeType.OBJECT_CREATED) {
      index("s3://" + change.bucketName() + "/" + change.key());
    }
  }
}
```

## Memory

An `IN_MEMORY` service, the default, keeps the objects in the heap of the application: up to a quarter of the max
heap unless `local-s3.in-memory.max-size` is set. A standalone service has its heap to itself, but an embedded one
shares it with the application, so a few large uploads can put the application under GC pressure, or out of memory,
well before the service answers `507 InsufficientStorage`. Size the limit for what the application can spare:

```yaml
# Tests and local runs with small objects: a limit of its own, apart from the heap of the application.
local-s3:
  in-memory:
    max-size: 256MB
```

An application that receives files from other processes, or whatever is larger than the limit can spare, keeps them on
disk instead. Only the metadata stays in the heap, and the data outlives a restart:

```yaml
local-s3:
  mode: persistence
  data-path: ./data/local-s3   # a directory of its own; not java.io.tmpdir, which the OS may clean
```

The limit covers the uploads in flight too: an `IN_MEMORY` service receives the body of a `PutObject` or `UploadPart`
into the heap, and reserves its length in the limit before the body is sent, so an upload that can't fit is refused
up front. A `PERSISTENCE` service buffers a body larger than `local-s3.requests.body-file-threshold` (4 MB) in a file
under its data path. See [the path of a request](../docs/architecture.md#the-path-of-a-request).

## Initial data

`local-s3.buckets` creates empty buckets. To have the service start with objects in them, put a directory tree on the
classpath, e.g. in `src/test/resources`, and name it with `local-s3.seed.classpath`. The first segment of each path is
the bucket, the rest is the key:

```
src/test/resources/s3-fixtures/
├── README.md                 # names no bucket, so it is skipped
├── reports/
│   └── 2026/q1.csv           # s3://reports/2026/q1.csv
└── uploads/
    ├── hello.txt             # s3://uploads/hello.txt
    └── nested/deep.json      # s3://uploads/nested/deep.json
```

```yaml
local-s3:
  seed:
    classpath: s3-fixtures
```

+ the bucket of a fixture is created, so it doesn't have to be in `local-s3.buckets` as well;
+ the tree is seeded when the service starts, before it accepts the first request, and again after every reset, so each
  test method of a class that shares one service finds the same fixtures. An object replaces the one that its key
  already holds, e.g. the one that a `PERSISTENCE` service loaded from its data path;
+ the content type is guessed from the key, e.g. `text/plain` for `hello.txt`;
+ the location is resolved with `classpath*:`, so the fixtures of a jar on the classpath, e.g. a module of fixtures
  shared by several applications, are seeded too;
+ `local-s3.seed.enabled=false` keeps the location, e.g. the one that another profile sets, without seeding it.

Objects that no file describes well, e.g. a large generated one, come from a `LocalS3Seeder` bean, which is applied the
same way — on start, and after every reset:

```java
@Bean
LocalS3Seeder reportSeeder() {
  return fixtures -> {
    fixtures.bucket("archive");
    fixtures.object("reports", "2026/q1.csv", report(2026, 1));
    fixtures.object("reports", "2026/q2.csv", Path.of("build/reports/q2.csv"));
  };
}
```

## Static website hosting

A public bucket is served as a [static website](../docs/semantics.md#static-website-hosting) on the port of the S3
API, so a page put by a test, or seeded from the classpath, opens in a browser without a second server. Only requests
that carry no credentials are served that way; the `S3Client` of the starter, whose requests are signed, keeps its S3
semantics.

```yaml
local-s3:
  website:
    enabled: true          # the default
    all-buckets: false     # true serves every bucket, not the public ones alone
    index-document: index.html
    error-document: error.html
```

A bucket is public once its ACL grants the `AllUsers` group `READ`, e.g. a `PutBucketAcl` with the `public-read`
canned ACL (the `x-amz-acl` of `CreateBucket` is ignored), or its bucket policy allows `s3:GetObject` to every
principal. `all-buckets: true` serves every bucket without publishing it, which is handy while developing a page
locally and lets an unsigned request read any object of the service.

## Features

The starter embeds LocalS3 so that the application receives files, so it serves S3 and the console at `/_admin/ui`
alone by default. The S3 Vectors API, the S3 Tables API, AWS KMS and AWS STS are off: they have no routes at all, and
the starter defines no `S3VectorsClient` or `S3TablesClient`. Turn on the ones the application needs; see
[Turn features off](../docs/embedding.md#turn-features-off).

```yaml
local-s3:
  features:
    vector: true       # S3 Vectors API, and the S3VectorsClient bean
    s3-tables: true    # S3 Tables API, and the S3TablesClient bean
    kms: true
    sts: true
    console: false     # on by default
```

## CORS for browsers

A page served by the dev server of a frontend, e.g. Vite on `http://localhost:5173`, reaches LocalS3 from another
origin, so the browser asks for CORS first. Rather than calling `PutBucketCors` for every bucket, give the service a
[default CORS rule](../docs/semantics.md#cors), which applies to the buckets that have no CORS configuration of their
own:

```yaml
local-s3:
  cors:
    allowed-origins: http://localhost:5173   # "*" allows every page; unset, the default, allows none
    # allowed-methods: GET,PUT,POST,DELETE,HEAD
    # allowed-headers: "*"
    # expose-headers: ETag,x-amz-version-id
    # max-age: 50m
```

An allowed origin lets its pages read and write the data of the service from a browser; keep it to the origins of your
own pages, and to development.

## Startup order

`LocalS3Lifecycle` starts the service in a phase before the web server, and creating one of the client beans starts it
too, because the endpoint of a client names the port the service listens on, which a random `local-s3.port` only
settles once it is started. So a bean that uses an injected `S3Client` while it is initialized, e.g. in a
`@PostConstruct` method or a constructor, finds the service running:

```java
@Component
class ReportBucket {

  private final S3Client s3;

  ReportBucket(S3Client s3) {
    this.s3 = s3;
  }

  @PostConstruct
  void prepare() {
    s3.headBucket(request -> request.bucket("reports")); // the service is already listening
  }
}
```

A bean that uses the service without a client bean of the starter, e.g. through its own client or over the endpoint of
`LocalS3Lifecycle`, injects `LocalS3Lifecycle` rather than `LocalS3`: `lifecycle.endpoint()` starts the service if the
lifecycle of the context hasn't yet, while `localS3.getPort()` on its own is the configured port, i.e. `0` for a
random one, until the service starts.

### Endpoint placeholders

Like `local.server.port` of the web server, the starter publishes the endpoint of the service to the `Environment`, so
a client that isn't one of the starter — MinIO SDK, a DuckDB or Iceberg setting, Spring Cloud AWS — reaches it with a
placeholder, also on a random port, without injecting `LocalS3Lifecycle`:

| Property            | Value                    |
|---------------------|--------------------------|
| `local.s3.endpoint` | `http://127.0.0.1:29090` |
| `local.s3.port`     | `29090`                  |

```yaml
local-s3:
  port: 0
  clients:
    enabled: false
spring.cloud.aws:
  credentials: { access-key: local-s3, secret-key: local-s3 } # any pair, unless local-s3.credentials are set
  s3:
    endpoint: ${local.s3.endpoint}
    path-style-access-enabled: true
```

```java
@Value("${local.s3.endpoint}") String endpoint;
```

Reading one of them starts the service if it isn't running yet, like creating a client bean does, so a placeholder
also resolves while the beans are created. They are named after `local.server.port` rather than under `local-s3.*`,
since `local-s3.port` is the configured port, i.e. `0` for a random one.

## Spring Boot DevTools

A DevTools restart closes the application context and creates a new one in the same JVM, so the embedded service is
stopped and built again. An `IN_MEMORY` service keeps its data across these restarts: the service of the new context
takes over the buckets, objects, vector buckets, table buckets and Iceberg catalog of the stopped one. Only the data is
carried over. The new service is built from the configuration of the new context, with its own listeners, seeders and
customizers, and the seeders run again when it starts.

The data is only taken over if the mode, `local-s3.data-path` and `local-s3.in-memory.max-size` haven't changed;
otherwise the new service starts empty. A fixed `local-s3.port` is bound again after each restart, and `0` picks a new
random port. A `PERSISTENCE` service already keeps its data in its data path. Set `local-s3.devtools.keep-data=false`
to start empty after every restart.

This relies on DevTools loading the starter with its base class loader, which is the default for jars. If
`restart.include` puts the starter in the restart class loader, the data isn't kept.

## LocalS3 locally, Amazon S3 in production

`local-s3.enabled=false` leaves the service out — and with it the `S3Client`, `S3AsyncClient` and `S3Presigner` beans
of the starter, so the profile that switches it off defines the client of Amazon S3 instead. Otherwise the beans that
use one fail with a `NoSuchBeanDefinitionException`. Make `local-s3.enabled` the switch of both configurations, so
exactly one of them defines the clients, whatever the profile:

```java
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "local-s3.enabled", havingValue = "false")
class AmazonS3Configuration {

  @Bean
  S3Client s3Client(@Value("${app.s3.region}") String region) {
    return S3Client.builder().region(Region.of(region)).build(); // the default credentials provider chain
  }
}
```

The condition has no `matchIfMissing`, on purpose: `local-s3.enabled` is unset in a test that only adds the starter,
which then embeds a service and defines the clients that point at it, as it does by default.

`application.yml`, the production default, which the starter is switched off in:

```yaml
local-s3:
  enabled: false
app:
  s3:
    region: eu-central-1
```

`application-local.yml`, an embedded service with the fixtures of a local run:

```yaml
local-s3:
  enabled: true
  buckets: [uploads, reports]
  seed:
    classpath: s3-fixtures
```

This setup also works when the production artifact doesn't contain the starter, e.g. with `developmentOnly`.
`local-s3.enabled: false` in `application.yml` still selects `AmazonS3Configuration`, and the setting has no other
effect when the starter is absent.

### Another S3 endpoint

A starter on the classpath of an application that is configured for another S3 endpoint, e.g. of a production build
that includes it by mistake, doesn't take over its clients: the starter defines none of them when one of these
properties names an endpoint other than the embedded service, and logs a warning that says which:

| Property | Also set as |
|---|---|
| `spring.cloud.aws.s3.endpoint` | `SPRING_CLOUD_AWS_S3_ENDPOINT` |
| `spring.cloud.aws.endpoint` | `SPRING_CLOUD_AWS_ENDPOINT` |
| `aws.endpoint-url-s3` | `AWS_ENDPOINT_URL_S3`, `-Daws.endpointUrlS3` |
| `aws.endpoint-url` | `AWS_ENDPOINT_URL`, `-Daws.endpointUrl` |

The clients of the application, e.g. those of Spring Cloud AWS, then reach that endpoint. The embedded service still
runs; `local-s3.enabled=false` leaves it out. An endpoint is taken for the embedded service, and the starter keeps its
clients, when it names `${local.s3.endpoint}` or `${local.s3.port}`, also through a placeholder of the application, or
when it is `localhost`, `127-0-0-1.nip.io`, a loopback address, `local-s3.bind-host` or one of `local-s3.virtual-host-domains` at
`local-s3.port` (at any port if that is random). The variables of the AWS SDK are taken for the service at any port of
such a host: they are usually set in a shell for the AWS CLI, e.g. `AWS_ENDPOINT_URL=http://127.0.0.1:29090` for a
standalone LocalS3, and never name a local endpoint in production. `local-s3.clients.enabled=true` points the clients at
the embedded service whatever else is configured.

An application that only ever embeds LocalS3 for the processes around it, e.g. DuckDB or a Spark job, needs none of
this: it doesn't use a client itself, and doesn't have the AWS SDK on the classpath, so the starter defines no client
beans to begin with.

## Tests

Annotate a test class with `@AutoConfigureLocalS3` (with `spring-boot-test` on the test classpath, e.g. through
`spring-boot-starter-test`):

```java
@SpringBootTest
@AutoConfigureLocalS3
class UploadServiceTest {

  @Autowired
  S3Client s3;

  @Test
  void uploads() {
    // ...
  }
}
```

+ the service listens on a random free port, whatever `local-s3.port` the application sets, so the contexts that the
  test context framework caches side by side don't compete for a port;
+ the data is kept in memory;
+ the data is reset after each test method with `LocalS3.reset()`: the buckets, objects and vectors are dropped, and the
  initial data and the `local-s3.buckets` are created again. Use `@AutoConfigureLocalS3(reset = false)` to keep the
  data across the tests of the class;
+ the auto-configuration of the starter is imported, so the annotation also works with test slices, e.g. `@DataJpaTest`.

`@AutoConfigureLocalS3(port = 29090, mode = LocalS3Mode.PERSISTENCE)` overrides the defaults; a `PERSISTENCE` service is
never reset.

A plain `@SpringBootTest`, without the annotation, gets the service of the application, with its configuration, but on
a random free port too unless `local-s3.port` is set, e.g. in `application.yml` or the `properties` of the test: the
contexts of test classes with different configurations are cached side by side, and each has a service of its own,
which would otherwise compete for port 29090. The client beans of the starter point at the port the service listens
on, and anything else reaches it with the [endpoint placeholders](#endpoint-placeholders), rather than a hard-coded
port:

```yaml
# src/test/resources/application.yml
spring.cloud.aws.s3.endpoint: ${local.s3.endpoint}
```

Set `local-s3.port`, e.g. to `29090`, to keep a fixed port in a test; a test context whose port is taken then fails to
start. The data isn't reset between the tests of a plain `@SpringBootTest`.
