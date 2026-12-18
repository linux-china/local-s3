package com.robothy.s3.core.model.internal;

import java.util.Arrays;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Bounds how much object metadata a LocalS3 service that reads its buckets from a store keeps in heap.
 *
 * <p>The buckets of such a service hold an {@linkplain ObjectMetadataRef} per key, which reads the metadata of its key
 * when something needs it. This keeps a bounded number of the references whose metadata was read, and evicts the
 * others, so that walking a bucket of a million objects costs the objects it walks rather than all of them. A reference
 * that a change has taken hold of is pinned until the change is written, and is kept whatever its age.
 *
 * <p>It evicts with a clock (second chance) rather than in order of use: a reference that is read while it is tracked
 * only sets a flag of its own, so the reads of the metadata in heap, which are most of them, don't serialize on this
 * cache. The lock is taken only to start tracking a reference, i.e. after its metadata was read from, or written to,
 * the store, which costs far more.
 *
 * <p>One cache serves every bucket of a service, so the bound is on the service rather than on each of its buckets: a
 * service with one large bucket gets the same heap as one with a thousand small ones.
 */
public final class ObjectMetadataCache {

  private static final Logger log = LoggerFactory.getLogger(ObjectMetadataCache.class);

  /**
   * The number of objects whose metadata is kept in heap by default.
   */
  public static final int DEFAULT_MAX_ENTRIES = 50_000;

  /**
   * Environment variable, or system property, that configures {@linkplain #maxEntries()}.
   */
  public static final String MAX_ENTRIES_VARIABLE = "LOCAL_S3_OBJECT_METADATA_CACHE_MAX_ENTRIES";

  /**
   * A cache that keeps everything, for the services that hold their objects in memory anyway.
   */
  public static ObjectMetadataCache unbounded() {
    return new ObjectMetadataCache(Integer.MAX_VALUE);
  }

  /**
   * A cache bounded by {@value #MAX_ENTRIES_VARIABLE}, or by {@linkplain #DEFAULT_MAX_ENTRIES}.
   *
   * @return a new cache.
   */
  public static ObjectMetadataCache bounded() {
    return new ObjectMetadataCache(maxEntriesVariable());
  }

  /**
   * A cache of a given size, for tests.
   *
   * @param maxEntries the number of objects whose metadata is kept in heap, positive.
   * @return a new cache.
   */
  public static ObjectMetadataCache bounded(int maxEntries) {
    if (maxEntries <= 0) {
      throw new IllegalArgumentException("maxEntries must be positive.");
    }
    return new ObjectMetadataCache(maxEntries);
  }

  private static final int INITIAL_CAPACITY = 64;

  /**
   * Guards the clock. Held only while a reference starts being tracked, never while metadata is read from a store.
   * Package private for the tests that hold it to show that a read of metadata in heap doesn't wait for it.
   */
  final ReentrantLock lock = new ReentrantLock();

  /**
   * The tracked references, the first {@linkplain #size} slots of it. Grown to {@linkplain #maxEntries} as references
   * are tracked, rather than allocated whole, since the bound may be set far above what a service reads.
   */
  private ObjectMetadataRef[] clock = new ObjectMetadataRef[0];

  /**
   * The number of tracked references. Volatile so that {@linkplain #hasRoom()} can be asked without the lock.
   */
  private volatile int size;

  /**
   * The slot that is looked at next for a reference to evict.
   */
  private int hand;

  private final int maxEntries;

  private ObjectMetadataCache(int maxEntries) {
    this.maxEntries = maxEntries;
  }

  /**
   * The number of objects whose metadata is kept in heap.
   *
   * @return the bound; {@linkplain Integer#MAX_VALUE} if the cache keeps everything.
   */
  public int maxEntries() {
    return maxEntries;
  }

  /**
   * The number of references that the cache tracks, i.e. whose metadata is in heap and may be evicted.
   *
   * @return the number of tracked references.
   */
  public int size() {
    return size;
  }

  /**
   * Whether a reference can be tracked without evicting another one: only then does a walk over the objects of a
   * bucket keep what it reads, see {@linkplain ObjectMetadataRef#scan()}.
   *
   * @return {@code true} if the cache holds fewer references than its bound.
   */
  boolean hasRoom() {
    return size < maxEntries;
  }

  /**
   * Start tracking a reference whose metadata is in heap, i.e. that was just read from, or written to, the store,
   * evicting a reference that was not read since the clock last passed it if the cache is at its bound. Does nothing to
   * a reference that is tracked already, or whose metadata is no longer in heap.
   *
   * <p>A reference starts unmarked, so that an object that is read once, e.g. by a client that downloads every object
   * of a bucket once, makes way before one that is read again.
   *
   * @param ref the reference whose metadata is in heap.
   */
  public void track(ObjectMetadataRef ref) {
    if (maxEntries == Integer.MAX_VALUE) {
      return;
    }
    lock.lock();
    try {
      // Checked under the lock that evicts, so that a tracked reference holds its metadata: a reader that loses a race
      // with an eviction doesn't take a slot for a reference that has nothing in heap.
      if (ref.tracked || !ref.isLoaded()) {
        return;
      }
      ref.referenced = false;
      ref.tracked = true;
      if (size < maxEntries) {
        if (size == clock.length) {
          clock = Arrays.copyOf(clock, (int) Math.min(maxEntries, Math.max(INITIAL_CAPACITY, 2L * clock.length)));
        }
        clock[size] = ref;
        size = size + 1;
        return;
      }
      clock[evictOne()] = ref;
    } finally {
      lock.unlock();
    }
  }

  /**
   * Sweep the clock from the hand for a reference that was not read since the hand last passed it, sparing the ones
   * that were, and evict it. Ends within two turns, since a turn unmarks every reference it spares.
   *
   * @return the slot of the evicted reference, with the hand past it.
   */
  private int evictOne() {
    while (true) {
      int slot = hand;
      hand = slot + 1 == size ? 0 : slot + 1;
      ObjectMetadataRef candidate = clock[slot];
      if (candidate.referenced) {
        candidate.referenced = false;
        continue;
      }
      // A pinned reference keeps its metadata and is simply no longer tracked: it is tracked again when it is written,
      // or read. Sparing it instead would let the references of a change that was rolled back, which stay pinned and
      // are never read again, fill the clock and leave it unable to evict anything.
      candidate.evict();
      candidate.tracked = false;
      return slot;
    }
  }

  /**
   * Stop tracking every reference, e.g. when the data of a service is replaced.
   */
  public void clear() {
    lock.lock();
    try {
      for (int i = 0; i < size; i++) {
        clock[i].tracked = false;
      }
      clock = new ObjectMetadataRef[0];
      size = 0;
      hand = 0;
    } finally {
      lock.unlock();
    }
  }

  private static int maxEntriesVariable() {
    String value = System.getProperty(MAX_ENTRIES_VARIABLE, System.getenv(MAX_ENTRIES_VARIABLE));
    if (value == null || value.isBlank()) {
      return DEFAULT_MAX_ENTRIES;
    }
    try {
      int parsed = Integer.parseInt(value.trim());
      if (parsed > 0) {
        return parsed;
      }
    } catch (NumberFormatException _) {
      // Reported below.
    }
    log.warn("Ignoring {}={}: expected a positive integer.", MAX_ENTRIES_VARIABLE, value);
    return DEFAULT_MAX_ENTRIES;
  }

}
