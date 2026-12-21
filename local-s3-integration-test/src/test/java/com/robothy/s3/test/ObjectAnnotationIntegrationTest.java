package com.robothy.s3.test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.robothy.s3.jupiter.LocalS3;
import com.robothy.s3.rest.bootstrap.LocalS3Mode;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.AnnotationDirective;
import software.amazon.awssdk.services.s3.model.AnnotationEntry;
import software.amazon.awssdk.services.s3.model.AnnotationNameTooLongException;
import software.amazon.awssdk.services.s3.model.BucketVersioningStatus;
import software.amazon.awssdk.services.s3.model.ChecksumAlgorithm;
import software.amazon.awssdk.services.s3.model.ChecksumMode;
import software.amazon.awssdk.services.s3.model.GetObjectAnnotationResponse;
import software.amazon.awssdk.services.s3.model.InvalidAnnotationNameException;
import software.amazon.awssdk.services.s3.model.ListObjectAnnotationsResponse;
import software.amazon.awssdk.services.s3.model.NoSuchAnnotationException;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectAnnotationResponse;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.UnsupportedMediaTypeException;

class ObjectAnnotationIntegrationTest {

  private static final String BUCKET = "annotated";

  @LocalS3(buckets = BUCKET)
  @Test
  void putGetListDelete(S3Client s3) {
    PutObjectResponse object = s3.putObject(b -> b.bucket(BUCKET).key("report.csv"), RequestBody.fromString("a,b"));

    PutObjectAnnotationResponse put = s3.putObjectAnnotation(b -> b.bucket(BUCKET).key("report.csv")
        .annotationName("summary").checksumAlgorithm(ChecksumAlgorithm.CRC32_C),
        RequestBody.fromString("{\"rows\":1,\"note\":\"多语言\"}"));
    assertEquals("report.csv", put.key());
    assertEquals("summary", put.annotationName());
    assertEquals(Etags.md5("{\"rows\":1,\"note\":\"多语言\"}"), put.eTag());
    assertEquals("AES256", put.serverSideEncryptionAsString());
    assertEquals(Checksums.crc32c("{\"rows\":1,\"note\":\"多语言\"}"),
        put.checksumCRC32C());
    assertNull(put.objectVersionId());

    ResponseBytes<GetObjectAnnotationResponse> get = s3.getObjectAnnotationAsBytes(b -> b.bucket(BUCKET)
        .key("report.csv").annotationName("summary"));
    assertEquals("{\"rows\":1,\"note\":\"多语言\"}", get.asUtf8String());
    assertEquals(put.eTag(), get.response().eTag());
    assertEquals(get.asByteArray().length, get.response().contentLength());
    assertNotNull(get.response().lastModified());
    // Only answered with x-amz-checksum-mode: ENABLED.
    assertNull(get.response().checksumCRC32C());
    assertEquals(put.checksumCRC32C(), s3.getObjectAnnotationAsBytes(b -> b.bucket(BUCKET).key("report.csv")
        .annotationName("summary").checksumMode(ChecksumMode.ENABLED)).response().checksumCRC32C());

    // A put of the same name replaces the annotation, and the object is unchanged.
    s3.putObjectAnnotation(b -> b.bucket(BUCKET).key("report.csv").annotationName("summary"),
        RequestBody.fromString("v2"));
    assertEquals("v2", s3.getObjectAnnotationAsBytes(b -> b.bucket(BUCKET).key("report.csv")
        .annotationName("summary")).asUtf8String());
    assertEquals(object.eTag(), s3.headObject(b -> b.bucket(BUCKET).key("report.csv")).eTag());

    s3.putObjectAnnotation(b -> b.bucket(BUCKET).key("report.csv").annotationName("lineage")
        .checksumAlgorithm(ChecksumAlgorithm.SHA256), RequestBody.fromString("from: raw.csv"));
    ListObjectAnnotationsResponse list = s3.listObjectAnnotations(b -> b.bucket(BUCKET).key("report.csv"));
    assertEquals(List.of("lineage", "summary"), list.annotations().stream().map(AnnotationEntry::annotationName)
        .toList());
    assertEquals(2, list.annotationCount());
    assertEquals(BUCKET, list.bucket());
    assertEquals("report.csv", list.key());
    AnnotationEntry lineage = list.annotations().getFirst();
    assertEquals(13L, lineage.size());
    assertEquals(Etags.md5("from: raw.csv"), lineage.eTag());
    assertEquals(List.of(ChecksumAlgorithm.SHA256), lineage.checksumAlgorithm());
    assertNotNull(lineage.lastModified());
    assertNull(list.nextContinuationToken());

    s3.deleteObjectAnnotation(b -> b.bucket(BUCKET).key("report.csv").annotationName("summary"));
    assertThrows(NoSuchAnnotationException.class, () -> s3.getObjectAnnotationAsBytes(b -> b.bucket(BUCKET)
        .key("report.csv").annotationName("summary")));
    // Deleting it again succeeds.
    s3.deleteObjectAnnotation(b -> b.bucket(BUCKET).key("report.csv").annotationName("summary"));
    assertEquals(1, s3.listObjectAnnotations(b -> b.bucket(BUCKET).key("report.csv")).annotations().size());

    // The object is untouched by all of it.
    assertEquals("a,b", s3.getObjectAsBytes(b -> b.bucket(BUCKET).key("report.csv")).asUtf8String());
  }

  @LocalS3(buckets = BUCKET)
  @Test
  void paginates(S3Client s3) {
    s3.putObject(b -> b.bucket(BUCKET).key("k"), RequestBody.fromString("x"));
    IntStream.range(0, 7).forEach(i -> s3.putObjectAnnotation(b -> b.bucket(BUCKET).key("k")
        .annotationName("note-" + i), RequestBody.fromString("v" + i)));
    s3.putObjectAnnotation(b -> b.bucket(BUCKET).key("k").annotationName("other"), RequestBody.fromString("o"));

    ListObjectAnnotationsResponse first = s3.listObjectAnnotations(b -> b.bucket(BUCKET).key("k")
        .annotationPrefix("note-").maxAnnotationResults(3));
    assertEquals(List.of("note-0", "note-1", "note-2"), names(first));
    assertEquals(3, first.maxAnnotationResults());
    assertEquals("note-", first.annotationPrefix());
    assertNotNull(first.nextContinuationToken());

    List<String> all = s3.listObjectAnnotationsPaginator(b -> b.bucket(BUCKET).key("k")
            .annotationPrefix("note-").maxAnnotationResults(3)).stream()
        .flatMap(page -> page.annotations().stream())
        .map(AnnotationEntry::annotationName)
        .toList();
    assertEquals(IntStream.range(0, 7).mapToObj(i -> "note-" + i).toList(), all);

    S3Exception invalid = assertThrows(S3Exception.class, () -> s3.listObjectAnnotations(b -> b.bucket(BUCKET)
        .key("k").maxAnnotationResults(1001)));
    assertEquals(400, invalid.statusCode());
    assertEquals("InvalidArgument", invalid.awsErrorDetails().errorCode());
  }

  @LocalS3(buckets = BUCKET)
  @Test
  void rejectsWhatAmazonS3Rejects(S3Client s3) {
    s3.putObject(b -> b.bucket(BUCKET).key("k"), RequestBody.fromString("x"));

    assertThrows(InvalidAnnotationNameException.class, () -> s3.putObjectAnnotation(b -> b.bucket(BUCKET).key("k")
        .annotationName("aws-reserved"), RequestBody.fromString("v")));
    assertThrows(InvalidAnnotationNameException.class, () -> s3.putObjectAnnotation(b -> b.bucket(BUCKET).key("k")
        .annotationName("has space"), RequestBody.fromString("v")));
    assertThrows(AnnotationNameTooLongException.class, () -> s3.putObjectAnnotation(b -> b.bucket(BUCKET).key("k")
        .annotationName("n".repeat(513)), RequestBody.fromString("v")));
    assertThrows(UnsupportedMediaTypeException.class, () -> s3.putObjectAnnotation(b -> b.bucket(BUCKET).key("k")
        .annotationName("binary"), RequestBody.fromBytes(new byte[] {(byte) 0xC3, (byte) 0x28})));
    S3Exception tooLarge = assertThrows(S3Exception.class, () -> s3.putObjectAnnotation(b -> b.bucket(BUCKET)
        .key("k").annotationName("large"), RequestBody.fromString("x".repeat(1024 * 1024 + 1))));
    assertEquals("EntityTooLarge", tooLarge.awsErrorDetails().errorCode());
    assertThrows(NoSuchKeyException.class, () -> s3.putObjectAnnotation(b -> b.bucket(BUCKET).key("missing")
        .annotationName("n"), RequestBody.fromString("v")));

    S3Exception conflict = assertThrows(S3Exception.class, () -> s3.putObjectAnnotation(b -> b.bucket(BUCKET)
        .key("k").annotationName("n").objectIfMatch("\"0123\""), RequestBody.fromString("v")));
    assertEquals(412, conflict.statusCode());
    String etag = s3.headObject(b -> b.bucket(BUCKET).key("k")).eTag();
    s3.putObjectAnnotation(b -> b.bucket(BUCKET).key("k").annotationName("n").objectIfMatch(etag),
        RequestBody.fromString("v"));

    // Only the annotation that was valid was stored.
    assertEquals(List.of("n"), names(s3.listObjectAnnotations(b -> b.bucket(BUCKET).key("k"))));
  }

  @LocalS3(versionedBuckets = BUCKET)
  @Test
  void annotationsBelongToAVersion(S3Client s3) {
    String v1 = s3.putObject(b -> b.bucket(BUCKET).key("k"), RequestBody.fromString("one")).versionId();
    PutObjectAnnotationResponse put = s3.putObjectAnnotation(b -> b.bucket(BUCKET).key("k").annotationName("n"),
        RequestBody.fromString("of v1"));
    assertEquals(v1, put.objectVersionId());

    String v2 = s3.putObject(b -> b.bucket(BUCKET).key("k"), RequestBody.fromString("two")).versionId();
    // A new version starts without the annotations of the previous one.
    assertTrue(s3.listObjectAnnotations(b -> b.bucket(BUCKET).key("k")).annotations().isEmpty());
    assertEquals(v2, s3.listObjectAnnotations(b -> b.bucket(BUCKET).key("k")).objectVersionId());
    assertEquals("of v1", s3.getObjectAnnotationAsBytes(b -> b.bucket(BUCKET).key("k").versionId(v1)
        .annotationName("n")).asUtf8String());

    // A delete marker keeps the annotations of the versions underneath.
    s3.deleteObject(b -> b.bucket(BUCKET).key("k"));
    assertThrows(NoSuchKeyException.class, () -> s3.listObjectAnnotations(b -> b.bucket(BUCKET).key("k")));
    assertEquals(1, s3.listObjectAnnotations(b -> b.bucket(BUCKET).key("k").versionId(v1)).annotations().size());

    // Deleting the version deletes its annotations.
    s3.deleteObject(b -> b.bucket(BUCKET).key("k").versionId(v1));
    assertThrows(S3Exception.class, () -> s3.listObjectAnnotations(b -> b.bucket(BUCKET).key("k").versionId(v1)));
  }

  @LocalS3(buckets = BUCKET)
  @Test
  void copiesCopyAnnotationsUnlessExcluded(S3Client s3) {
    s3.putObject(b -> b.bucket(BUCKET).key("src"), RequestBody.fromString("x"));
    s3.putObjectAnnotation(b -> b.bucket(BUCKET).key("src").annotationName("n"), RequestBody.fromString("v"));

    s3.copyObject(b -> b.sourceBucket(BUCKET).sourceKey("src").destinationBucket(BUCKET).destinationKey("copy"));
    assertEquals("v", s3.getObjectAnnotationAsBytes(b -> b.bucket(BUCKET).key("copy").annotationName("n"))
        .asUtf8String());

    s3.copyObject(b -> b.sourceBucket(BUCKET).sourceKey("src").destinationBucket(BUCKET).destinationKey("bare")
        .annotationDirective(AnnotationDirective.EXCLUDE));
    assertTrue(s3.listObjectAnnotations(b -> b.bucket(BUCKET).key("bare")).annotations().isEmpty());

    // An overwrite drops them.
    s3.putObject(b -> b.bucket(BUCKET).key("copy"), RequestBody.fromString("y"));
    assertTrue(s3.listObjectAnnotations(b -> b.bucket(BUCKET).key("copy")).annotations().isEmpty());
  }

  @LocalS3(buckets = BUCKET)
  @Test
  void aCopyOntoItselfThatExcludesAnnotationsDropsThemAll(S3Client s3) {
    s3.putObject(b -> b.bucket(BUCKET).key("k"), RequestBody.fromString("x"));
    s3.putObjectAnnotation(b -> b.bucket(BUCKET).key("k").annotationName("a"), RequestBody.fromString("1"));
    s3.putObjectAnnotation(b -> b.bucket(BUCKET).key("k").annotationName("b"), RequestBody.fromString("2"));

    S3Exception e = assertThrows(S3Exception.class, () -> s3.copyObject(b -> b.sourceBucket(BUCKET).sourceKey("k")
        .destinationBucket(BUCKET).destinationKey("k").annotationDirective(AnnotationDirective.COPY)));
    assertEquals(400, e.statusCode());
    assertEquals("InvalidRequest", e.awsErrorDetails().errorCode());

    s3.copyObject(b -> b.sourceBucket(BUCKET).sourceKey("k").destinationBucket(BUCKET).destinationKey("k")
        .annotationDirective(AnnotationDirective.EXCLUDE));
    assertTrue(s3.listObjectAnnotations(b -> b.bucket(BUCKET).key("k")).annotations().isEmpty());
    assertEquals("x", s3.getObjectAsBytes(b -> b.bucket(BUCKET).key("k")).asUtf8String());
  }

  @LocalS3(buckets = BUCKET, mode = LocalS3Mode.PERSISTENCE,
      dataPathSupplier = ObjectIntegrationTest.TempDataPathSupplier.class)
  @Test
  void persisted(S3Client s3) {
    s3.putObject(b -> b.bucket(BUCKET).key("k"), RequestBody.fromString("x"));
    byte[] payload = "持久化".getBytes(StandardCharsets.UTF_8);
    s3.putObjectAnnotation(b -> b.bucket(BUCKET).key("k").annotationName("n"), RequestBody.fromBytes(payload));
    assertArrayEquals(payload, s3.getObjectAnnotationAsBytes(b -> b.bucket(BUCKET).key("k").annotationName("n"))
        .asByteArray());
  }

  private static List<String> names(ListObjectAnnotationsResponse response) {
    return response.annotations().stream().map(AnnotationEntry::annotationName).toList();
  }

}
