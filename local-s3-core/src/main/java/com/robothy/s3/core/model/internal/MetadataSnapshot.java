package com.robothy.s3.core.model.internal;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.robothy.s3.core.util.JsonUtils;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.util.TokenBuffer;

/**
 * An immutable copy of the metadata of the S3 buckets of a service, e.g. of the initial data that {@code IN_MEMORY}
 * services start from, which each of them takes {@linkplain #copy() a copy of its own} of.
 *
 * <p>The settings and the multipart uploads of the buckets are kept as JSON tokens, and read whole by every copy. The
 * objects are kept as the JSON that a metadata store holds of each, which a copy parses the first time it needs an
 * object, see {@linkplain ObjectMetadataRef#copyOf}: a copy costs a reference per key rather than all of the metadata,
 * so a service that reads a few objects of a data directory of a million parses those few, and resetting it doesn't
 * parse the rest either. Parsing JSON is slower than reading tokens, but only happens for what is used.
 */
public final class MetadataSnapshot {

  /**
   * Writes the buckets without their objects, which are kept on their own.
   */
  private static final JsonMapper BUCKETS_MAPPER = JsonMapper.builderWithJackson2Defaults()
      .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
      .addMixIn(BucketMetadata.class, WithoutObjects.class)
      .build();

  /**
   * Hides the objects of a bucket from {@linkplain #BUCKETS_MAPPER}.
   */
  private abstract static class WithoutObjects {

    @JsonIgnore
    abstract NavigableMap<String, ObjectMetadataRef> getObjectMap();

  }

  /**
   * The metadata without the objects of its buckets.
   */
  private final TokenBuffer buckets;

  /**
   * Held while {@linkplain #buckets} is read, which other copies read too.
   */
  private final ReentrantLock bucketsLock = new ReentrantLock();

  /**
   * The objects of each bucket, by bucket name.
   */
  private final Map<String, BucketObjects> objects;

  private MetadataSnapshot(TokenBuffer buckets, Map<String, BucketObjects> objects) {
    this.buckets = buckets;
    this.objects = objects;
  }

  /**
   * Take a snapshot of metadata, e.g. of the metadata that was just loaded from a store, which must stay readable while
   * this runs: the JSON of every object is read, but nothing that isn't in heap is parsed. Afterwards the snapshot
   * needs nothing of the metadata, e.g. its store may be closed.
   *
   * @param metadata the metadata, which nothing may change while it is read.
   * @return the snapshot.
   * @throws UncheckedIOException if the metadata can't be written as JSON.
   */
  public static MetadataSnapshot of(LocalS3Metadata metadata) {
    Objects.requireNonNull(metadata, "metadata");
    TokenBuffer buckets = TokenBuffer.forGeneration();
    try {
      BUCKETS_MAPPER.writeValue(buckets, metadata);
    } catch (JacksonException e) {
      throw new UncheckedIOException("Failed to write the buckets of a snapshot as JSON tokens.",
          new IOException(e.getMessage(), e));
    }
    Map<String, BucketObjects> objects = new HashMap<>();
    for (BucketMetadata bucket : metadata.getBucketMetadataMap().values()) {
      objects.put(bucket.getBucketName(), BucketObjects.of(bucket.getObjectMap()));
    }
    return new MetadataSnapshot(buckets, objects);
  }

  /**
   * A copy of the metadata, which nothing else changes, and whose objects are read from this snapshot when they are
   * first needed.
   *
   * @return a copy of the metadata.
   */
  public LocalS3Metadata copy() {
    LocalS3Metadata copy;
    bucketsLock.lock();
    try {
      copy = JsonUtils.fromTokens(buckets, LocalS3Metadata.class);
    } finally {
      bucketsLock.unlock();
    }
    for (BucketMetadata bucket : copy.getBucketMetadataMap().values()) {
      BucketObjects bucketObjects = objects.get(bucket.getBucketName());
      if (bucketObjects != null) {
        bucketObjects.copyInto(bucket);
      }
    }
    return copy;
  }

  /**
   * The number of objects in the snapshot.
   *
   * @return the number of object keys of all buckets.
   */
  public long objectCount() {
    return objects.values().stream().mapToLong(bucketObjects -> bucketObjects.keys.length).sum();
  }

  /**
   * The objects of a bucket: their keys in the order of the bucket, and the JSON of each.
   */
  private static final class BucketObjects {

    private final String[] keys;

    private final String[] json;

    private final BitSet latestDeleted;

    /**
     * The order of {@linkplain #keys}, that of the map they were read from; {@code null} for the natural order.
     */
    private final Comparator<? super String> order;

    /**
     * Reads the JSON of a key, shared by the references of every copy.
     */
    private final Function<String, String> source = this::json;

    private BucketObjects(String[] keys, String[] json, BitSet latestDeleted, Comparator<? super String> order) {
      this.keys = keys;
      this.json = json;
      this.latestDeleted = latestDeleted;
      this.order = order;
    }

    static BucketObjects of(NavigableMap<String, ObjectMetadataRef> objectMap) {
      String[] keys = new String[objectMap.size()];
      String[] json = new String[keys.length];
      BitSet latestDeleted = new BitSet(keys.length);
      int i = 0;
      for (Map.Entry<String, ObjectMetadataRef> entry : objectMap.entrySet()) {
        if (i == keys.length) {
          throw new IllegalStateException("The objects of a bucket changed while a snapshot of them was taken.");
        }
        keys[i] = entry.getKey();
        json[i] = entry.getValue().json();
        latestDeleted.set(i, entry.getValue().isLatestDeleted());
        i++;
      }
      if (i != keys.length) {
        throw new IllegalStateException("The objects of a bucket changed while a snapshot of them was taken.");
      }
      return new BucketObjects(keys, json, latestDeleted, objectMap.comparator());
    }

    /**
     * Put a reference to each object into a bucket that was read from the tokens of the snapshot, whose objects are
     * left out of them.
     */
    void copyInto(BucketMetadata bucket) {
      NavigableMap<String, ObjectMetadataRef> objectMap = bucket.getObjectMap();
      for (int i = 0; i < keys.length; i++) {
        objectMap.put(keys[i], ObjectMetadataRef.copyOf(keys[i], source, latestDeleted.get(i)));
      }
    }

    private String json(String key) {
      int i = Arrays.binarySearch(keys, key, order);
      return i < 0 ? null : json[i];
    }

  }

}
