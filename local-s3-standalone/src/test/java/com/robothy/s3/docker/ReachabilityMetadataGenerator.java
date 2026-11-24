package com.robothy.s3.docker;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import com.github.dockerjava.api.command.StopContainerCmd;
import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.testcontainers.containers.BindMode;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AnonymousCredentialsProvider;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.document.Document;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.*;
import software.amazon.awssdk.services.s3vectors.S3VectorsClient;
import software.amazon.awssdk.services.s3vectors.model.CreateIndexRequest;
import software.amazon.awssdk.services.s3vectors.model.CreateVectorBucketRequest;
import software.amazon.awssdk.services.s3vectors.model.DataType;
import software.amazon.awssdk.services.s3vectors.model.DeleteIndexRequest;
import software.amazon.awssdk.services.s3vectors.model.DeleteVectorBucketRequest;
import software.amazon.awssdk.services.s3vectors.model.DeleteVectorsRequest;
import software.amazon.awssdk.services.s3vectors.model.DistanceMetric;
import software.amazon.awssdk.services.s3vectors.model.GetIndexRequest;
import software.amazon.awssdk.services.s3vectors.model.GetVectorBucketRequest;
import software.amazon.awssdk.services.s3vectors.model.GetVectorsRequest;
import software.amazon.awssdk.services.s3vectors.model.ListIndexesRequest;
import software.amazon.awssdk.services.s3vectors.model.ListVectorBucketsRequest;
import software.amazon.awssdk.services.s3vectors.model.ListVectorsRequest;
import software.amazon.awssdk.services.s3vectors.model.PutInputVector;
import software.amazon.awssdk.services.s3vectors.model.PutVectorsRequest;
import software.amazon.awssdk.services.s3vectors.model.QueryVectorsRequest;
import software.amazon.awssdk.services.s3vectors.model.VectorData;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

public class ReachabilityMetadataGenerator {

  /**
   * GraalVM image that runs the tracing agent. It must be the same version as the image that builds
   * the native executable; the {@code collectReachabilityMetadata} Gradle task passes it in.
   */
  private static final String NATIVE_IMAGE = System.getProperty("graalvm.native-image",
      "ghcr.io/graalvm/native-image-community:25i4-ol10");

  /**
   * Directory that the tracing agent writes the metadata to, a {@code META-INF/native-image/<group-id>/<artifact-id>}
   * one, which is where GraalVM 25 looks for it; the {@code collectReachabilityMetadata} Gradle task passes it in.
   */
  private static final String METADATA_DIR = System.getProperty("graalvm.reachability-metadata-dir",
      "build/reachability-metadata/META-INF/native-image/io.github.robothy/local-s3-standalone");

  public static void main(String[] args) throws IOException {
    int port = 38080;
    File dataPath = Files.createTempDirectory("local-s3-data").toFile();
    dataPath.deleteOnExit();

    try (CollectReachabilityMetadataContainer container = new CollectReachabilityMetadataContainer(NATIVE_IMAGE)) {

      container.port(port)
          .withFileSystemBind(METADATA_DIR, "/metadata", BindMode.READ_WRITE)
          .withFileSystemBind("build/libs", "/app", BindMode.READ_WRITE)
          .withFileSystemBind(dataPath.getAbsolutePath(), "/data", BindMode.READ_WRITE)
          .withCreateContainerCmdModifier(cmd -> cmd.withEntrypoint(""))
          .withCommand("java -DLOCAL_S3_MODE=PERSISTENCE -DLOCAL_S3_HOST=0.0.0.0 -agentlib:native-image-agent=config-output-dir=/metadata -jar /app/s3.jar")
          .start();

      // Hit all LocalS3 APIs, cover as many classes as possible to generate reachability metadata.
      run(port);

      // Hit all S3 Vectors APIs to generate reachability metadata.
      runS3Vectors(port);

      // Stop the container.
      try (StopContainerCmd cmd = container.getDockerClient().stopContainerCmd(container.getContainerId())) {
        cmd.exec();
      }

    }
    takeOverAgentOutput(Path.of(METADATA_DIR));

    /*======== Load data from data path. ========*/
    try (CollectReachabilityMetadataContainer container = new CollectReachabilityMetadataContainer(NATIVE_IMAGE)) {
      container.port(port)
          .withFileSystemBind(METADATA_DIR, "/metadata", BindMode.READ_WRITE)
          .withFileSystemBind("build/libs", "/app", BindMode.READ_WRITE)
          .withFileSystemBind(dataPath.getAbsolutePath(), "/data", BindMode.READ_WRITE)
          .withCreateContainerCmdModifier(cmd -> cmd.withEntrypoint(""))
          .withCommand("java -DLOCAL_S3_MODE=IN_MEMORY -DLOCAL_S3_HOST=0.0.0.0 -agentlib:native-image-agent=config-merge-dir=/metadata -jar /app/s3.jar")
          .start();

      // Stop the container.
      try (StopContainerCmd cmd = container.getDockerClient().stopContainerCmd(container.getContainerId())) {
        cmd.exec();
      }
    }
    takeOverAgentOutput(Path.of(METADATA_DIR));

    registerAllMembersOfLocalS3Types(Path.of(METADATA_DIR, "reachability-metadata.json"));
  }

  /**
   * Register every constructor, method and field of the LocalS3 types that the agent recorded. GraalVM 25 lets a
   * program list all the members of a registered type, but throws {@code MissingReflectionRegistrationError} when it
   * invokes one that the agent didn't see invoked, e.g. the setter of a checksum that no request of this generator
   * carries. Jackson finds such a setter and fails the request over it, where GraalVM 25 didn't list the member and
   * Jackson ignored the property.
   */
  static void registerAllMembersOfLocalS3Types(Path metadataFile) throws IOException {
    JsonMapper mapper = JsonMapper.builder().enable(SerializationFeature.INDENT_OUTPUT).build();
    JsonNode metadata = mapper.readTree(metadataFile.toFile());
    for (JsonNode entry : metadata.path("reflection")) {
      JsonNode type = entry.path("type");
      if (type.isString() && type.stringValue().startsWith("com.robothy.")) {
        ((ObjectNode) entry).put("allDeclaredConstructors", true)
            .put("allDeclaredMethods", true)
            .put("allDeclaredFields", true);
      }
    }
    mapper.writeValue(metadataFile.toFile(), metadata);
  }

  /**
   * Move the output that the tracing agent left in a temporary directory of {@code metadataDir} into it. The agent of
   * GraalVM 25 leaves it there when it believes that another process modified its lock file, which the bind mounts of
   * Docker Desktop make it believe now and then, and the metadata of the run is then missing, the next run merging
   * into nothing. The agent is the only process that writes the directory, so take its output over as it would have.
   */
  static void takeOverAgentOutput(Path metadataDir) throws IOException {
    try (DirectoryStream<Path> tempDirs = Files.newDirectoryStream(metadataDir, "agent-*.tmp*")) {
      for (Path tempDir : tempDirs) {
        try (Stream<Path> files = Files.list(tempDir)) {
          for (Path file : files.toList()) {
            Files.move(file, metadataDir.resolve(file.getFileName()), StandardCopyOption.REPLACE_EXISTING);
          }
        }
        Files.delete(tempDir);
        System.out.println("Took over the reachability metadata that the agent left in " + tempDir + ".");
      }
    }
  }

  /**
   * Hit all LocalS3 APIs, cover as many classes as possible.
   */
  static void run(int port) {


    try (S3Client s3 = S3Client.builder()
        .endpointOverride(URI.create("http://localhost:" + port))
        .forcePathStyle(true)
        .region(Region.AP_EAST_1)
        .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("access-key-id", "secret-key")))
        .build()) {
      String bucketName = "my-bucket";
      s3.createBucket(CreateBucketRequest.builder()
          .bucket(bucketName)
          .createBucketConfiguration(CreateBucketConfiguration.builder()
              .locationConstraint(BucketLocationConstraint.AP_EAST_1)
              .build())
          .build());
      s3.listBuckets();
      s3.getBucketLocation(GetBucketLocationRequest.builder().bucket(bucketName).build());
      s3.putObject(PutObjectRequest.builder().bucket(bucketName).key("my-object").build(),
          RequestBody.fromString("Hello World!"));
      s3.getObject(GetObjectRequest.builder().bucket(bucketName).key("my-object").build());
      s3.listObjects(ListObjectsRequest.builder().bucket(bucketName).build());
      s3.deleteObject(DeleteObjectRequest.builder().bucket(bucketName).key("my-object").build());
      s3.putBucketVersioning(PutBucketVersioningRequest.builder()
          .bucket(bucketName)
          .versioningConfiguration(VersioningConfiguration.builder()
              .status(BucketVersioningStatus.ENABLED)
              .build())
          .build());
      s3.listObjectsV2(ListObjectsV2Request.builder().bucket(bucketName).build());

      s3.putObject(PutObjectRequest.builder().bucket(bucketName).key("my-object").build(),
          RequestBody.fromString("Hello World!"));
      s3.deleteObject(DeleteObjectRequest.builder().bucket(bucketName).key("my-object").build());
      s3.putObject(PutObjectRequest.builder().bucket(bucketName).key("my-object").build(),
          RequestBody.fromString("Hello World!"));
      s3.listObjectVersions(ListObjectVersionsRequest.builder().bucket(bucketName).prefix("my-object").build());
      s3.copyObject(CopyObjectRequest.builder()
          .sourceBucket(bucketName).sourceKey("my-object")
          .destinationBucket(bucketName).destinationKey("my-object-copy")
          .build());
      s3.putObjectTagging(PutObjectTaggingRequest.builder()
          .bucket(bucketName).key("my-object")
          .tagging(Tagging.builder()
              .tagSet(Tag.builder().key("k1").value("v1").build())
              .build())
          .build());
      s3.getObjectTagging(GetObjectTaggingRequest.builder().bucket(bucketName).key("my-object").build());
      s3.deleteObjectTagging(DeleteObjectTaggingRequest.builder().bucket(bucketName).key("my-object").build());

      s3.createMultipartUpload(CreateMultipartUploadRequest.builder()
          .bucket(bucketName).key("my-object").build());

      CreateMultipartUploadResponse initResult = s3.createMultipartUpload(CreateMultipartUploadRequest.builder()
          .bucket(bucketName).key("my-object")
          .contentType("plain/text")
          .build());

      // Every part but the last one must be at least 5 MiB, which LocalS3 checks when an upload is completed.
      byte[] firstPart = new byte[5 * 1024 * 1024];
      Arrays.fill(firstPart, (byte) 'a');
      UploadPartResponse part1Response = s3.uploadPart(UploadPartRequest.builder()
          .bucket(bucketName)
          .key("my-object")
          .uploadId(initResult.uploadId())
          .partNumber(1)
          .build(), RequestBody.fromBytes(firstPart));

      UploadPartResponse part2Response = s3.uploadPart(UploadPartRequest.builder()
          .bucket(bucketName)
          .key("my-object")
          .uploadId(initResult.uploadId())
          .partNumber(2)
          .build(), RequestBody.fromBytes("World".getBytes()));

      s3.listParts(ListPartsRequest.builder()
          .bucket(bucketName).key("my-object").uploadId(initResult.uploadId()).build());
      s3.completeMultipartUpload(CompleteMultipartUploadRequest.builder()
          .bucket(bucketName).key("my-object").uploadId(initResult.uploadId())
          .multipartUpload(CompletedMultipartUpload.builder()
              .parts(
                  CompletedPart.builder().partNumber(1).eTag(part1Response.eTag()).build(),
                  CompletedPart.builder().partNumber(2).eTag(part2Response.eTag()).build()
              )
              .build())
          .build());
      CreateMultipartUploadResponse newInitResult = s3.createMultipartUpload(CreateMultipartUploadRequest.builder()
          .bucket(bucketName).key("my-object").build());
      s3.abortMultipartUpload(AbortMultipartUploadRequest.builder()
          .bucket(bucketName).key("my-object").uploadId(newInitResult.uploadId()).build());

      assertDoesNotThrow(() -> s3.putBucketEncryption(PutBucketEncryptionRequest.builder()
          .bucket(bucketName)
          .serverSideEncryptionConfiguration(ServerSideEncryptionConfiguration.builder()
              .rules(ServerSideEncryptionRule.builder()
                  .bucketKeyEnabled(true)
                  .applyServerSideEncryptionByDefault(ServerSideEncryptionByDefault.builder()
                      .sseAlgorithm(ServerSideEncryption.AES256)
                      .kmsMasterKeyID("arn:aws:kms:us-east-1:1234/5678example")
                      .build())
                  .build())
              .build())
          .build()));
      s3.getBucketEncryption(GetBucketEncryptionRequest.builder().bucket(bucketName).build());
      s3.deleteBucketEncryption(DeleteBucketEncryptionRequest.builder().bucket(bucketName).build());

      s3.putBucketPolicy(PutBucketPolicyRequest.builder().bucket(bucketName).policy("{\"Version\":\"2012-10-17\",\"Statement\":[]}").build());
      s3.getBucketPolicy(GetBucketPolicyRequest.builder().bucket(bucketName).build());
      s3.deleteBucketPolicy(DeleteBucketPolicyRequest.builder().bucket(bucketName).build());

      s3.putBucketCors(b -> b.bucket(bucketName).corsConfiguration(c -> c.corsRules(rule -> rule
          .id("uploads")
          .allowedOrigins("http://localhost:3000")
          .allowedMethods("GET", "PUT")
          .allowedHeaders("*")
          .exposeHeaders("ETag")
          .maxAgeSeconds(3000))));
      s3.getBucketCors(b -> b.bucket(bucketName));
      s3.deleteBucketCors(b -> b.bucket(bucketName));

      // The configuration is validated with the StAX parser of the JDK.
      s3.putBucketLifecycleConfiguration(b -> b.bucket(bucketName).lifecycleConfiguration(c -> c.rules(rule -> rule
          .id("expire-tmp")
          .filter(filter -> filter.prefix("tmp/"))
          .status(ExpirationStatus.ENABLED)
          .expiration(expiration -> expiration.days(1)))));
      s3.getBucketLifecycleConfiguration(b -> b.bucket(bucketName));
      s3.deleteBucketLifecycle(b -> b.bucket(bucketName));

      s3.putBucketReplication(PutBucketReplicationRequest.builder()
          .bucket(bucketName)
          .replicationConfiguration(ReplicationConfiguration.builder()
              .role("arn:aws:iam::123456789012:role/replication-role")
              .rules(ReplicationRule.builder()
                  .id("1")
                  .priority(1)
                  .status(ReplicationRuleStatus.ENABLED)
                  .deleteMarkerReplication(DeleteMarkerReplication.builder()
                      .status(DeleteMarkerReplicationStatus.DISABLED)
                      .build())
                  .destination(Destination.builder()
                      .bucket("arn:aws:s3:::exampletargetbucket")
                      .build())
                  .build())
              .build())
          .build());
      s3.getBucketReplication(GetBucketReplicationRequest.builder().bucket(bucketName).build());
      s3.deleteBucketReplication(DeleteBucketReplicationRequest.builder().bucket(bucketName).build());

      s3.putBucketTagging(PutBucketTaggingRequest.builder()
          .bucket(bucketName)
          .tagging(Tagging.builder()
              .tagSet(Tag.builder().key("key").value("value").build())
              .build())
          .build());
      s3.getBucketTagging(GetBucketTaggingRequest.builder().bucket(bucketName).build());
      s3.deleteBucketTagging(DeleteBucketTaggingRequest.builder().bucket(bucketName).build());

      s3.headBucket(HeadBucketRequest.builder().bucket(bucketName).build());
      s3.headObject(HeadObjectRequest.builder().bucket(bucketName).key("my-object").build());

      s3.deleteObjects(DeleteObjectsRequest.builder()
          .bucket(bucketName)
          .delete(Delete.builder()
              .objects(ObjectIdentifier.builder().key("my-object").versionId("version").build())
              .build())
          .build());

      assertThrows(S3Exception.class, () -> s3.deleteBucket(DeleteBucketRequest.builder().bucket("not-exist-bucket").build()));

      assertThrows(S3Exception.class, () -> {
        s3.uploadPartCopy(UploadPartCopyRequest.builder()
            .uploadId(newInitResult.uploadId())
            .partNumber(1)
            .sourceBucket(bucketName)
            .sourceKey("my-object")
            .destinationBucket(bucketName)
            .destinationKey("my-object-copy")
            .build());
      }); // not implemented yet
    }

    // The admin endpoints serialize their statistics with Jackson, which reads the record components reflectively.
    HttpClient http = HttpClient.newHttpClient();
    for (String[] request : new String[][] {{"GET", "/_admin/stats"}, {"GET", "/_admin/requests?limit=10"},
        {"POST", "/_admin/reset"}}) {
      assertDoesNotThrow(() -> http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + request[1]))
          .method(request[0], HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString()));
    }
  }

  /**
   * Hit all S3 Vectors APIs, cover as many classes as possible.
   */
  static void runS3Vectors(int port) {

    try (S3VectorsClient vectorsClient = S3VectorsClient.builder()
        .region(Region.US_EAST_1)
        .credentialsProvider(AnonymousCredentialsProvider.create())
        .endpointOverride(URI.create("http://localhost:" + port))
        .build()) {
      String vectorBucketName = "test-vector-bucket";
      String indexName = "test-index";
      // Vector Bucket operations
      vectorsClient.createVectorBucket(CreateVectorBucketRequest.builder()
          .vectorBucketName(vectorBucketName)
          .build());

      vectorsClient.getVectorBucket(GetVectorBucketRequest.builder()
          .vectorBucketName(vectorBucketName)
          .build());

      vectorsClient.listVectorBuckets(ListVectorBucketsRequest.builder()
          .maxResults(10)
          .build());

      // Index operations
      vectorsClient.createIndex(CreateIndexRequest.builder()
          .vectorBucketName(vectorBucketName)
          .indexName(indexName)
          .dimension(5)
          .dataType(DataType.FLOAT32)
          .distanceMetric(DistanceMetric.COSINE)
          .metadataConfiguration(m -> m.nonFilterableMetadataKeys("nf1", "nf2"))
          .build());

      vectorsClient.getIndex(GetIndexRequest.builder()
          .vectorBucketName(vectorBucketName)
          .indexName(indexName)
          .build());

      vectorsClient.listIndexes(ListIndexesRequest.builder()
          .vectorBucketName(vectorBucketName)
          .maxResults(10)
          .build());

      // Vector operations with metadata
      Document vectorMetadata = Document.mapBuilder()
          .putString("category", "test")
          .putNumber("priority", 1)
          .putBoolean("active", true)
          .putList("tags", listBuilder -> listBuilder
              .addString("tag1")
              .addString("tag2"))
          .build();

      List<PutInputVector> vectors = List.of(
          PutInputVector.builder()
              .key("vector1")
              .data(VectorData.builder()
                  .float32(List.of(1.0f, 2.0f, 3.0f, 4.0f, 5.0f))
                  .build())
              .metadata(vectorMetadata)
              .build(),
          PutInputVector.builder()
              .key("vector2")
              .data(VectorData.builder()
                  .float32(List.of(2.0f, 3.0f, 4.0f, 5.0f, 6.0f))
                  .build())
              .build()
      );

      vectorsClient.putVectors(PutVectorsRequest.builder()
          .vectorBucketName(vectorBucketName)
          .indexName(indexName)
          .vectors(vectors)
          .build());

      vectorsClient.getVectors(GetVectorsRequest.builder()
          .vectorBucketName(vectorBucketName)
          .indexName(indexName)
          .keys("vector1", "vector2")
          .returnData(true)
          .returnMetadata(true)
          .build());

      vectorsClient.listVectors(ListVectorsRequest.builder()
          .vectorBucketName(vectorBucketName)
          .indexName(indexName)
          .returnData(true)
          .returnMetadata(true)
          .maxResults(10)
          .build());

      // Query vectors with filter
      Document metadataFilter = Document.mapBuilder()
          .putString("category", "test")
          .build();

      vectorsClient.queryVectors(QueryVectorsRequest.builder()
          .vectorBucketName(vectorBucketName)
          .indexName(indexName)
          .queryVector(VectorData.builder()
              .float32(List.of(1.5f, 2.5f, 3.5f, 4.5f, 5.5f))
              .build())
          .topK(5)
          .returnMetadata(true)
          .returnDistance(true)
          .filter(metadataFilter)
          .build());

      // List vectors with segmentation
      vectorsClient.listVectors(ListVectorsRequest.builder()
          .vectorBucketName(vectorBucketName)
          .indexName(indexName)
          .segmentCount(2)
          .segmentIndex(0)
          .build());

      // Tagging operations, of the bucket and of the index
      String vectorBucketArn = vectorsClient.getVectorBucket(GetVectorBucketRequest.builder()
          .vectorBucketName(vectorBucketName)
          .build()).vectorBucket().vectorBucketArn();
      String indexArn = vectorsClient.getIndex(GetIndexRequest.builder()
          .vectorBucketName(vectorBucketName)
          .indexName(indexName)
          .build()).index().indexArn();
      for (String resourceArn : List.of(vectorBucketArn, indexArn)) {
        vectorsClient.tagResource(b -> b.resourceArn(resourceArn).tags(Map.of("env", "test", "team", "search")));
        vectorsClient.untagResource(b -> b.resourceArn(resourceArn).tagKeys("team"));
        vectorsClient.listTagsForResource(b -> b.resourceArn(resourceArn));
      }

      // Cleanup operations
      vectorsClient.deleteVectors(DeleteVectorsRequest.builder()
          .vectorBucketName(vectorBucketName)
          .indexName(indexName)
          .keys("vector1")
          .build());

      vectorsClient.deleteIndex(DeleteIndexRequest.builder()
          .vectorBucketName(vectorBucketName)
          .indexName(indexName)
          .build());

      vectorsClient.deleteVectorBucket(DeleteVectorBucketRequest.builder()
          .vectorBucketName(vectorBucketName)
          .build());

    } catch (Exception e) {
      // Expected for some operations in development
      System.err.println("S3 Vectors operation failed (expected): " + e.getMessage());
    }
  }

  /**
   * Collect reachability metadata container.
   */
  static class CollectReachabilityMetadataContainer extends GenericContainer<CollectReachabilityMetadataContainer> {
    CollectReachabilityMetadataContainer(String image) {
      super(DockerImageName.parse(image));
      this.waitingFor(Wait.forLogMessage("^.{1,}LocalS3 started.\n$", 1));
    }

    CollectReachabilityMetadataContainer port(int port) {
      super.addFixedExposedPort(port, 29090);
      return this;
    }

  }

}
