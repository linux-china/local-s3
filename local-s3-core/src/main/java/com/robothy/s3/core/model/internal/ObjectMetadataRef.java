package com.robothy.s3.core.model.internal;

import com.fasterxml.jackson.annotation.JsonValue;
import com.robothy.s3.core.util.JsonUtils;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Objects;
import java.util.function.Function;

/**
 * A reference to the metadata of one object key of a bucket, which the bucket keeps instead of the metadata itself.
 *
 * <p>A bucket loaded from a metadata store holds a reference per key, and reads the metadata of a key from the store
 * the first time something needs it, see {@linkplain #lazy}. That is what keeps the heap of a service that opens a data
 * directory proportional to the number of keys it holds rather than to the size of all of their metadata: a key costs
 * its name and this reference until it is read. A bucket that keeps its objects in memory holds references that are
 * loaded already, see {@linkplain #of}, which cost nothing beyond the reference itself.
 *
 * <p>A bucket copied from a {@linkplain MetadataSnapshot} holds references that read the metadata of a key from the
 * snapshot, see {@linkplain #copyOf}, which other buckets share: each reads an instance of its own the first time it is
 * needed.
 *
 * <p>A loaded reference may be {@linkplain #evict() evicted} again by the {@linkplain ObjectMetadataCache} that bounds
 * how many of them are in heap at once, and reads its metadata again when it is next needed. A reference that a change
 * has taken hold of is {@linkplain #pin() pinned} until the change is written, so that the change, which is made on the
 * metadata in heap, can't be dropped before it is persisted.
 *
 * <p>It carries no {@code equals} and {@code hashCode} of its own: a reference stands for the metadata of one key of
 * one bucket, so two of them are the same reference only if they are the same instance, which is also what lets the
 * cache hold them.
 */
public final class ObjectMetadataRef {

  /**
   * Reads the persisted form of the metadata of a key, as JSON; {@code null} until the metadata has been written, so
   * that there is something to read it back from. Assigned once, by {@linkplain #attach}.
   */
  private volatile Function<String, String> source;

  private volatile String key;

  /**
   * Bounds how many references keep their metadata in heap; {@code null} until {@linkplain #attach}.
   */
  private volatile ObjectMetadataCache cache;

  /**
   * The metadata in heap; {@code null} if it has not been read yet, or was evicted. Written by compare-and-set through
   * {@linkplain #METADATA}, so that concurrent readers of a key get the one instance rather than a copy each.
   */
  private volatile ObjectMetadata metadata;

  private static final VarHandle METADATA;

  static {
    try {
      METADATA = MethodHandles.lookup().findVarHandle(ObjectMetadataRef.class, "metadata", ObjectMetadata.class);
    } catch (ReflectiveOperationException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  /**
   * The number of characters of the persisted form of the metadata, as an estimate of what holding it costs;
   * {@code 0} until it has been read from, or written to, a store.
   */
  private volatile int persistedSize;

  /**
   * Whether the latest version of the object is a delete marker, as the store last held it; {@code null} if that isn't
   * known. Kept while the metadata is out of heap, so that a listing can step over the deleted objects of a versioned
   * bucket without reading each of them, see {@linkplain #isLatestDeleted()}.
   */
  private volatile Boolean latestDeleted;

  /**
   * Whether a change has taken hold of the metadata and it has not been written yet, which keeps it in heap.
   */
  private volatile boolean pinned;

  /**
   * Whether the {@linkplain #cache} tracks this reference, i.e. whether a read only needs to mark it as read. Written
   * under the lock of the cache.
   */
  volatile boolean tracked;

  /**
   * Whether the metadata was read since the clock of the {@linkplain #cache} last passed this reference, which spares
   * it once. Set by readers without a lock, cleared by the cache under its lock.
   */
  volatile boolean referenced;

  private ObjectMetadataRef(String key, ObjectMetadata metadata, Function<String, String> source,
                            ObjectMetadataCache cache) {
    this.key = key;
    this.metadata = metadata;
    this.source = source;
    this.cache = cache;
  }

  /**
   * A reference to metadata that is already in heap, e.g. the metadata of an object that was just stored, or of a
   * bucket that keeps its objects in memory. It can't be evicted until a store has written it and
   * {@linkplain #attach attached} it, since until then there is nothing to read it back from.
   *
   * @param metadata the metadata, not {@code null}.
   * @return the reference.
   */
  public static ObjectMetadataRef of(ObjectMetadata metadata) {
    return new ObjectMetadataRef(null, Objects.requireNonNull(metadata, "metadata"), null, null);
  }

  /**
   * A reference to the metadata of a key that is kept in a store, read the first time it is needed.
   *
   * @param key the object key.
   * @param source reads the persisted form of the metadata of a key, as JSON.
   * @param cache bounds how many such references keep their metadata in heap.
   * @return the reference.
   */
  public static ObjectMetadataRef lazy(String key, Function<String, String> source, ObjectMetadataCache cache) {
    return lazy(key, source, cache, null);
  }

  /**
   * A reference to the metadata of a key that is kept in a store, read the first time it is needed, whose store also
   * tells whether the latest version of the object is a delete marker.
   *
   * @param key the object key.
   * @param source reads the persisted form of the metadata of a key, as JSON.
   * @param cache bounds how many such references keep their metadata in heap.
   * @param latestDeleted whether the latest version is a delete marker; {@code null} if the store doesn't tell.
   * @return the reference.
   */
  public static ObjectMetadataRef lazy(String key, Function<String, String> source, ObjectMetadataCache cache,
                                       Boolean latestDeleted) {
    ObjectMetadataRef ref = new ObjectMetadataRef(Objects.requireNonNull(key, "key"), null,
        Objects.requireNonNull(source, "source"), Objects.requireNonNull(cache, "cache"));
    ref.latestDeleted = latestDeleted;
    return ref;
  }

  /**
   * A reference to the metadata of a key of a {@linkplain MetadataSnapshot}, read from the snapshot into an instance of
   * this reference's own the first time it is needed, and never evicted: the bucket that holds it keeps its metadata
   * in heap only, so what is changed on the instance has no other copy.
   *
   * @param key the object key.
   * @param snapshot reads the metadata of a key of the snapshot, as JSON.
   * @param latestDeleted whether the latest version is a delete marker.
   * @return the reference.
   */
  static ObjectMetadataRef copyOf(String key, Function<String, String> snapshot, boolean latestDeleted) {
    ObjectMetadataRef ref = new ObjectMetadataRef(Objects.requireNonNull(key, "key"), null,
        Objects.requireNonNull(snapshot, "snapshot"), null);
    ref.latestDeleted = latestDeleted;
    return ref;
  }

  /**
   * The metadata, read from the store if it is not in heap, and kept there.
   *
   * @return the metadata; never {@code null}.
   * @throws IllegalStateException if the store no longer holds the key, which the bucket that references it does.
   */
  public ObjectMetadata get() {
    ObjectMetadata inHeap = metadata;
    if (inHeap != null && tracked) {
      // Written only if it is not set yet, so that the readers of a hot key share its cache line instead of
      // invalidating it for each other.
      if (!referenced) {
        referenced = true;
      }
      return inHeap;
    }
    ObjectMetadata answer = inHeap == null ? load() : inHeap;
    ObjectMetadataCache bound = cache;
    if (bound != null) {
      bound.track(this);
    }
    return answer;
  }

  /**
   * The metadata, for the callers that walk the objects of a bucket, e.g. a listing. Reading it doesn't mark it as
   * read, and metadata that had to be read from the store is kept in heap only while the cache has room: walking a
   * bucket that is larger than the cache evicts nothing that the service serves, and a bucket that fits in the room
   * left is read from the store once, however often it is listed.
   *
   * @return the metadata; never {@code null}.
   */
  public ObjectMetadata scan() {
    ObjectMetadata inHeap = metadata;
    if (inHeap != null) {
      return inHeap;
    }
    ObjectMetadataCache bound = cache;
    if (bound != null && !bound.hasRoom()) {
      return read();
    }
    // Room may run out before it is tracked, which then evicts one reference, as a read would.
    ObjectMetadata loaded = load();
    if (bound != null) {
      bound.track(this);
    }
    return loaded;
  }

  /**
   * The metadata, without keeping it in heap if it had to be read: for the callers that walk every object of a bucket
   * once, e.g. counting them, which would otherwise evict everything that is cached in favour of what they walk, or
   * fill the cache with it.
   *
   * @return the metadata; never {@code null}.
   */
  public ObjectMetadata read() {
    ObjectMetadata inHeap = metadata;
    return inHeap == null ? parse(readJson()) : inHeap;
  }

  /**
   * The metadata as it is written, e.g. when a whole bucket is copied as JSON: a reference is written as the metadata
   * it stands for, and read back by {@linkplain com.robothy.s3.core.converters.deserializer.ObjectMetadataMapConverter}
   * as a reference that is loaded. Reading it doesn't cache it, so writing a bucket doesn't evict what is in use.
   *
   * @return the metadata.
   */
  @JsonValue
  public ObjectMetadata persisted() {
    return read();
  }

  /**
   * The metadata as JSON, e.g. to take a {@linkplain MetadataSnapshot}: as the store holds it if it isn't in heap, so
   * that what is only copied is not parsed.
   *
   * @return the JSON of the metadata.
   */
  String json() {
    ObjectMetadata inHeap = metadata;
    return inHeap == null ? readJson() : JsonUtils.toJson(inHeap);
  }

  /**
   * Whether the latest version of the object is a delete marker, which a listing asks of every key it steps over.
   * Answered from the metadata if it is in heap, else from what was recorded when it was last read or evicted, so a
   * listing of a versioned bucket full of deleted keys neither reads them from the store nor evicts what is cached in
   * favour of them. Only a reference that has never been read, of a store that didn't tell, reads its metadata, once,
   * without caching it.
   *
   * @return {@code true} if the latest version is a delete marker.
   */
  public boolean isLatestDeleted() {
    ObjectMetadata inHeap = metadata;
    if (inHeap != null) {
      return inHeap.isLatestDeleted();
    }
    Boolean known = latestDeleted;
    return known != null ? known : read().isLatestDeleted();
  }

  /**
   * Whether the metadata is in heap, i.e. whether {@linkplain #get()} answers without reading the store.
   *
   * @return {@code true} if the metadata is in heap.
   */
  public boolean isLoaded() {
    return metadata != null;
  }

  /**
   * An estimate of what holding this metadata costs, as the number of characters of its persisted form; {@code 0} if
   * it has neither been read from nor written to a store, e.g. an object that was just stored.
   *
   * @return the size of the persisted form.
   */
  public int persistedSize() {
    return persistedSize;
  }

  /**
   * Record the size of the persisted form of the metadata, called by a store that wrote it.
   *
   * @param size the number of characters written.
   */
  public void persistedSize(int size) {
    this.persistedSize = size;
  }

  /**
   * Keep the metadata in heap until it is written, because a change has taken hold of it. Changes are made on the
   * instance that {@linkplain #get()} answers, so dropping it would drop them.
   */
  public void pin() {
    // Under the lock that evict() checks it in, so that once this returns no eviction that saw it unpinned is pending.
    synchronized (this) {
      this.pinned = true;
    }
  }

  /**
   * Let the metadata be evicted again, called by a store that has written it.
   */
  public void unpin() {
    this.pinned = false;
  }

  /**
   * Give a reference that was created in heap something to read its metadata back from, called by a store that has
   * written it. Until then the metadata is the only copy and is kept whatever the cache holds; afterwards the
   * reference behaves like one that was read from the store, so a session that stores a million objects doesn't end
   * up holding the metadata of all of them.
   *
   * <p>Does nothing to a reference that has a source already, so writing an object again is not a special case.
   *
   * @param key the object key.
   * @param source reads the persisted form of the metadata of a key, as JSON.
   * @param cache bounds how many references keep their metadata in heap.
   */
  public void attach(String key, Function<String, String> source, ObjectMetadataCache cache) {
    if (this.source != null) {
      return;
    }
    synchronized (this) {
      if (this.source != null) {
        return;
      }
      this.key = Objects.requireNonNull(key, "key");
      this.cache = Objects.requireNonNull(cache, "cache");
      // Assigned last: it is what the other two are read together with, and what makes the reference evictable.
      this.source = Objects.requireNonNull(source, "source");
    }
  }

  /**
   * Drop the metadata from heap, so that it is read again when it is next needed. Does nothing to a reference that is
   * pinned, that has nothing to read it back from, or that no cache tracks, e.g. a {@linkplain #copyOf copy} of a
   * snapshot.
   *
   * @return {@code true} if the metadata was dropped.
   */
  public boolean evict() {
    if (pinned || source == null || cache == null) {
      return false;
    }
    // The cache evicts from any thread, without the lock of the bucket that is changing the key, so the check of the
    // pin and the drop must not be split by a pin(): the change would then be made on an instance that is gone.
    synchronized (this) {
      if (pinned) {
        return false;
      }
      ObjectMetadata inHeap = metadata;
      if (inHeap == null) {
        return false;
      }
      // Recorded before it is dropped, as it is what the store holds: only a written reference is unpinned.
      latestDeleted = inHeap.isLatestDeleted();
      return METADATA.compareAndSet(this, inHeap, null);
    }
  }

  /**
   * Read the metadata from the store, and publish it unless another reader did first, whose instance is answered then.
   *
   * <p>The store is read without holding a lock: a lock held across the read would make the readers of a cold key wait
   * for each other's disk read. Readers that race for a key may each read it, but all of them answer the instance that
   * was published first.
   */
  private ObjectMetadata load() {
    while (true) {
      ObjectMetadata inHeap = metadata;
      if (inHeap != null) {
        return inHeap;
      }
      ObjectMetadata parsed = parse(readJson());
      if (METADATA.compareAndSet(this, null, parsed)) {
        return parsed;
      }
      // Another reader published its instance; answer that one, or read again if it was evicted meanwhile.
    }
  }

  private String readJson() {
    Function<String, String> from = source;
    if (from == null) {
      // A reference with no source is never evicted, so its metadata is there; this can't be reached.
      throw new IllegalStateException("The metadata of an object that is only in memory is gone.");
    }
    String json = from.apply(key);
    if (json == null) {
      throw new IllegalStateException("The store no longer holds the metadata of object '" + key + "'.");
    }
    return json;
  }

  private ObjectMetadata parse(String json) {
    persistedSize = json.length();
    ObjectMetadata parsed = JsonUtils.fromJson(json, ObjectMetadata.class);
    // Read from where it is kept, so only what changes from here on needs writing.
    parsed.markPersisted();
    latestDeleted = parsed.isLatestDeleted();
    return parsed;
  }

  @Override
  public String toString() {
    return "ObjectMetadataRef(key=" + key + ", loaded=" + isLoaded() + ")";
  }

}
