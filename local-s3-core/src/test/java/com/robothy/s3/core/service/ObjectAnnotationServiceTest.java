package com.robothy.s3.core.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.robothy.s3.core.event.S3Change;
import com.robothy.s3.core.event.S3ChangeType;
import com.robothy.s3.core.exception.LocalS3Exception;
import com.robothy.s3.core.exception.MethodNotAllowedException;
import com.robothy.s3.core.exception.ObjectNotExistException;
import com.robothy.s3.core.exception.S3ErrorCode;
import com.robothy.s3.core.exception.TotalSizeExceedException;
import com.robothy.s3.core.model.ObjectLockMode;
import com.robothy.s3.core.model.answers.CopyObjectAns;
import com.robothy.s3.core.model.answers.ListObjectAnnotationsAns;
import com.robothy.s3.core.model.answers.ObjectAnnotationAns;
import com.robothy.s3.core.model.answers.PutObjectAns;
import com.robothy.s3.core.model.internal.CustomerEncryption;
import com.robothy.s3.core.model.internal.ObjectLock;
import com.robothy.s3.core.model.internal.ServerSideEncryption;
import com.robothy.s3.core.model.request.CopyObjectOptions;
import com.robothy.s3.core.model.request.ListObjectAnnotationsOptions;
import com.robothy.s3.core.model.request.PutObjectAnnotationOptions;
import com.robothy.s3.core.model.request.PutObjectOptions;
import com.robothy.s3.core.model.request.RequestChecksum;
import com.robothy.s3.core.service.manager.LocalS3Manager;
import com.robothy.s3.datatypes.enums.CheckSumAlgorithm;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class ObjectAnnotationServiceTest extends LocalS3ServiceTestBase {

  private static final String BUCKET = "annotated";

  @MethodSource("localS3Managers")
  @ParameterizedTest
  void putsGetsListsAndDeletes(LocalS3Manager manager) {
    List<S3Change> changes = new CopyOnWriteArrayList<>();
    manager.addChangeListener(changes::add);
    ObjectService objects = manager.objectService();
    manager.bucketService().createBucket(BUCKET);
    PutObjectAns object = put(objects, "k", "content");
    changes.clear();

    ObjectAnnotationAns put = objects.putObjectAnnotation(BUCKET, "k", annotation("名前_1.v-2", "{\"a\":1}"));
    assertNull(put.getVersionId());
    assertEquals(ServerSideEncryption.AES256, put.getServerSideEncryption());
    assertEquals(32, put.getAnnotation().getEtag().length());
    assertEquals(CheckSumAlgorithm.CRC64NVME, put.getAnnotation().getChecksum().getAlgorithm());
    assertEquals(7, put.getAnnotation().getSize());
    assertEquals(List.of(S3Change.objectVersion(S3ChangeType.OBJECT_ANNOTATION_PUT, "PutObjectAnnotation", BUCKET,
        "k", null, 7, object.getEtag())), changes);
    assertEquals("s3:ObjectAnnotation:Put", changes.getFirst().s3EventName());

    ObjectAnnotationAns get = objects.getObjectAnnotation(BUCKET, "k", null, "名前_1.v-2");
    assertEquals("{\"a\":1}", payload(get));
    assertEquals(put.getAnnotation().getEtag(), get.getAnnotation().getEtag());
    LocalS3Exception missing = assertThrows(LocalS3Exception.class,
        () -> objects.getObjectAnnotation(BUCKET, "k", null, "other"));
    assertEquals(S3ErrorCode.NoSuchAnnotation, missing.getS3ErrorCode());

    objects.putObjectAnnotation(BUCKET, "k", annotation("b", "2"));
    objects.putObjectAnnotation(BUCKET, "k", annotation("a", "1"));
    assertEquals(List.of("a", "b", "名前_1.v-2"), names(objects.listObjectAnnotations(BUCKET, "k",
        ListObjectAnnotationsOptions.builder().build())));

    changes.clear();
    objects.deleteObjectAnnotation(BUCKET, "k", null, "a", null, false);
    assertEquals(S3ChangeType.OBJECT_ANNOTATION_DELETED, changes.getFirst().type());
    assertEquals("s3:ObjectAnnotation:Delete", changes.getFirst().s3EventName());
    changes.clear();
    objects.deleteObjectAnnotation(BUCKET, "k", null, "a", null, false);
    assertEquals(List.of(), changes, "Deleting an annotation that isn't there changes nothing.");
    assertEquals(List.of("b", "名前_1.v-2"), names(objects.listObjectAnnotations(BUCKET, "k",
        ListObjectAnnotationsOptions.builder().build())));
  }

  @MethodSource("localS3Managers")
  @ParameterizedTest
  void paginatesByNameWithinAPrefix(LocalS3Manager manager) {
    ObjectService objects = manager.objectService();
    manager.bucketService().createBucket(BUCKET);
    put(objects, "k", "content");
    for (String name : List.of("a", "p1", "p2", "p3", "p4", "q")) {
      objects.putObjectAnnotation(BUCKET, "k", annotation(name, name));
    }

    ListObjectAnnotationsAns first = objects.listObjectAnnotations(BUCKET, "k",
        ListObjectAnnotationsOptions.builder().prefix("p").maxResults(3).build());
    assertEquals(List.of("p1", "p2", "p3"), names(first));
    ListObjectAnnotationsAns second = objects.listObjectAnnotations(BUCKET, "k",
        ListObjectAnnotationsOptions.builder().prefix("p").maxResults(3)
            .continuationToken(first.getNextContinuationToken()).build());
    assertEquals(List.of("p4"), names(second));
    assertNull(second.getNextContinuationToken());

    ListObjectAnnotationsAns exact = objects.listObjectAnnotations(BUCKET, "k",
        ListObjectAnnotationsOptions.builder().prefix("p").maxResults(4).build());
    assertNull(exact.getNextContinuationToken(), "A page that ends with the last annotation has no next page.");

    for (int invalid : new int[] {0, 1001}) {
      assertEquals(S3ErrorCode.InvalidArgument, assertThrows(LocalS3Exception.class,
          () -> objects.listObjectAnnotations(BUCKET, "k", ListObjectAnnotationsOptions.builder()
              .maxResults(invalid).build())).getS3ErrorCode());
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "aws.x", "AWSx", "S3-x", "has space", "slash/", "٣"})
  void rejectsInvalidNames(String name) {
    LocalS3Manager manager = LocalS3Manager.createInMemoryS3Manager();
    manager.bucketService().createBucket(BUCKET);
    put(manager.objectService(), "k", "content");
    LocalS3Exception rejected = assertThrows(LocalS3Exception.class,
        () -> manager.objectService().putObjectAnnotation(BUCKET, "k", annotation(name, "v")));
    assertEquals(S3ErrorCode.InvalidAnnotationName, rejected.getS3ErrorCode());
  }

  @Test
  void rejectsInvalidPayloadsAndChecksums() {
    LocalS3Manager manager = LocalS3Manager.createInMemoryS3Manager();
    ObjectService objects = manager.objectService();
    manager.bucketService().createBucket(BUCKET);
    put(objects, "k", "content");

    assertEquals(S3ErrorCode.AnnotationNameTooLong, rejection(() -> objects.putObjectAnnotation(BUCKET, "k",
        annotation("é".repeat(257), "v"))));
    // 512 bytes of UTF-8.
    objects.putObjectAnnotation(BUCKET, "k", annotation("é".repeat(256), "v"));
    assertEquals(S3ErrorCode.InvalidRequest, rejection(() -> objects.putObjectAnnotation(BUCKET, "k",
        annotation("n", ""))));
    assertEquals(S3ErrorCode.EntityTooLarge, rejection(() -> objects.putObjectAnnotation(BUCKET, "k",
        annotation("n", "x".repeat(ObjectAnnotationService.MAX_PAYLOAD_BYTES + 1)))));
    objects.putObjectAnnotation(BUCKET, "k", annotation("n", "x".repeat(ObjectAnnotationService.MAX_PAYLOAD_BYTES)));
    assertEquals(S3ErrorCode.UnsupportedMediaType, rejection(() -> objects.putObjectAnnotation(BUCKET, "k",
        PutObjectAnnotationOptions.builder().name("n").payload(new byte[] {(byte) 0xFF}).build())));
    assertEquals(S3ErrorCode.BadDigest, rejection(() -> objects.putObjectAnnotation(BUCKET, "k",
        PutObjectAnnotationOptions.builder().name("n").payload("v".getBytes(StandardCharsets.UTF_8))
            .checksum(RequestChecksum.of(CheckSumAlgorithm.CRC32, "AAAAAA==")).build())));
    assertEquals(S3ErrorCode.BadDigest, rejection(() -> objects.putObjectAnnotation(BUCKET, "k",
        PutObjectAnnotationOptions.builder().name("n").payload("v".getBytes(StandardCharsets.UTF_8))
            .contentMd5("AAAAAAAAAAAAAAAAAAAAAA==").build())));
  }

  @Test
  void holdsAtMostAThousandAnnotations() {
    LocalS3Manager manager = LocalS3Manager.createInMemoryS3Manager();
    ObjectService objects = manager.objectService();
    manager.bucketService().createBucket(BUCKET);
    put(objects, "k", "content");
    for (int i = 0; i < ObjectAnnotationService.MAX_ANNOTATIONS; i++) {
      objects.putObjectAnnotation(BUCKET, "k", annotation("n" + i, "v"));
    }
    assertEquals(S3ErrorCode.AnnotationLimitExceeded, rejection(() -> objects.putObjectAnnotation(BUCKET, "k",
        annotation("new", "v"))));
    // Replacing one is no new annotation.
    objects.putObjectAnnotation(BUCKET, "k", annotation("n0", "replaced"));
    assertEquals(ObjectAnnotationService.MAX_ANNOTATIONS, objects.listObjectAnnotations(BUCKET, "k",
        ListObjectAnnotationsOptions.builder().build()).getAnnotations().size());
  }

  @Test
  void followsTheVersion() {
    LocalS3Manager manager = LocalS3Manager.createInMemoryS3Manager();
    ObjectService objects = manager.objectService();
    manager.bucketService().createBucket(BUCKET);
    manager.bucketService().setVersioningEnabled(BUCKET, true);
    String v1 = put(objects, "k", "one").getVersionId();
    assertEquals(v1, objects.putObjectAnnotation(BUCKET, "k", annotation("n", "v")).getVersionId());
    String v2 = put(objects, "k", "two").getVersionId();
    assertTrue(objects.listObjectAnnotations(BUCKET, "k", ListObjectAnnotationsOptions.builder().build())
        .getAnnotations().isEmpty());
    assertEquals("v", payload(objects.getObjectAnnotation(BUCKET, "k", v1, "n")));

    String marker = objects.deleteObject(BUCKET, "k").getVersionId();
    assertThrows(ObjectNotExistException.class, () -> objects.getObjectAnnotation(BUCKET, "k", null, "n"));
    assertThrows(MethodNotAllowedException.class,
        () -> objects.putObjectAnnotation(BUCKET, "k", PutObjectAnnotationOptions.builder().versionId(marker)
            .name("n").payload("v".getBytes(StandardCharsets.UTF_8)).build()));
    assertEquals("v", payload(objects.getObjectAnnotation(BUCKET, "k", v1, "n")));
    assertEquals(v2, objects.listObjectAnnotations(BUCKET, "k", ListObjectAnnotationsOptions.builder()
        .versionId(v2).build()).getVersionId());
  }

  @Test
  void copiesCopyThemUnlessExcludedOrEncryptedWithACustomerKey() {
    LocalS3Manager manager = LocalS3Manager.createInMemoryS3Manager();
    ObjectService objects = manager.objectService();
    manager.bucketService().createBucket(BUCKET);
    put(objects, "src", "content");
    objects.putObjectAnnotation(BUCKET, "src", annotation("n", "v"));

    objects.copyObject(BUCKET, "copy", CopyObjectOptions.builder().sourceBucket(BUCKET).sourceKey("src").build());
    assertEquals("v", payload(objects.getObjectAnnotation(BUCKET, "copy", null, "n")));
    // The copy has annotations of its own.
    objects.putObjectAnnotation(BUCKET, "copy", annotation("n", "changed"));
    assertEquals("v", payload(objects.getObjectAnnotation(BUCKET, "src", null, "n")));

    objects.copyObject(BUCKET, "excluded", CopyObjectOptions.builder().sourceBucket(BUCKET).sourceKey("src")
        .annotationDirective(CopyObjectOptions.AnnotationDirective.EXCLUDE).build());
    assertTrue(objects.listObjectAnnotations(BUCKET, "excluded", ListObjectAnnotationsOptions.builder().build())
        .getAnnotations().isEmpty());

    CustomerEncryption key = new CustomerEncryption(CustomerEncryption.AES256, "bWQ1");
    objects.copyObject(BUCKET, "sse-c", CopyObjectOptions.builder().sourceBucket(BUCKET).sourceKey("src")
        .customerEncryption(key).build());
    assertTrue(objects.listObjectAnnotations(BUCKET, "sse-c", ListObjectAnnotationsOptions.builder().build())
        .getAnnotations().isEmpty());
    assertEquals(S3ErrorCode.InvalidRequest, rejection(() -> objects.putObjectAnnotation(BUCKET, "sse-c",
        annotation("n", "v"))));
  }

  @Test
  void aCopyOntoItselfThatExcludesThemDropsThemAll() {
    LocalS3Manager manager = LocalS3Manager.createInMemoryS3Manager();
    ObjectService objects = manager.objectService();
    manager.bucketService().createBucket(BUCKET, null, true);
    PutObjectAns annotated = put(objects, "k", "content");
    objects.putObjectAnnotation(BUCKET, "k", annotation("a", "1"));
    objects.putObjectAnnotation(BUCKET, "k", annotation("b", "2"));

    // Copying the annotations onto the object they come from changes nothing.
    assertEquals(S3ErrorCode.InvalidRequest, rejection(() -> objects.copyObject(BUCKET, "k", CopyObjectOptions
        .builder().sourceBucket(BUCKET).sourceKey("k")
        .annotationDirective(CopyObjectOptions.AnnotationDirective.COPY).build())));

    CopyObjectAns bare = objects.copyObject(BUCKET, "k", CopyObjectOptions.builder().sourceBucket(BUCKET)
        .sourceKey("k").annotationDirective(CopyObjectOptions.AnnotationDirective.EXCLUDE).build());
    assertEquals(annotated.getEtag(), bare.getEtag());
    ListObjectAnnotationsAns current = objects.listObjectAnnotations(BUCKET, "k",
        ListObjectAnnotationsOptions.builder().build());
    assertEquals(bare.getVersionId(), current.getVersionId());
    assertTrue(current.getAnnotations().isEmpty());
    // The version copied keeps its annotations.
    assertEquals(2, objects.listObjectAnnotations(BUCKET, "k", ListObjectAnnotationsOptions.builder()
        .versionId(annotated.getVersionId()).build()).getAnnotations().size());
  }

  @Test
  void objectLockProtectsTheAnnotationsOfAVersion() {
    LocalS3Manager manager = LocalS3Manager.createInMemoryS3Manager();
    ObjectService objects = manager.objectService();
    manager.bucketService().createBucket(BUCKET, null, true);
    long inOneDay = Instant.now().plus(Duration.ofDays(1)).toEpochMilli();
    String version = objects.putObject(BUCKET, "k", content("content")
        .objectLock(new ObjectLock(ObjectLockMode.GOVERNANCE, inOneDay, null)).build()).getVersionId();
    objects.putObjectAnnotation(BUCKET, "k", annotation("n", "v"));

    assertEquals(S3ErrorCode.AccessDenied, rejection(() -> objects.deleteObjectAnnotation(BUCKET, "k", version, "n",
        null, false)));
    // A put isn't held back, like in Amazon S3: it replaces the annotation of the same name.
    objects.putObjectAnnotation(BUCKET, "k", annotation("n", "replaced"));
    assertEquals("replaced", payload(objects.getObjectAnnotation(BUCKET, "k", version, "n")));
    objects.deleteObjectAnnotation(BUCKET, "k", version, "n", null, true);
    assertTrue(objects.listObjectAnnotations(BUCKET, "k", ListObjectAnnotationsOptions.builder().build())
        .getAnnotations().isEmpty());
  }

  @Test
  void persisted() throws Exception {
    Path dataPath = Files.createTempDirectory("annotations");
    dataPath.toFile().deleteOnExit();
    LocalS3Manager manager = LocalS3Manager.createFileSystemS3Manager(dataPath);
    manager.bucketService().createBucket(BUCKET);
    put(manager.objectService(), "k", "content");
    manager.objectService().putObjectAnnotation(BUCKET, "k", annotation("n", "持久化"));
    manager.objectService().putObjectAnnotation(BUCKET, "k", annotation("deleted", "v"));
    manager.objectService().deleteObjectAnnotation(BUCKET, "k", null, "deleted", null, false);

    ObjectService restarted = LocalS3Manager.createFileSystemS3Manager(dataPath).objectService();
    ObjectAnnotationAns get = restarted.getObjectAnnotation(BUCKET, "k", null, "n");
    assertEquals("持久化", payload(get));
    assertEquals(9, get.getAnnotation().getSize());
    assertEquals(List.of("n"), names(restarted.listObjectAnnotations(BUCKET, "k",
        ListObjectAnnotationsOptions.builder().build())));
  }

  /**
   * The payloads are stored content: they count against the budget of an {@code IN_MEMORY} service, and are freed when
   * the annotation is replaced or deleted, or its version is overwritten or deleted.
   */
  @Test
  void payloadsAreStoredContentWithinTheBudget() {
    LocalS3Manager manager = LocalS3Manager.createInMemoryS3Manager(null, false, 3000);
    ObjectService objects = manager.objectService();
    manager.bucketService().createBucket(BUCKET);
    put(objects, "k", "content");
    String kib = "x".repeat(1024);
    objects.putObjectAnnotation(BUCKET, "k", annotation("a", kib));
    objects.putObjectAnnotation(BUCKET, "k", annotation("b", kib));
    assertThrows(TotalSizeExceedException.class, () -> objects.putObjectAnnotation(BUCKET, "k", annotation("c", kib)));
    assertEquals(List.of("a", "b"), names(objects.listObjectAnnotations(BUCKET, "k",
        ListObjectAnnotationsOptions.builder().build())));

    // A replaced or deleted payload is freed, so the budget takes another one.
    objects.putObjectAnnotation(BUCKET, "k", annotation("b", "small"));
    objects.putObjectAnnotation(BUCKET, "k", annotation("c", kib));
    objects.deleteObjectAnnotation(BUCKET, "k", null, "a", null, false);
    objects.putObjectAnnotation(BUCKET, "k", annotation("d", kib));
    assertEquals(kib, payload(objects.getObjectAnnotation(BUCKET, "k", null, "d")));

    // So is the payload of an overwritten version, and a copy needs room for payloads of its own.
    put(objects, "k", "overwritten");
    objects.putObjectAnnotation(BUCKET, "k", annotation("a", kib));
    objects.putObjectAnnotation(BUCKET, "k", annotation("b", kib));
    assertThrows(TotalSizeExceedException.class, () -> objects.copyObject(BUCKET, "copy",
        CopyObjectOptions.builder().sourceBucket(BUCKET).sourceKey("k").build()));
    objects.deleteObject(BUCKET, "k");
    put(objects, "k", "content");
    objects.putObjectAnnotation(BUCKET, "k", annotation("a", kib));
    objects.copyObject(BUCKET, "copy", CopyObjectOptions.builder().sourceBucket(BUCKET).sourceKey("k").build());
    objects.deleteObject(BUCKET, "k");
    assertEquals(kib, payload(objects.getObjectAnnotation(BUCKET, "copy", null, "a")));
  }

  @Test
  void aRejectedPutLeavesNoPayloadBehind() throws Exception {
    Path dataPath = Files.createTempDirectory("annotations");
    dataPath.toFile().deleteOnExit();
    LocalS3Manager manager = LocalS3Manager.createFileSystemS3Manager(dataPath);
    manager.bucketService().createBucket(BUCKET);
    put(manager.objectService(), "k", "content");
    long files = contentFiles(dataPath);

    assertEquals(S3ErrorCode.PreconditionFailed, rejection(() -> manager.objectService().putObjectAnnotation(BUCKET,
        "k", PutObjectAnnotationOptions.builder().name("n").payload("v".getBytes(StandardCharsets.UTF_8))
            .objectIfMatch("\"other\"").build())));
    assertEquals(files, contentFiles(dataPath));

    manager.objectService().putObjectAnnotation(BUCKET, "k", annotation("n", "v"));
    assertEquals(files + 1, contentFiles(dataPath));
    manager.objectService().putObjectAnnotation(BUCKET, "k", annotation("n", "replaced"));
    assertEquals(files + 1, contentFiles(dataPath));
    manager.objectService().deleteObject(BUCKET, "k");
    assertEquals(files - 1, contentFiles(dataPath));
  }

  private static long contentFiles(Path dataPath) throws Exception {
    try (var files = Files.walk(dataPath.resolve(".storage"))) {
      return files.filter(Files::isRegularFile)
          .filter(file -> !file.getFileName().toString().startsWith("."))
          .count();
    }
  }

  private static String payload(ObjectAnnotationAns ans) {
    return new String(ans.getPayload(), StandardCharsets.UTF_8);
  }

  private static S3ErrorCode rejection(org.junit.jupiter.api.function.Executable request) {
    return assertThrows(LocalS3Exception.class, request).getS3ErrorCode();
  }

  private static PutObjectAnnotationOptions annotation(String name, String payload) {
    return PutObjectAnnotationOptions.builder().name(name).payload(payload.getBytes(StandardCharsets.UTF_8)).build();
  }

  private static List<String> names(ListObjectAnnotationsAns ans) {
    return ans.getAnnotations().stream().map(ListObjectAnnotationsAns.Entry::name).toList();
  }

  private static PutObjectAns put(ObjectService objects, String key, String content) {
    return objects.putObject(BUCKET, key, content(content).build());
  }

  private static PutObjectOptions.PutObjectOptionsBuilder content(String content) {
    byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
    return PutObjectOptions.builder().content(new ByteArrayInputStream(bytes)).size(bytes.length);
  }

}
