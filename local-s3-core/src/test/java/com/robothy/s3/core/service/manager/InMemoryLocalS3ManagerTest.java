package com.robothy.s3.core.service.manager;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import com.robothy.s3.core.exception.BucketNotExistException;
import com.robothy.s3.core.exception.ObjectNotExistException;
import com.robothy.s3.core.exception.S3ErrorCode;
import com.robothy.s3.core.exception.TotalSizeExceedException;
import com.robothy.s3.core.model.answers.DeleteObjectAns;
import com.robothy.s3.core.model.answers.GetObjectAns;
import com.robothy.s3.core.model.internal.LocalS3Metadata;
import com.robothy.s3.core.model.internal.MetadataSnapshot;
import com.robothy.s3.core.model.request.GetObjectOptions;
import com.robothy.s3.core.model.request.PutObjectOptions;
import com.robothy.s3.core.service.BucketService;
import com.robothy.s3.core.service.ObjectService;
import com.robothy.s3.core.storage.CopyBudget;
import com.robothy.s3.core.storage.Storage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;
import com.robothy.s3.core.TestFiles;
import org.junit.jupiter.api.Test;

class InMemoryLocalS3ManagerTest {

  @Test
  void testConstructor() throws IOException {
    InMemoryLocalS3Manager managerWithoutInitData = new InMemoryLocalS3Manager(null, true);
    assertInstanceOf(BucketService.class, managerWithoutInitData.bucketService());
    assertInstanceOf(ObjectService.class, managerWithoutInitData.objectService());

    Path tempDirectory = Files.createTempDirectory("local-s3");
    InMemoryLocalS3Manager managerWithInitData = new InMemoryLocalS3Manager(tempDirectory, true);
    assertInstanceOf(BucketService.class, managerWithInitData.bucketService());
    assertInstanceOf(ObjectService.class, managerWithInitData.objectService());
    TestFiles.deleteDirectory(tempDirectory);
  }

  @Test
  void cachesServices() {
    LocalS3Manager manager = LocalS3Manager.createInMemoryS3Manager();

    assertSame(manager.bucketService(), manager.bucketService());
    assertSame(manager.objectService(), manager.objectService());
  }

  @Test
  void cacheDropsTheLeastRecentlyUsedDataPath() {
    InitialDataCache cache = new InitialDataCache(2);

    InitialDataCache.CacheValue first = cache.computeIfAbsent("/a", key -> cacheValue());
    assertSame(first, cache.computeIfAbsent("/a", key -> fail("The cached data path was loaded again.")));
    cache.computeIfAbsent("/b", key -> cacheValue());
    assertEquals(2, cache.size());

    // The third data path drops the least recently used one, which is "/a".
    cache.computeIfAbsent("/c", key -> cacheValue());
    assertEquals(2, cache.size());
    AtomicBoolean loadedAgain = new AtomicBoolean();
    cache.computeIfAbsent("/a", key -> {
      loadedAgain.set(true);
      return cacheValue();
    });
    assertTrue(loadedAgain.get(), "The dropped data path should be loaded again.");
    assertEquals(2, cache.size());
  }

  @Test
  void clearInitialDataCacheDropsTheCachedDataPaths() throws IOException {
    Path dataPath = Files.createTempDirectory("local-s3");
    LocalS3Manager.createInMemoryS3Manager(dataPath, true);
    assertTrue(InMemoryLocalS3Manager.initialDataCacheSize() > 0);

    LocalS3Manager.clearInitialDataCache();
    assertEquals(0, InMemoryLocalS3Manager.initialDataCacheSize());

    TestFiles.deleteDirectory(dataPath);
  }

  private static InitialDataCache.CacheValue cacheValue() {
    return new InitialDataCache.CacheValue(MetadataSnapshot.of(new LocalS3Metadata()),
        Storage.createCopyOnAccess(Storage.createInMemory(), CopyBudget.UNLIMITED));
  }

  @Test
  void testCache() throws IOException {
    Path dataPath = Files.createTempDirectory("local-s3");
    LocalS3Manager fileSystemS3Manager = LocalS3Manager.createFileSystemS3Manager(dataPath);
    BucketService fsBucketService = fileSystemS3Manager.bucketService();
    ObjectService fsObjectService = fileSystemS3Manager.objectService();
    String bucket = "my-bucket";
    String key = "a.txt";
    fsBucketService.createBucket(bucket);
    fsBucketService.setVersioningEnabled(bucket, false);
    fsObjectService.putObject(bucket, key, PutObjectOptions.builder()
        .content(new ByteArrayInputStream("Robothy".getBytes()))
        .contentType("plain/text")
        .size(7L)
        .build());

    LocalS3Manager inMemoryS3Manager = LocalS3Manager.createInMemoryS3Manager(dataPath, true);
    BucketService inMemoBucketService = inMemoryS3Manager.bucketService();
    ObjectService inMemoObjectService = inMemoryS3Manager.objectService();
    assertDoesNotThrow(() -> inMemoBucketService.getBucket(bucket));
    assertDoesNotThrow(() -> inMemoObjectService.getObject(bucket, key, GetObjectOptions.builder().build()));
    GetObjectAns object = inMemoObjectService.getObject(bucket, key, GetObjectOptions.builder().build());
    assertEquals("Robothy", new String(object.getContent().readAllBytes()));
    assertEquals("plain/text", object.getContentType());
    assertEquals(7L, object.getSize());

    DeleteObjectAns deleteObjectAns = inMemoObjectService.deleteObject(bucket, key);
    GetObjectAns deletedObject = inMemoObjectService.getObject(bucket, key, GetObjectOptions.builder()
        .versionId(deleteObjectAns.getVersionId()).build());
    assertTrue(deletedObject.isDeleteMarker());
    inMemoBucketService.createBucket("your-bucket");

    LocalS3Manager inMemoryS3Manager1 = LocalS3Manager.createInMemoryS3Manager(dataPath, true);
    BucketService inMemoBucketService1 = inMemoryS3Manager1.bucketService();
    ObjectService inMemoObjectService1 = inMemoryS3Manager1.objectService();
    assertThrows(BucketNotExistException.class, () -> inMemoBucketService1.getBucket("your-bucket"));
    GetObjectAns object1 = inMemoObjectService1.getObject(bucket, key, GetObjectOptions.builder().build());
    assertEquals("Robothy", new String(object1.getContent().readAllBytes()));
    assertEquals("plain/text", object1.getContentType());
    assertEquals(7L, object1.getSize());

    TestFiles.deleteDirectory(dataPath);
  }


  /**
   * The statistics of each bucket add up to the statistics of the service.
   */
  @Test
  void bucketStatisticsCountEachBucket() {
    LocalS3Manager manager = LocalS3Manager.createInMemoryS3Manager();
    BucketService bucketService = manager.bucketService();
    ObjectService objectService = manager.objectService();
    bucketService.createBucket("b-bucket");
    bucketService.createBucket("a-bucket");
    putObject(objectService, "b-bucket", "a.txt", "Hello");
    putObject(objectService, "b-bucket", "b.txt", "World!");

    var buckets = manager.bucketStatistics();
    assertEquals(java.util.List.of("a-bucket", "b-bucket"), java.util.List.copyOf(buckets.keySet()));
    assertEquals(new ObjectStatistics(1, 0, 0, 0, 0, 0, 0, 0), withoutHeapCounts(buckets.get("a-bucket")));
    assertEquals(new ObjectStatistics(1, 2, 2, 0, 11, 0, 0, 0), withoutHeapCounts(buckets.get("b-bucket")));
    assertEquals(new ObjectStatistics(2, 2, 2, 0, 11, 0, 0, 0), withoutHeapCounts(manager.statistics()));
  }

  /**
   * A reset drops the data of a service without initial data, and the services keep working on the new data.
   */
  @Test
  void resetDropsTheData() {
    LocalS3Manager manager = LocalS3Manager.createInMemoryS3Manager();
    BucketService bucketService = manager.bucketService();
    ObjectService objectService = manager.objectService();
    bucketService.createBucket("bucket");
    putObject(objectService, "bucket", "a.txt", "Hello");
    objectService.createMultipartUpload("bucket", "upload.txt",
        com.robothy.s3.core.model.request.CreateMultipartUploadOptions.builder().build());

    assertEquals(new ObjectStatistics(1, 1, 1, 0, 5, 1, 0, 0), withoutHeapCounts(manager.statistics()));

    manager.reset();

    assertEquals(new ObjectStatistics(0, 0, 0, 0, 0, 0, 0, 0), withoutHeapCounts(manager.statistics()));
    assertThrows(BucketNotExistException.class, () -> bucketService.getBucket("bucket"));
    bucketService.createBucket("bucket");
    putObject(objectService, "bucket", "b.txt", "World");
    assertEquals(1, objectService.listObjects("bucket", null, null, null, 10, null).getObjects().size());
  }

  /**
   * A service starts from a data path that no other service holds open, so the store is closed once the metadata is
   * loaded: the metadata of each object is read before, whatever the number of objects, and parsed by each service the
   * first time it is used. Each service, and each reset, gets objects of its own.
   */
  @Test
  void startsFromTheMetadataOfADataPathThatIsClosed() throws IOException {
    Path dataPath = Files.createTempDirectory("local-s3");
    try {
      LocalS3Manager persistent = LocalS3Manager.createFileSystemS3Manager(dataPath);
      persistent.bucketService().createBucket("bucket");
      for (int i = 0; i < 300; i++) {
        putObject(persistent.objectService(), "bucket", "key-" + i, "value-" + i);
      }
      persistent.close();

      for (boolean cached : new boolean[] {true, false}) {
        InitialDataCache cache = new InitialDataCache(16);
        InMemoryLocalS3Manager first = new InMemoryLocalS3Manager(dataPath, cached, cache);
        InMemoryLocalS3Manager second = new InMemoryLocalS3Manager(dataPath, cached, cache);
        assertEquals(new ObjectStatistics(1, 300, 300, 0, 2590, 0, 0, 0), first.statistics(), "cached: " + cached);

        for (int i : new int[] {0, 150, 299}) {
          assertEquals("value-" + i, content(first.objectService(), "key-" + i), "cached: " + cached);
        }
        assertEquals(3, first.statistics().loadedObjects(), "Only what is used is parsed.");

        first.objectService().deleteObject("bucket", "key-0");
        putObject(first.objectService(), "bucket", "key-1", "changed");
        assertThrows(ObjectNotExistException.class, () -> content(first.objectService(), "key-0"));
        assertEquals("changed", content(first.objectService(), "key-1"));
        assertEquals("value-0", content(second.objectService(), "key-0"), "Each service has objects of its own.");
        assertEquals("value-1", content(second.objectService(), "key-1"));
        assertEquals(0, new InMemoryLocalS3Manager(dataPath, cached, cache).statistics().loadedObjects());

        first.reset();
        assertEquals("value-0", content(first.objectService(), "key-0"));
        assertEquals("value-1", content(first.objectService(), "key-1"));
        assertEquals(new ObjectStatistics(1, 300, 300, 0, 2590, 0, 0, 0), withoutHeapCounts(first.statistics()));
      }
    } finally {
      TestFiles.deleteDirectory(dataPath);
    }
  }

  /**
   * A reset restores the initial data of the data path, whether it is cached or not, dropping what the service changed.
   */
  @Test
  void resetRestoresTheInitialData() throws IOException {
    Path dataPath = Files.createTempDirectory("local-s3");
    try {
      LocalS3Manager persistent = LocalS3Manager.createFileSystemS3Manager(dataPath);
      persistent.bucketService().createBucket("bucket");
      putObject(persistent.objectService(), "bucket", "initial.txt", "Initial");
      assertThrows(UnsupportedOperationException.class, persistent::reset, "The data of the path isn't deleted.");

      for (boolean cached : new boolean[] {true, false}) {
        InMemoryLocalS3Manager manager = new InMemoryLocalS3Manager(dataPath, cached, new InitialDataCache(16));
        ObjectService objectService = manager.objectService();
        objectService.deleteObject("bucket", "initial.txt");
        putObject(objectService, "bucket", "added.txt", "Added");
        manager.bucketService().createBucket("another-bucket");
        assertEquals(2, manager.statistics().buckets());

        manager.reset();

        assertEquals(new ObjectStatistics(1, 1, 1, 0, 7, 0, 0, 0), withoutHeapCounts(manager.statistics()),
            "cached: " + cached);
        GetObjectAns object = objectService.getObject("bucket", "initial.txt", GetObjectOptions.builder().build());
        assertEquals("Initial", new String(object.getContent().readAllBytes()));
        assertThrows(Exception.class,
            () -> objectService.getObject("bucket", "added.txt", GetObjectOptions.builder().build()));
      }
    } finally {
      TestFiles.deleteDirectory(dataPath);
    }
  }

  /**
   * Content beyond the max in-memory bytes is rejected with InsufficientStorage rather than filling the heap, and the
   * space of deleted objects, or of a reset service, is available again.
   */
  @Test
  void contentBeyondTheMaxInMemoryBytesIsRejected() {
    LocalS3Manager manager = LocalS3Manager.createInMemoryS3Manager(null, false, 10);
    manager.bucketService().createBucket("bucket");
    ObjectService objectService = manager.objectService();
    putObject(objectService, "bucket", "a.txt", "0123456789");

    TotalSizeExceedException exceeded = assertThrows(TotalSizeExceedException.class,
        () -> putObject(objectService, "bucket", "b.txt", "X"));
    assertEquals(S3ErrorCode.InsufficientStorage, exceeded.getS3ErrorCode());
    assertEquals(507, exceeded.getS3ErrorCode().httpStatus());
    assertTrue(exceeded.getMessage().contains("PERSISTENCE"), exceeded.getMessage());
    assertThrows(Exception.class,
        () -> objectService.getObject("bucket", "b.txt", GetObjectOptions.builder().build()),
        "The rejected object isn't created.");

    objectService.deleteObject("bucket", "a.txt");
    putObject(objectService, "bucket", "b.txt", "0123456789");

    manager.reset();
    manager.bucketService().createBucket("bucket");
    assertDoesNotThrow(() -> putObject(objectService, "bucket", "c.txt", "0123456789"));
    assertThrows(IllegalArgumentException.class, () -> LocalS3Manager.createInMemoryS3Manager(null, false, 0));
  }

  @Test
  void statisticsCountVersionsAndDeleteMarkers() {
    LocalS3Manager manager = LocalS3Manager.createInMemoryS3Manager();
    manager.bucketService().createBucket("versioned");
    manager.bucketService().setVersioningEnabled("versioned", true);
    manager.bucketService().createBucket("empty");
    ObjectService objectService = manager.objectService();
    putObject(objectService, "versioned", "a.txt", "1");
    putObject(objectService, "versioned", "a.txt", "22");
    putObject(objectService, "versioned", "b.txt", "333");
    objectService.deleteObject("versioned", "b.txt");

    assertEquals(new ObjectStatistics(2, 1, 3, 1, 6, 0, 0, 0), withoutHeapCounts(manager.statistics()));
  }

  /**
   * The data of a service without the counts of what its metadata holds in heap, which depend on what the store of
   * the service happens to have read; {@code ObjectStatisticsTest} covers those.
   */
  private static ObjectStatistics withoutHeapCounts(ObjectStatistics statistics) {
    return new ObjectStatistics(statistics.buckets(), statistics.objects(), statistics.objectVersions(),
        statistics.deleteMarkers(), statistics.objectBytes(), statistics.multipartUploads(), 0, 0);
  }

  private static String content(ObjectService objectService, String key) throws IOException {
    GetObjectAns object = objectService.getObject("bucket", key, GetObjectOptions.builder().build());
    return new String(object.getContent().readAllBytes());
  }

  private static void putObject(ObjectService objectService, String bucket, String key, String content) {
    byte[] bytes = content.getBytes();
    objectService.putObject(bucket, key, PutObjectOptions.builder()
        .content(new ByteArrayInputStream(bytes))
        .size(bytes.length)
        .build());
  }

}
