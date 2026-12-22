package com.robothy.s3.core.service.s3vectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.robothy.s3.core.exception.vectors.LocalS3VectorErrorType;
import com.robothy.s3.core.exception.vectors.LocalS3VectorException;
import com.robothy.s3.core.model.internal.s3vectors.LocalS3VectorsMetadata;
import com.robothy.s3.core.model.internal.s3vectors.VectorBucketMetadata;
import com.robothy.s3.core.model.internal.s3vectors.VectorIndexMetadata;
import com.robothy.s3.core.model.internal.s3vectors.VectorObjectMetadata;
import com.robothy.s3.core.storage.s3vectors.VectorStorage;
import com.robothy.s3.datatypes.s3vectors.response.DeleteVectorsResponse;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

class DeleteVectorsServiceTest {

  @Test
  void deleteVectors_withValidRequest_deletesVectorsSuccessfully() {
    TestDeleteVectorsService service = new TestDeleteVectorsService();
    VectorBucketMetadata bucketMetadata = new VectorBucketMetadata();
    bucketMetadata.setVectorBucketName("bucket");
    VectorIndexMetadata indexMetadata = new VectorIndexMetadata();
    indexMetadata.setIndexName("index");
    bucketMetadata.putIndexMetadata("index", indexMetadata);

    VectorObjectMetadata vectorMetadata = createVectorMetadata("vector1", 1L);
    indexMetadata.addVectorObject(vectorMetadata);

    service.bucketMap.put("bucket", bucketMetadata);
    when(service.mockVectorStorage.deleteVectorData(1L)).thenReturn(true);

    List<String> keys = List.of("vector1");
    DeleteVectorsResponse response = service.deleteVectors("bucket", "index", keys);

    assertNotNull(response);
    assertNotNull(response.deletedVectorKeys());
    assertEquals(1, response.deletedVectorKeys().size());
    assertEquals("vector1", response.deletedVectorKeys().get(0));
    assertNull(response.errorVectorKeys());

    verify(service.mockVectorStorage).deleteVectorData(1L);
  }

  @Test
  void deleteVectors_withNullKey_isRejectedBeforeAVectorIsDeleted() {
    TestDeleteVectorsService service = new TestDeleteVectorsService();
    VectorBucketMetadata bucketMetadata = new VectorBucketMetadata();
    bucketMetadata.setVectorBucketName("bucket");
    VectorIndexMetadata indexMetadata = new VectorIndexMetadata();
    indexMetadata.setIndexName("index");
    indexMetadata.addVectorObject(createVectorMetadata("vector1", 1L));
    bucketMetadata.putIndexMetadata("index", indexMetadata);
    service.bucketMap.put("bucket", bucketMetadata);

    LocalS3VectorException rejected = assertThrows(LocalS3VectorException.class,
        () -> service.deleteVectors("bucket", "index", Arrays.asList("vector1", null)));
    assertEquals(LocalS3VectorErrorType.VALIDATION, rejected.getErrorType());
    assertNotNull(indexMetadata.getVectorObject("vector1"));
    verify(service.mockVectorStorage, never()).deleteVectorData(anyLong());
  }

  @Test
  void deleteVectors_withNonExistentBucket_throwsException() {
    TestDeleteVectorsService service = new TestDeleteVectorsService();

    List<String> keys = List.of("vector1");

    assertThrows(LocalS3VectorException.class,
        () -> service.deleteVectors("nonexistent", "index", keys));
  }

  @Test
  void deleteVectors_withNonExistentIndex_throwsException() {
    TestDeleteVectorsService service = new TestDeleteVectorsService();
    VectorBucketMetadata bucketMetadata = new VectorBucketMetadata();
    bucketMetadata.setVectorBucketName("bucket");
    service.bucketMap.put("bucket", bucketMetadata);

    List<String> keys = List.of("vector1");

    assertThrows(LocalS3VectorException.class,
        () -> service.deleteVectors("bucket", "nonexistent", keys));
  }

  @Test
  void deleteVectors_withNullKeys_throwsException() {
    TestDeleteVectorsService service = new TestDeleteVectorsService();

    assertThrows(LocalS3VectorException.class,
        () -> service.deleteVectors("bucket", "index", null));
  }

  @Test
  void deleteVectors_withEmptyKeys_throwsException() {
    TestDeleteVectorsService service = new TestDeleteVectorsService();

    List<String> emptyKeys = List.of();

    assertThrows(LocalS3VectorException.class,
        () -> service.deleteVectors("bucket", "index", emptyKeys));
  }

  @Test
  void deleteVectors_withTooManyKeys_throwsException() {
    TestDeleteVectorsService service = new TestDeleteVectorsService();

    List<String> tooManyKeys = IntStream.range(0, 501)
        .mapToObj(i -> "vector" + i)
        .toList();

    assertThrows(LocalS3VectorException.class,
        () -> service.deleteVectors("bucket", "index", tooManyKeys));
  }

  @Test
  void deleteVectors_withNonExistentVector_succeedsForTheKey() {
    TestDeleteVectorsService service = new TestDeleteVectorsService();
    VectorBucketMetadata bucketMetadata = new VectorBucketMetadata();
    bucketMetadata.setVectorBucketName("bucket");
    VectorIndexMetadata indexMetadata = new VectorIndexMetadata();
    indexMetadata.setIndexName("index");
    bucketMetadata.putIndexMetadata("index", indexMetadata);

    service.bucketMap.put("bucket", bucketMetadata);

    List<String> keys = List.of("nonexistent");
    DeleteVectorsResponse response = service.deleteVectors("bucket", "index", keys);

    assertNotNull(response);
    assertEquals(List.of("nonexistent"), response.deletedVectorKeys());
    assertNull(response.errorVectorKeys());
  }

  @Test
  void deleteVectors_withMixedResults_returnsBothListsCorrectly() {
    TestDeleteVectorsService service = new TestDeleteVectorsService();
    VectorBucketMetadata bucketMetadata = new VectorBucketMetadata();
    bucketMetadata.setVectorBucketName("bucket");
    VectorIndexMetadata indexMetadata = new VectorIndexMetadata();
    indexMetadata.setIndexName("index");
    bucketMetadata.putIndexMetadata("index", indexMetadata);

    VectorObjectMetadata existingVector = createVectorMetadata("vector1", 1L);
    indexMetadata.addVectorObject(existingVector);

    service.bucketMap.put("bucket", bucketMetadata);
    when(service.mockVectorStorage.deleteVectorData(1L)).thenReturn(true);

    List<String> keys = List.of("vector1", "nonexistent");
    DeleteVectorsResponse response = service.deleteVectors("bucket", "index", keys);

    assertNotNull(response);
    assertEquals(List.of("vector1", "nonexistent"), response.deletedVectorKeys());
    assertNull(response.errorVectorKeys());
  }

  @Test
  void deleteVectors_withStorageFailure_continuesWithMetadataCleanup() {
    TestDeleteVectorsService service = new TestDeleteVectorsService();
    VectorBucketMetadata bucketMetadata = new VectorBucketMetadata();
    bucketMetadata.setVectorBucketName("bucket");
    VectorIndexMetadata indexMetadata = new VectorIndexMetadata();
    indexMetadata.setIndexName("index");
    bucketMetadata.putIndexMetadata("index", indexMetadata);

    VectorObjectMetadata vectorMetadata = createVectorMetadata("vector1", 1L);
    indexMetadata.addVectorObject(vectorMetadata);

    service.bucketMap.put("bucket", bucketMetadata);
    when(service.mockVectorStorage.deleteVectorData(1L)).thenReturn(false); // Storage failure

    List<String> keys = List.of("vector1");
    DeleteVectorsResponse response = service.deleteVectors("bucket", "index", keys);

    assertNotNull(response);
    assertEquals(1, response.deletedVectorKeys().size());
    assertEquals("vector1", response.deletedVectorKeys().get(0));

    // Should still remove from metadata even if storage deletion fails
    assertNull(indexMetadata.getVectorObject("vector1"));
  }

  @Test
  void deleteVectors_withNullStorageId_continuesWithMetadataCleanup() {
    TestDeleteVectorsService service = new TestDeleteVectorsService();
    VectorBucketMetadata bucketMetadata = new VectorBucketMetadata();
    bucketMetadata.setVectorBucketName("bucket");
    VectorIndexMetadata indexMetadata = new VectorIndexMetadata();
    indexMetadata.setIndexName("index");
    bucketMetadata.putIndexMetadata("index", indexMetadata);

    VectorObjectMetadata vectorMetadata = createVectorMetadata("vector1", null); // No storage ID
    indexMetadata.addVectorObject(vectorMetadata);

    service.bucketMap.put("bucket", bucketMetadata);

    List<String> keys = List.of("vector1");
    DeleteVectorsResponse response = service.deleteVectors("bucket", "index", keys);

    assertNotNull(response);
    assertEquals(1, response.deletedVectorKeys().size());
    assertEquals("vector1", response.deletedVectorKeys().get(0));

    verify(service.mockVectorStorage, never()).deleteVectorData(anyLong());
    assertNull(indexMetadata.getVectorObject("vector1"));
  }

  @Test
  void deleteVectors_withMultipleVectors_processesAll() {
    TestDeleteVectorsService service = new TestDeleteVectorsService();
    VectorBucketMetadata bucketMetadata = new VectorBucketMetadata();
    bucketMetadata.setVectorBucketName("bucket");
    VectorIndexMetadata indexMetadata = new VectorIndexMetadata();
    indexMetadata.setIndexName("index");
    bucketMetadata.putIndexMetadata("index", indexMetadata);

    VectorObjectMetadata vector1 = createVectorMetadata("vector1", 1L);
    VectorObjectMetadata vector2 = createVectorMetadata("vector2", 2L);
    indexMetadata.addVectorObject(vector1);
    indexMetadata.addVectorObject(vector2);

    service.bucketMap.put("bucket", bucketMetadata);
    when(service.mockVectorStorage.deleteVectorData(anyLong())).thenReturn(true);

    List<String> keys = List.of("vector1", "vector2");
    DeleteVectorsResponse response = service.deleteVectors("bucket", "index", keys);

    assertNotNull(response);
    assertEquals(2, response.deletedVectorKeys().size());
    assertTrue(response.deletedVectorKeys().contains("vector1"));
    assertTrue(response.deletedVectorKeys().contains("vector2"));

    verify(service.mockVectorStorage).deleteVectorData(1L);
    verify(service.mockVectorStorage).deleteVectorData(2L);
    assertNull(indexMetadata.getVectorObject("vector1"));
    assertNull(indexMetadata.getVectorObject("vector2"));
  }

  @Test
  void deleteVectors_withExactly500Keys_succeeds() {
    TestDeleteVectorsService service = new TestDeleteVectorsService();
    VectorBucketMetadata bucketMetadata = new VectorBucketMetadata();
    bucketMetadata.setVectorBucketName("bucket");
    VectorIndexMetadata indexMetadata = new VectorIndexMetadata();
    indexMetadata.setIndexName("index");
    bucketMetadata.putIndexMetadata("index", indexMetadata);

    // Setup 500 vectors
    List<String> keys = new ArrayList<>();
    for (int i = 1; i <= 500; i++) {
      String key = "vector" + i;
      keys.add(key);
      VectorObjectMetadata vector = createVectorMetadata(key, (long) i);
      indexMetadata.addVectorObject(vector);
    }

    service.bucketMap.put("bucket", bucketMetadata);
    when(service.mockVectorStorage.deleteVectorData(anyLong())).thenReturn(true);

    DeleteVectorsResponse response = service.deleteVectors("bucket", "index", keys);

    assertNotNull(response);
    assertEquals(500, response.deletedVectorKeys().size());
    assertNull(response.errorVectorKeys());
  }

  @Test
  void deleteVectors_withStorageException_failsTheRequest() {
    TestDeleteVectorsService service = new TestDeleteVectorsService();
    VectorBucketMetadata bucketMetadata = new VectorBucketMetadata();
    bucketMetadata.setVectorBucketName("bucket");
    VectorIndexMetadata indexMetadata = new VectorIndexMetadata();
    indexMetadata.setIndexName("index");
    bucketMetadata.putIndexMetadata("index", indexMetadata);

    VectorObjectMetadata vectorMetadata = createVectorMetadata("vector1", 1L);
    indexMetadata.addVectorObject(vectorMetadata);

    service.bucketMap.put("bucket", bucketMetadata);
    when(service.mockVectorStorage.deleteVectorData(1L)).thenThrow(new UncheckedIOException(new IOException("disk")));

    List<String> keys = List.of("vector1");
    assertThrows(UncheckedIOException.class, () -> service.deleteVectors("bucket", "index", keys));
    assertNotNull(indexMetadata.getVectorObject("vector1"));
  }

  @Test
  void deleteVectors_withMetadataException_failsTheRequest() {
    TestDeleteVectorsService service = new TestDeleteVectorsService();
    VectorBucketMetadata bucketMetadata = new VectorBucketMetadata();
    bucketMetadata.setVectorBucketName("bucket");
    VectorIndexMetadata indexMetadata = spy(new VectorIndexMetadata());
    indexMetadata.setIndexName("index");
    bucketMetadata.putIndexMetadata("index", indexMetadata);

    VectorObjectMetadata vectorMetadata = createVectorMetadata("vector1", 1L);
    indexMetadata.addVectorObject(vectorMetadata);

    service.bucketMap.put("bucket", bucketMetadata);
    when(service.mockVectorStorage.deleteVectorData(1L)).thenReturn(true);
    doThrow(new RuntimeException("Metadata error")).when(indexMetadata).removeVectorObject("vector1");

    List<String> keys = List.of("vector1");
    RuntimeException e = assertThrows(RuntimeException.class, () -> service.deleteVectors("bucket", "index", keys));
    assertEquals("Metadata error", e.getMessage());
  }

  @Test
  void deleteVectors_withAStorageFailureOfOneKey_failsTheRequest() {
    TestDeleteVectorsService service = new TestDeleteVectorsService();
    VectorBucketMetadata bucketMetadata = new VectorBucketMetadata();
    bucketMetadata.setVectorBucketName("bucket");
    VectorIndexMetadata indexMetadata = new VectorIndexMetadata();
    indexMetadata.setIndexName("index");
    bucketMetadata.putIndexMetadata("index", indexMetadata);

    VectorObjectMetadata vector1 = createVectorMetadata("vector1", 1L);
    VectorObjectMetadata vector2 = createVectorMetadata("vector2", 2L);
    indexMetadata.addVectorObject(vector1);
    indexMetadata.addVectorObject(vector2);

    service.bucketMap.put("bucket", bucketMetadata);

    when(service.mockVectorStorage.deleteVectorData(1L)).thenReturn(true);
    when(service.mockVectorStorage.deleteVectorData(2L)).thenThrow(new UncheckedIOException(new IOException("disk")));

    List<String> keys = List.of("vector1", "vector2", "nonexistent");
    assertThrows(UncheckedIOException.class, () -> service.deleteVectors("bucket", "index", keys));
    assertNotNull(indexMetadata.getVectorObject("vector2"));
  }

  @Test
  void deleteVectors_withAllSuccessfulDeletions_returnsOnlyDeletedList() {
    TestDeleteVectorsService service = new TestDeleteVectorsService();
    VectorBucketMetadata bucketMetadata = new VectorBucketMetadata();
    bucketMetadata.setVectorBucketName("bucket");
    VectorIndexMetadata indexMetadata = new VectorIndexMetadata();
    indexMetadata.setIndexName("index");
    bucketMetadata.putIndexMetadata("index", indexMetadata);

    VectorObjectMetadata vector1 = createVectorMetadata("vector1", 1L);
    VectorObjectMetadata vector2 = createVectorMetadata("vector2", 2L);
    indexMetadata.addVectorObject(vector1);
    indexMetadata.addVectorObject(vector2);

    service.bucketMap.put("bucket", bucketMetadata);
    when(service.mockVectorStorage.deleteVectorData(anyLong())).thenReturn(true);

    List<String> keys = List.of("vector1", "vector2");
    DeleteVectorsResponse response = service.deleteVectors("bucket", "index", keys);

    assertNotNull(response);
    assertEquals(2, response.deletedVectorKeys().size());
    assertNull(response.errorVectorKeys());
  }

  @Test
  void deleteVectors_withOnlyNonExistentKeys_succeeds() {
    TestDeleteVectorsService service = new TestDeleteVectorsService();
    VectorBucketMetadata bucketMetadata = new VectorBucketMetadata();
    bucketMetadata.setVectorBucketName("bucket");
    VectorIndexMetadata indexMetadata = new VectorIndexMetadata();
    indexMetadata.setIndexName("index");
    bucketMetadata.putIndexMetadata("index", indexMetadata);

    service.bucketMap.put("bucket", bucketMetadata);

    List<String> keys = List.of("nonexistent1", "nonexistent2");
    DeleteVectorsResponse response = service.deleteVectors("bucket", "index", keys);

    assertNotNull(response);
    assertEquals(List.of("nonexistent1", "nonexistent2"), response.deletedVectorKeys());
    assertNull(response.errorVectorKeys());
  }

  @Test
  void deleteVectors_maintainsDeletionOrder() {
    TestDeleteVectorsService service = new TestDeleteVectorsService();
    VectorBucketMetadata bucketMetadata = new VectorBucketMetadata();
    bucketMetadata.setVectorBucketName("bucket");
    VectorIndexMetadata indexMetadata = new VectorIndexMetadata();
    indexMetadata.setIndexName("index");
    bucketMetadata.putIndexMetadata("index", indexMetadata);

    VectorObjectMetadata vector1 = createVectorMetadata("vector1", 1L);
    VectorObjectMetadata vector2 = createVectorMetadata("vector2", 2L);
    VectorObjectMetadata vector3 = createVectorMetadata("vector3", 3L);
    indexMetadata.addVectorObject(vector1);
    indexMetadata.addVectorObject(vector2);
    indexMetadata.addVectorObject(vector3);

    service.bucketMap.put("bucket", bucketMetadata);
    when(service.mockVectorStorage.deleteVectorData(anyLong())).thenReturn(true);

    List<String> keys = List.of("vector3", "vector1", "vector2");
    DeleteVectorsResponse response = service.deleteVectors("bucket", "index", keys);

    assertNotNull(response);
    assertEquals(3, response.deletedVectorKeys().size());
    assertEquals("vector3", response.deletedVectorKeys().get(0));
    assertEquals("vector1", response.deletedVectorKeys().get(1));
    assertEquals("vector2", response.deletedVectorKeys().get(2));
  }

  @Test
  void deleteVectors_withDuplicateKeys_processesEach() {
    TestDeleteVectorsService service = new TestDeleteVectorsService();
    VectorBucketMetadata bucketMetadata = new VectorBucketMetadata();
    bucketMetadata.setVectorBucketName("bucket");
    VectorIndexMetadata indexMetadata = new VectorIndexMetadata();
    indexMetadata.setIndexName("index");
    bucketMetadata.putIndexMetadata("index", indexMetadata);

    VectorObjectMetadata vector1 = createVectorMetadata("vector1", 1L);
    indexMetadata.addVectorObject(vector1);

    service.bucketMap.put("bucket", bucketMetadata);
    when(service.mockVectorStorage.deleteVectorData(1L)).thenReturn(true);

    List<String> keys = List.of("vector1", "vector1"); // Duplicate key
    DeleteVectorsResponse response = service.deleteVectors("bucket", "index", keys);

    assertNotNull(response);
    assertEquals(List.of("vector1", "vector1"), response.deletedVectorKeys());
    assertNull(response.errorVectorKeys());
    verify(service.mockVectorStorage, times(1)).deleteVectorData(1L);
  }

  private VectorObjectMetadata createVectorMetadata(String vectorId, Long storageId) {
    VectorObjectMetadata metadata = new VectorObjectMetadata();
    metadata.setVectorId(vectorId);
    metadata.setStorageId(storageId);
    return metadata;
  }

  // Test implementation class
  private static class TestDeleteVectorsService implements DeleteVectorsService {

    private final com.robothy.s3.core.service.BucketGuard bucketGuard =
        com.robothy.s3.core.service.BucketGuard.inMemory();

    @Override
    public com.robothy.s3.core.service.BucketGuard bucketGuard() {
      return bucketGuard;
    }

    private final LocalS3VectorsMetadata mockMetadata = mock(LocalS3VectorsMetadata.class);
    final VectorStorage mockVectorStorage = mock(VectorStorage.class);
    final Map<String, VectorBucketMetadata> bucketMap = new HashMap<>();

    public TestDeleteVectorsService() {
      when(mockMetadata.getVectorBucketMetadataMap()).thenReturn(bucketMap);
    }

    @Override
    public LocalS3VectorsMetadata metadata() {
      return mockMetadata;
    }

    @Override
    public VectorStorage vectorStorage() {
      return mockVectorStorage;
    }
  }
}
