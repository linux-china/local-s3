package com.robothy.s3.jupiter;

import com.robothy.s3.jupiter.extensions.LocalS3EndpointResolver;
import com.robothy.s3.jupiter.extensions.LocalS3Extension;
import com.robothy.s3.jupiter.extensions.LocalS3ServiceResolver;
import com.robothy.s3.jupiter.extensions.LocalS3TablesClientResolver;
import com.robothy.s3.jupiter.extensions.LocalS3VectorsClientResolver;
import com.robothy.s3.jupiter.extensions.S3AsyncClientResolver;
import com.robothy.s3.jupiter.extensions.S3ClientResolver;
import com.robothy.s3.jupiter.extensions.S3PresignerResolver;
import com.robothy.s3.jupiter.extensions.S3TransferManagerResolver;
import com.robothy.s3.jupiter.supplier.DataPathSupplier;
import com.robothy.s3.rest.LocalS3Seeder;
import com.robothy.s3.rest.bootstrap.LocalS3Mode;
import java.lang.annotation.ElementType;
import java.lang.annotation.Inherited;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.junit.jupiter.api.extension.ExtendWith;
import software.amazon.awssdk.services.s3.S3AsyncClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3tables.S3TablesClient;
import software.amazon.awssdk.services.s3vectors.S3VectorsClient;

/**
 * {@code @LocalS3} is a Junit5/Jupiter extension that runs a mocked AmazonS3 service
 * for annotated test classes or test methods. To hit the mocked service, you can add
 * the following parameter types in test methods.
 *
 * <ul>
 *   <li>{@linkplain S3Client}, {@linkplain S3AsyncClient} and {@linkplain S3Presigner}</li>
 *   <li>{@code S3TransferManager}, when the test brings {@code software.amazon.awssdk:s3-transfer-manager}</li>
 *   <li>{@linkplain S3VectorsClient} and {@linkplain S3TablesClient}</li>
 *   <li>{@linkplain LocalS3Endpoint}</li>
 *   <li>{@linkplain com.robothy.s3.rest.LocalS3}, the service itself, e.g. to {@code reset()} it between tests,
 *   {@code applyLifecycle(Instant)}, or register an {@code S3ChangeListener} with
 *   {@code getS3Manager().addChangeListener(...)}. The extension shuts it down; a test must not.</li>
 * </ul>
 *
 * <p>The injected clients are closed when the context they were injected into ends, i.e. the test, or the class for a
 * client injected into a {@code @BeforeAll} method, with JUnit 5.13 or later. A test doesn't have to close them.
 *
 * <p>Signature verification is off unless {@linkplain #accessKey()} and {@linkplain #secretKey()} are set,
 * which makes the service reject a request that isn't signed with them and gives the injected clients those
 * credentials:
 *
 * <pre>{@code
 *  @LocalS3(accessKey = "an-access-key", secretKey = "a-secret-key")
 *  class AppTest {
 *    @Test
 *    void test(S3Client s3) {
 *      // Signed with the credentials above, so it is accepted.
 *      s3.createBucket(request -> request.bucket("my-bucket"));
 *    }
 *  }
 * }</pre>
 *
 * <p> If {@code @LocalS3} is on a test class, the Junit5 extension will create a shared
 * service for all test methods in the class and shut it down in the "after all" callback.
 * If {@code @LocalS3} is on a test method, the extension creates an exclusive service
 * for the method and shut down the service in the "after each" callback.
 *
 * <p>A test class inherits the annotation of its superclass and of the interfaces it implements, with a service of its
 * own, unless it is annotated itself. {@code @LocalS3} can also be put on another annotation, to give a configuration a
 * name.
 *
 */
@Target({ElementType.TYPE, ElementType.METHOD, ElementType.PARAMETER})
@Retention(RetentionPolicy.RUNTIME)
@Inherited
@ExtendWith(LocalS3Extension.class)
@ExtendWith(S3ClientResolver.class)
@ExtendWith(S3AsyncClientResolver.class)
@ExtendWith(S3PresignerResolver.class)
@ExtendWith(S3TransferManagerResolver.class)
@ExtendWith(LocalS3VectorsClientResolver.class)
@ExtendWith(LocalS3TablesClientResolver.class)
@ExtendWith(LocalS3EndpointResolver.class)
@ExtendWith(LocalS3ServiceResolver.class)
public @interface LocalS3 {

  /**
   * Set the TCP port that LocalS3 is listen to.
   *
   * @return the TCP port that LocalS3 is listen to.
   */
  int port() default -1;

  /**
   * Set LocalS3 running mode.
   *
   * @return the running mode.
   */
  LocalS3Mode mode() default LocalS3Mode.IN_MEMORY;

  /**
   * Set the data path of LocalS3 service. If LocalS3 runs in {@code PERSISTENCE} mode,
   * then all data is fetch from and stores in the specified path. If LocalS3 runs in {@code IN_MEMORY}
   * mode, then LocalS3 loads initial data from the specified path.
   *
   * @return the data path of LocalS3.
   */
  String dataPath() default "";

  /**
   * default buckets
   *
   * @return default buckets
   */
  String[] buckets() default {};

  /**
   * Default buckets that are created with versioning enabled, e.g. {@code @LocalS3(buckets = "plain",
   * versionedBuckets = "audit")}.
   *
   * @return default buckets with versioning enabled.
   */
  String[] versionedBuckets() default {};

  /**
   * Directory trees put into the service as {@code <bucket>/<key>} when it starts, and again after
   * {@code reset()}: {@code classpath:fixtures/s3} names a directory of the classpath, any other value a directory of
   * the file system, e.g. {@code src/test/fixtures}. The file {@code fixtures/s3/uploads/images/logo.png} becomes the
   * object {@code images/logo.png} of the bucket {@code uploads}:
   *
   * <pre>{@code
   *  @LocalS3(seed = "classpath:fixtures/s3")
   *  class AppTest {
   *    @Test
   *    void test(S3Client s3) {
   *      s3.getObject(b -> b.bucket("uploads").key("images/logo.png"));
   *    }
   *  }
   * }</pre>
   *
   * <p>A location that doesn't exist fails the start of the service, rather than leaving it without its fixtures.
   *
   * @return the locations of the directory trees to seed.
   */
  String[] seed() default {};

  /**
   * {@linkplain LocalS3Seeder Seeders} that put the initial buckets and objects into the service, applied after
   * {@linkplain #seed()} in the order they are listed. Each class must have a no-args constructor.
   *
   * @return the seeder classes.
   */
  Class<? extends LocalS3Seeder>[] seeders() default {};

  /**
   * Set the data path supplier class for LocalS3 service. The class implements
   * the {@linkplain DataPathSupplier} interface and must have a no-args constructor.
   * This option is used fot the scenario that the data path is generated dynamically.
   *
   * @return a data path supplier class.
   */
  Class<? extends DataPathSupplier> dataPathSupplier() default DataPathSupplier.class;

  /**
   * Set if enable the initial data cache. This option only available when running LocalS3
   * in {@code IN_MEMORY} mode with initial data. If the cache enabled, LocalS3 will cache
   * the accessed data of the path; when start LocalS3 in other tests with the same {@code dataPath},
   * the cached data will be fetched.
   *
   * @return if initial data cache enabled.
   */
  boolean initialDataCacheEnabled() default true;

  /**
   * Set the max heap that the objects and parts stored in an {@code IN_MEMORY} service take, as a number of bytes with
   * an optional {@code k}, {@code m} or {@code g} suffix, e.g. {@code 512m}. An upload or a copy beyond it is answered
   * with {@code 507 InsufficientStorage} instead of running the JVM out of heap. The initial data of
   * {@linkplain #dataPath()} doesn't count. The default, the empty string, is a quarter of the max heap.
   *
   * @return the max number of bytes; empty for the default.
   */
  String maxInMemoryBytes() default "";

  /**
   * Set whether the object of a completed multipart upload gets the entity tag that Amazon S3 gives an object
   * uploaded in parts: the MD5 digest of the concatenated MD5 digests of its parts, followed by {@code -} and
   * the number of parts, e.g. {@code 3858f62230ac3c915f300c664312c11f-9}. The {@code -<parts>} suffix is what
   * a client reads the part layout of an object off, so code that tells an object uploaded in parts from one
   * uploaded at once takes the same branch as against Amazon S3. The default is {@code true}; {@code false}
   * gives the object the MD5 digest of its whole content, which is what LocalS3 gave it before 2.5.
   *
   * @return if composite multipart entity tags are enabled.
   */
  boolean compositeMultipartEtags() default true;

  /**
   * Set whether {@code PutObject} and {@code UploadPart} store a body sent with {@code Transfer-Encoding: chunked}
   * and no {@code Content-Length}, i.e. a stream of unknown length. The default is {@code true}; {@code false}
   * answers {@code 411 MissingContentLength}, like Amazon S3 does.
   *
   * @return if uploads of undeclared length are accepted.
   */
  boolean acceptChunkedUploads() default true;

  /**
   * Set base domains of virtual-hosted-style requests besides {@code localhost} and
   * {@code 127-0-0-1.nip.io}, e.g. {@code s3.local}, so that
   * a request to the host {@code my-bucket.s3.local} accesses the bucket {@code my-bucket}.
   *
   * @return additional virtual-host domains.
   */
  String[] virtualHostDomains() default {};

  /**
   * Set the access key ID that the service accepts, which turns on AWS Signature Version 4 verification:
   * a request that isn't signed with these credentials is rejected the way Amazon S3 rejects it, so a test
   * can assert that its code signs its requests. The injected {@linkplain S3Client} and
   * {@linkplain S3VectorsClient} are given the same credentials, so the tests that don't assert anything
   * about signing keep reading as they did.
   *
   * <p>Must be set together with {@linkplain #secretKey()}. The default is the empty string, which leaves
   * verification off: every request is then accepted, signed or not.
   *
   * @return the access key ID that the service accepts; empty to verify no signature.
   */
  String accessKey() default "";

  /**
   * Set the secret access key that request signatures are verified with. Must be set together with
   * {@linkplain #accessKey()}.
   *
   * @return the secret access key that signatures are verified with; empty to verify no signature.
   */
  String secretKey() default "";

  /**
   * Serve an <a href="https://iceberg.apache.org/spec/#rest-catalog">Iceberg REST catalog</a> beside the S3 API, on
   * the same port, under {@code /iceberg/v1}, so that a test of Apache Iceberg needs no catalog of its own — no
   * Polaris, Lakekeeper, Nessie or JDBC catalog beside the object store:
   *
   * <pre>{@code
   *  @LocalS3(icebergCatalog = true)
   *  class MyTest {
   *    @Test
   *    void test(LocalS3Endpoint endpoint) {
   *      RESTCatalog catalog = new RESTCatalog();
   *      catalog.initialize("local", Map.of("uri", endpoint.icebergCatalogUri()));
   *      catalog.createNamespace(Namespace.of("db"));
   *      // warehouse: s3://warehouse/
   *    }
   *  }
   * }</pre>
   *
   * <p>The tables are stored in LocalS3 itself, under {@linkplain #icebergWarehouse()}, whose bucket is created when
   * the service starts. A loaded table carries the endpoint and the credentials of the service, so the engine reaches
   * the storage without being configured for it.
   *
   * @return whether to serve an Iceberg REST catalog.
   */
  boolean icebergCatalog() default false;

  /**
   * Set the warehouse of the {@linkplain #icebergCatalog() Iceberg REST catalog}: the {@code s3://} location that the
   * tables created without a location of their own are placed under. Setting it turns the catalog on.
   *
   * @return the warehouse location.
   */
  String icebergWarehouse() default "s3://warehouse/";
}
