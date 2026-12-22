package com.robothy.s3.core.service;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import com.robothy.s3.core.exception.LocalS3Exception;
import com.robothy.s3.core.exception.ObjectNotExistException;
import com.robothy.s3.core.exception.S3ErrorCode;
import com.robothy.s3.core.model.answers.DeleteObjectAns;
import com.robothy.s3.core.model.internal.ObjectMetadata;
import com.robothy.s3.core.model.request.GetObjectOptions;
import com.robothy.s3.core.model.request.PutObjectOptions;
import com.robothy.s3.core.service.manager.LocalS3Manager;
import com.robothy.s3.datatypes.ObjectIdentifier;
import com.robothy.s3.datatypes.request.DeleteObjectsRequest;
import com.robothy.s3.datatypes.response.DeleteResult;
import com.robothy.s3.datatypes.response.S3Error;
import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

class DeleteObjectsServiceTest extends LocalS3ServiceTestBase {

  @MethodSource("localS3Services")
  @ParameterizedTest
  void testDeleteObjects(BucketService bucketService, ObjectService objectService) {
    String bucketName = "my-bucket";
    bucketService.createBucket(bucketName);
    // Bucket versioning is suspended.
    bucketService.setVersioningEnabled(bucketName, Boolean.FALSE);

    List<ObjectIdentifier> objectsToDelete = List.of(
        new ObjectIdentifier("a.txt", "123"),
        new ObjectIdentifier("b.txt", null)
    );
    DeleteObjectsRequest request1 = new DeleteObjectsRequest(objectsToDelete, false);

    List<Object> results = objectService.deleteObjects(bucketName, request1);

    // A version of a key that holds none is reported as deleted, like Amazon S3 reports it.
    assertInstanceOf(DeleteResult.Deleted.class, results.get(0));
    DeleteResult.Deleted deletedVersion = (DeleteResult.Deleted) results.get(0);
    assertEquals("a.txt", deletedVersion.key());
    assertEquals("123", deletedVersion.versionId());

    assertInstanceOf(DeleteResult.Deleted.class, results.get(1));
    DeleteResult.Deleted deleted = (DeleteResult.Deleted) results.get(1);
    assertTrue(deleted.deleteMarker());
    assertEquals(ObjectMetadata.NULL_VERSION, deleted.deleteMarkerVersionId());

    DeleteObjectsRequest request2 = new DeleteObjectsRequest(objectsToDelete, true);
    List<Object> results2 = objectService.deleteObjects(bucketName, request2);
    assertEquals(0, results2.size());
  }

  @MethodSource("localS3Services")
  @ParameterizedTest
  void testDeleteObjectsFromUnVersionedBucket(BucketService bucketService, ObjectService objectService) {
    String bucketName = "my-bucket";
    bucketService.createBucket(bucketName);

    List<Object> results = objectService.deleteObjects(bucketName, new DeleteObjectsRequest(List.of(
        new ObjectIdentifier("a.txt", "null"),
        new ObjectIdentifier("a.txt", "123"),
        new ObjectIdentifier("b.txt", "123")
    ), false));

    DeleteResult.Deleted deleted = assertInstanceOf(DeleteResult.Deleted.class, results.get(0));
    assertEquals("a.txt", deleted.key());
    assertEquals(ObjectMetadata.NULL_VERSION, deleted.versionId());
    assertFalse(deleted.deleteMarker());
    assertNull(deleted.deleteMarkerVersionId());

    // A version ID other than null names no version, so it deletes nothing, like DeleteObject.
    for (int i = 1; i < 3; i++) {
      DeleteResult.Deleted noop = assertInstanceOf(DeleteResult.Deleted.class, results.get(i));
      assertEquals("123", noop.versionId());
      assertFalse(noop.deleteMarker());
    }


    objectService.putObject(bucketName, "a.txt", PutObjectOptions.builder()
        .content(new ByteArrayInputStream("Hello".getBytes()))
        .contentType("plain.text")
        .size(5)
        .build());
    List<Object> results1 = objectService.deleteObjects(bucketName, new DeleteObjectsRequest(List.of(
        new ObjectIdentifier("a.txt", null)
    ), false));
    assertEquals(1, results1.size());
    DeleteResult.Deleted deleted1 = assertInstanceOf(DeleteResult.Deleted.class, results1.get(0));
    assertEquals("a.txt", deleted1.key());
    assertNull(deleted1.versionId());
    assertFalse(deleted1.deleteMarker());
    assertNull(deleted1.deleteMarkerVersionId());
    assertDoesNotThrow(() -> bucketService.deleteBucket(bucketName));
  }

  /**
   * Like Amazon S3, a request deletes at most 1000 objects, and at least one, each named by its key: any other request
   * is rejected with {@code MalformedXML} as a whole, before an object is deleted.
   */
  @MethodSource("localS3Services")
  @ParameterizedTest
  void rejectsRequestsWithoutObjectsOrKeysOrWithMoreThan1000(BucketService bucketService, ObjectService objectService) {
    String bucketName = "my-bucket";
    bucketService.createBucket(bucketName);
    objectService.putObject(bucketName, "a.txt", PutObjectOptions.builder()
        .content(new ByteArrayInputStream("Hello".getBytes()))
        .size(5)
        .build());

    List<ObjectIdentifier> tooMany = IntStream.rangeClosed(0, DeleteObjectsService.MAX_OBJECTS)
        .mapToObj(i -> new ObjectIdentifier(i == 0 ? "a.txt" : "key-" + i, null))
        .toList();
    for (DeleteObjectsRequest request : List.of(new DeleteObjectsRequest(tooMany, false),
        new DeleteObjectsRequest(List.of(), false), new DeleteObjectsRequest(null, true),
        new DeleteObjectsRequest(List.of(new ObjectIdentifier("a.txt", null), new ObjectIdentifier(null, null)), false),
        new DeleteObjectsRequest(List.of(new ObjectIdentifier("a.txt", null), new ObjectIdentifier("", null)), false),
        new DeleteObjectsRequest(Arrays.asList(new ObjectIdentifier("a.txt", null), null), false))) {
      LocalS3Exception rejected = assertThrows(LocalS3Exception.class,
          () -> objectService.deleteObjects(bucketName, request));
      assertEquals(S3ErrorCode.MalformedXML, rejected.getS3ErrorCode());
    }
    assertDoesNotThrow(() -> objectService.headObject(bucketName, "a.txt", GetObjectOptions.builder().build()), "Nothing is deleted.");

    List<Object> results = objectService.deleteObjects(bucketName,
        new DeleteObjectsRequest(tooMany.subList(0, DeleteObjectsService.MAX_OBJECTS), false));
    assertEquals(DeleteObjectsService.MAX_OBJECTS, results.size());
    assertTrue(results.stream().allMatch(DeleteResult.Deleted.class::isInstance));
  }

  /**
   * An object that is rejected with an S3 error is reported as an error of its own, and the other objects are still
   * deleted.
   */
  @Test
  void reportsARejectedObjectAsAnErrorOfItsOwn() {
    DeleteObjectsService service = service();
    doThrow(new ObjectNotExistException("missing.txt"))
        .when(service).deleteObject("my-bucket", "missing.txt", "v1");

    List<Object> results = service.deleteObjects("my-bucket", new DeleteObjectsRequest(List.of(
        new ObjectIdentifier("missing.txt", "v1"),
        new ObjectIdentifier("ok.txt", null)), false));

    S3Error notFound = assertInstanceOf(S3Error.class, results.get(0));
    assertEquals(S3ErrorCode.NoSuchKey.code(), notFound.code());
    assertEquals("v1", notFound.versionId());
    assertEquals("ok.txt", assertInstanceOf(DeleteResult.Deleted.class, results.get(1)).key());
  }

  /**
   * An unexpected exception may leave the metadata half changed, so it isn't reported as the error of an object, but
   * fails the request, so that the guard of the bucket rolls the change back.
   */
  @Test
  void failsTheRequestOnAnUnexpectedFailure() {
    DeleteObjectsService service = service();
    doThrow(new IllegalStateException("/data/.storage/12/34 is not writable"))
        .when(service).deleteObject("my-bucket", "broken.txt", null);

    assertThrows(IllegalStateException.class, () -> service.deleteObjects("my-bucket", new DeleteObjectsRequest(
        List.of(new ObjectIdentifier("broken.txt", null), new ObjectIdentifier("ok.txt", null)), false)));
    verify(service, never()).deleteObject(eq("my-bucket"), eq("ok.txt"), any());
  }

  /**
   * A {@code PERSISTENCE} service that fails a batch after it changed the metadata, of an earlier object and of the
   * failing one, persists neither change.
   */
  @Test
  void anUnexpectedFailureDeletesNoObjectOfAPersistenceService() throws Exception {
    Path localS3Path = Files.createTempDirectory("local-s3");
    localS3Path.toFile().deleteOnExit();
    LocalS3Manager manager = LocalS3Manager.createFileSystemS3Manager(localS3Path);
    String bucketName = "my-bucket";
    manager.bucketService().createBucket(bucketName);
    for (String key : List.of("ok.txt", "broken.txt")) {
      manager.objectService().putObject(bucketName, key, PutObjectOptions.builder()
          .content(new ByteArrayInputStream("Hello".getBytes()))
          .size(5)
          .build());
    }
    ObjectService objectService = spy(manager.objectService());
    doAnswer(invocation -> {
      invocation.callRealMethod();
      throw new IllegalStateException("The storage failed after the metadata changed.");
    }).when(objectService).deleteObject(bucketName, "broken.txt", null);

    assertThrows(IllegalStateException.class, () -> objectService.deleteObjects(bucketName, new DeleteObjectsRequest(
        List.of(new ObjectIdentifier("ok.txt", null), new ObjectIdentifier("broken.txt", null)), false)));

    for (String key : List.of("ok.txt", "broken.txt")) {
      assertDoesNotThrow(() -> manager.objectService().headObject(bucketName, key, GetObjectOptions.builder().build()),
          key + " is still there.");
    }
  }

  /**
   * An {@linkplain Error}, e.g. an {@linkplain OutOfMemoryError}, isn't reported as the error of an object, but fails
   * the request, so that the guard of the bucket rolls the change back.
   */
  @Test
  void doesNotSwallowErrors() {
    DeleteObjectsService service = service();
    doThrow(new OutOfMemoryError("Java heap space")).when(service).deleteObject("my-bucket", "a.txt", null);

    assertThrows(OutOfMemoryError.class, () -> service.deleteObjects("my-bucket", new DeleteObjectsRequest(List.of(
        new ObjectIdentifier("a.txt", null), new ObjectIdentifier("b.txt", null)), false)));
    verify(service, never()).deleteObject(eq("my-bucket"), eq("b.txt"), any());
  }

  /**
   * A service whose objects are deleted by stubs, and whose other objects are deleted without a delete marker.
   */
  private static DeleteObjectsService service() {
    DeleteObjectsService service = mock(DeleteObjectsService.class, CALLS_REAL_METHODS);
    doReturn(BucketGuard.inMemory()).when(service).bucketGuard();
    doReturn(DeleteObjectAns.builder().isDeleteMarker(false).build()).when(service).deleteObject(any(), any(), any());
    return service;
  }

}
