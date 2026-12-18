package com.robothy.s3.core.model.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.robothy.s3.core.util.JsonUtils;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class MetadataSnapshotTest {

  /**
   * Keys in the order of their code points, which isn't the order of {@code String}: the snapshot finds each of them.
   */
  private static final List<String> KEYS = List.of("a", "b/c", "\uFFFD", "\uD83D\uDE00");

  /**
   * A snapshot reads the JSON of every object of the metadata while its store is open, and nothing afterwards. A copy
   * has the buckets with their settings, and parses the metadata of an object the first time it is used. The
   * references of a store know whether the latest version of an object is deleted, as a metadata store reads them.
   */
  @Test
  void copiesTheBucketsAndParsesAnObjectTheFirstTimeItIsUsed() {
    AtomicBoolean storeOpen = new AtomicBoolean(true);
    AtomicInteger reads = new AtomicInteger();
    BucketMetadata bucket = new BucketMetadata();
    bucket.setBucketName("bucket");
    bucket.setVersioningEnabled(true);
    bucket.setPolicy("{\"Version\":\"2012-10-17\"}");
    for (String key : KEYS) {
      String json = JsonUtils.toJson(objectMetadata(key, false));
      bucket.putObjectMetadataRef(key, ObjectMetadataRef.lazy(key, k -> {
        assertTrue(storeOpen.get(), "The store is read while it is open.");
        reads.incrementAndGet();
        return json;
      }, ObjectMetadataCache.unbounded(), Boolean.FALSE));
    }
    bucket.putObjectMetadataRef("deleted", ObjectMetadataRef.of(objectMetadata("deleted", true)));
    LocalS3Metadata metadata = new LocalS3Metadata();
    metadata.addBucketMetadata(bucket);

    MetadataSnapshot snapshot = MetadataSnapshot.of(metadata);
    storeOpen.set(false);

    assertEquals(KEYS.size(), reads.get(), "The JSON of each object is read once, and not parsed.");
    assertEquals(5, snapshot.objectCount());
    assertEquals(5, bucket.getObjectMap().size(), "The metadata is left as it was.");
    LocalS3Metadata copy = snapshot.copy();
    BucketMetadata copied = copy.getBucketMetadata("bucket").orElseThrow();
    assertTrue(copied.getVersioningEnabled());
    assertEquals("{\"Version\":\"2012-10-17\"}", copied.getPolicy().orElseThrow());
    assertEquals(List.of("a", "b/c", "deleted", "\uFFFD", "\uD83D\uDE00"), List.copyOf(copied.getObjectMap().keySet()));
    assertTrue(copied.getObjectMap().values().stream().noneMatch(ObjectMetadataRef::isLoaded));

    assertTrue(copied.getObjectMap().get("deleted").isLatestDeleted());
    assertFalse(copied.getObjectMap().get("a").isLatestDeleted());
    assertFalse(copied.getObjectMap().get("deleted").isLoaded(), "Whether the latest version is deleted is known.");
    for (String key : KEYS) {
      assertEquals("etag-" + key, copied.getObjectMap().get(key).get().getLatest().getEtag());
    }
    assertEquals(KEYS.size(), reads.get());
    for (ObjectMetadataRef ref : copied.getObjectMap().values()) {
      ref.get();
      assertFalse(ref.evict(), "The copy is the only one that has the changes of its service.");
      assertTrue(ref.isLoaded());
    }
  }

  /**
   * Each copy has objects of its own, which nothing else changes.
   */
  @Test
  void eachCopyHasObjectsOfItsOwn() {
    BucketMetadata bucket = new BucketMetadata();
    bucket.setBucketName("bucket");
    bucket.putObjectMetadataRef("a", ObjectMetadataRef.of(objectMetadata("a", false)));
    LocalS3Metadata metadata = new LocalS3Metadata();
    metadata.addBucketMetadata(bucket);
    MetadataSnapshot snapshot = MetadataSnapshot.of(metadata);

    LocalS3Metadata first = snapshot.copy();
    LocalS3Metadata second = snapshot.copy();
    BucketMetadata firstBucket = first.getBucketMetadata("bucket").orElseThrow();
    ObjectMetadata changed = firstBucket.getObjectMetadata("a").orElseThrow();
    changed.getLatest().setEtag("changed");
    firstBucket.putObjectMetadata("b", objectMetadata("b", false));
    firstBucket.setPolicy("changed");
    bucket.getObjectMetadata("a").orElseThrow().getLatest().setEtag("changed in the metadata");

    for (LocalS3Metadata other : List.of(second, snapshot.copy())) {
      BucketMetadata otherBucket = other.getBucketMetadata("bucket").orElseThrow();
      assertNotSame(firstBucket, otherBucket);
      assertEquals("etag-a", otherBucket.getObjectMetadata("a").orElseThrow().getLatest().getEtag());
      assertFalse(otherBucket.getObjectMap().containsKey("b"));
      assertTrue(otherBucket.getPolicy().isEmpty());
    }
  }

  @Test
  void copiesMetadataWithoutBuckets() {
    MetadataSnapshot snapshot = MetadataSnapshot.of(new LocalS3Metadata());
    assertEquals(0, snapshot.objectCount());
    assertTrue(snapshot.copy().getBucketMetadataMap().isEmpty());
  }

  private static ObjectMetadata objectMetadata(String key, boolean latestDeleted) {
    VersionedObjectMetadata version = new VersionedObjectMetadata();
    version.setEtag("etag-" + key);
    version.setSize(1L);
    ObjectMetadata metadata = new ObjectMetadata("v1", version);
    if (latestDeleted) {
      VersionedObjectMetadata marker = new VersionedObjectMetadata();
      marker.setDeleted(true);
      metadata.putVersionedObjectMetadata("v2", marker);
    }
    return metadata;
  }

}
