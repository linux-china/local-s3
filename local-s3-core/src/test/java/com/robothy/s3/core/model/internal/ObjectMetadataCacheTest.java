package com.robothy.s3.core.model.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.robothy.s3.core.util.JsonUtils;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class ObjectMetadataCacheTest {

  private final Map<String, String> store = new ConcurrentHashMap<>();

  private final AtomicInteger reads = new AtomicInteger();

  @Test
  void keepsOnlyTheMetadataThatWasReadMostRecently() {
    ObjectMetadataCache cache = ObjectMetadataCache.bounded(2);
    ObjectMetadataRef a = ref("a", cache);
    ObjectMetadataRef b = ref("b", cache);
    ObjectMetadataRef c = ref("c", cache);

    a.get();
    b.get();
    assertEquals(2, reads.get());
    assertTrue(a.isLoaded());
    assertTrue(b.isLoaded());

    c.get();
    assertFalse(a.isLoaded(), "The metadata read longest ago is dropped once the bound is reached.");
    assertTrue(b.isLoaded());
    assertTrue(c.isLoaded());
    assertEquals(2, cache.size());

    // Reading it again reads the store again, and answers the same metadata.
    assertEquals("a", a.get().getLatestVersion());
    assertEquals(4, reads.get());
    assertFalse(b.isLoaded(), "b was read longest ago now.");
  }

  @Test
  void readingAgainKeepsTheMetadataThatIsInUse() {
    ObjectMetadataCache cache = ObjectMetadataCache.bounded(2);
    ObjectMetadataRef a = ref("a", cache);
    ObjectMetadataRef b = ref("b", cache);
    ObjectMetadataRef c = ref("c", cache);

    a.get();
    b.get();
    a.get(); // a is in use, so b is the one that was read longest ago.
    c.get();

    assertTrue(a.isLoaded());
    assertFalse(b.isLoaded());
    assertTrue(c.isLoaded());
  }

  @Test
  void keepsTheMetadataOfAChangeThatHasNotBeenWritten() {
    ObjectMetadataCache cache = ObjectMetadataCache.bounded(1);
    ObjectMetadataRef changing = ref("a", cache);
    ObjectMetadata changed = changing.get();
    changing.pin();

    ref("b", cache).get();
    ref("c", cache).get();

    assertTrue(changing.isLoaded(), "A pinned reference keeps the metadata that the change is being made on.");
    assertSame(changed, changing.get(), "The change is made on the metadata that is still answered.");

    // Written: it may be dropped now, and is tracked again by the read above.
    changing.unpin();
    ref("d", cache).get();
    ref("e", cache).get();
    assertFalse(changing.isLoaded());
  }

  @Test
  void aReferenceThatIsOnlyInHeapIsNeverDropped() {
    ObjectMetadataCache cache = ObjectMetadataCache.bounded(1);
    ObjectMetadataRef inHeap = ObjectMetadataRef.of(objectMetadata("a"));

    assertFalse(inHeap.evict(), "There is nothing to read it back from.");
    assertTrue(inHeap.isLoaded());

    // Once a store has written it, it can be dropped and read back.
    store.put("a", JsonUtils.toJson(inHeap.persisted()));
    inHeap.attach("a", this::read, cache);
    assertTrue(inHeap.evict());
    assertFalse(inHeap.isLoaded());
    assertEquals("a", inHeap.get().getLatestVersion());
  }

  @Test
  void anUnboundedCacheDropsNothing() {
    ObjectMetadataCache cache = ObjectMetadataCache.unbounded();
    ObjectMetadataRef a = ref("a", cache);
    a.get();
    for (int i = 0; i < 100; i++) {
      ref("k" + i, cache).get();
    }
    assertTrue(a.isLoaded());
    assertEquals(0, cache.size(), "An unbounded cache tracks nothing: it never has to choose.");
  }

  /**
   * A reference that was pinned and then abandoned, e.g. by a change that was rolled back and reloaded its bucket,
   * is dropped from the cache rather than kept: keeping it would grow the cache without bound and leave it unable to
   * evict anything.
   */
  @Test
  void abandonedPinnedReferencesDoNotFillTheCache() {
    ObjectMetadataCache cache = ObjectMetadataCache.bounded(2);
    for (int i = 0; i < 50; i++) {
      ObjectMetadataRef abandoned = ref("abandoned" + i, cache);
      abandoned.get();
      abandoned.pin();
    }
    assertTrue(cache.size() <= 2, "The cache holds " + cache.size() + " entries.");
  }

  /**
   * A read of metadata that is in heap only marks its reference as read: it doesn't wait for the lock of the cache,
   * which every read of the service took before, one at a time.
   */
  @Test
  void aReadOfMetadataInHeapDoesNotWaitForTheCache() throws Exception {
    ObjectMetadataCache cache = ObjectMetadataCache.bounded(2);
    ObjectMetadataRef a = ref("a", cache);
    ObjectMetadata loaded = a.get();

    CountDownLatch locked = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
      Future<?> holder = executor.submit(() -> {
        cache.lock.lock();
        try {
          locked.countDown();
          release.await();
        } finally {
          cache.lock.unlock();
        }
        return null;
      });
      assertTrue(locked.await(10, TimeUnit.SECONDS));
      try {
        Future<ObjectMetadata> read = executor.submit(a::get);
        assertSame(loaded, read.get(10, TimeUnit.SECONDS), "The read answers while another thread holds the lock.");
        assertTrue(a.referenced, "The read is recorded on the reference.");
      } finally {
        release.countDown();
      }
      holder.get(10, TimeUnit.SECONDS);
    }
  }

  /**
   * A walk, e.g. a listing, keeps what it reads while the cache has room, so a bucket that fits is read from the store
   * once however often it is listed; once the cache is full, it reads what is not in heap without keeping it.
   */
  @Test
  void aWalkKeepsWhatItReadsOnlyWhileTheCacheHasRoom() {
    ObjectMetadataCache cache = ObjectMetadataCache.bounded(3);
    List<ObjectMetadataRef> fits = List.of(ref("a", cache), ref("b", cache), ref("c", cache));
    fits.forEach(ObjectMetadataRef::scan);
    fits.forEach(ObjectMetadataRef::scan);
    assertEquals(3, reads.get(), "Listed twice, read from the store once.");
    assertEquals(3, cache.size());

    ObjectMetadataRef d = ref("d", cache);
    assertEquals("d", d.scan().getLatestVersion());
    assertEquals("d", d.scan().getLatestVersion());
    assertEquals(5, reads.get(), "With no room left, what is walked is read each time.");
    assertFalse(d.isLoaded());
    assertTrue(fits.stream().allMatch(ObjectMetadataRef::isLoaded), "Nothing is evicted in favour of the walk.");
    assertEquals(3, cache.size());
  }

  /**
   * Walking a bucket that is larger than the cache leaves the metadata that the reads of objects use in heap, where a
   * listing used to evict all of it in favour of what it listed.
   */
  @Test
  void aWalkDoesNotEvictWhatIsInUse() {
    ObjectMetadataCache cache = ObjectMetadataCache.bounded(2);
    ObjectMetadataRef a = ref("a", cache);
    ObjectMetadataRef b = ref("b", cache);
    a.get();
    b.get();

    List<ObjectMetadataRef> walked = new ArrayList<>();
    for (int i = 0; i < 50; i++) {
      walked.add(ref("k" + i, cache));
    }
    walked.forEach(ObjectMetadataRef::scan);

    assertTrue(a.isLoaded());
    assertTrue(b.isLoaded());
    assertTrue(walked.stream().noneMatch(ObjectMetadataRef::isLoaded));
    int before = reads.get();
    a.get();
    b.get();
    assertEquals(before, reads.get(), "What is in use is still answered from heap.");
  }

  /**
   * A walk doesn't mark what it reads as read either: what only a listing reads makes way first once a read needs the
   * room.
   */
  @Test
  void aWalkDoesNotMarkWhatItReadsAsRead() {
    ObjectMetadataCache cache = ObjectMetadataCache.bounded(2);
    ObjectMetadataRef listed = ref("listed", cache);
    ObjectMetadataRef read = ref("read", cache);
    // Read first, so that it is the first the clock looks at: only the mark of a read spares it.
    read.get();
    listed.scan();
    read.get();
    listed.scan();

    ref("c", cache).get();
    assertFalse(listed.isLoaded(), "Only listed, so it is evicted first, though it was listed after the last read.");
    assertTrue(read.isLoaded());
  }

  /**
   * Readers of many threads, most of whose reads find the metadata in heap, keep the cache within its bound, and every
   * reference that is tracked holds its metadata.
   */
  @Test
  void concurrentReadersKeepTheCacheWithinItsBound() throws Exception {
    int bound = 50;
    ObjectMetadataCache cache = ObjectMetadataCache.bounded(bound);
    List<ObjectMetadataRef> refs = new ArrayList<>();
    for (int i = 0; i < 500; i++) {
      refs.add(ref("k" + i, cache));
    }
    try (ExecutorService executor = Executors.newFixedThreadPool(8)) {
      List<Future<?>> readers = new ArrayList<>();
      for (int t = 0; t < 8; t++) {
        int seed = t;
        readers.add(executor.submit(() -> {
          Random random = new Random(seed);
          for (int i = 0; i < 50_000; i++) {
            // A skewed choice, so that some references are hot and others are read once in a while.
            int index = random.nextInt(4) == 0 ? random.nextInt(refs.size()) : random.nextInt(bound / 2);
            ObjectMetadataRef ref = refs.get(index);
            String version = (i % 3 == 0 ? ref.scan() : ref.get()).getLatestVersion();
            if (!version.equals("k" + index)) {
              throw new AssertionError("Read " + version + " for k" + index);
            }
          }
          return null;
        }));
      }
      for (Future<?> reader : readers) {
        reader.get(60, TimeUnit.SECONDS);
      }
    }

    long loaded = refs.stream().filter(ObjectMetadataRef::isLoaded).count();
    assertTrue(cache.size() <= bound, "The cache tracks " + cache.size() + " references.");
    assertTrue(loaded <= bound, loaded + " references hold their metadata.");
    assertTrue(refs.stream().filter(ref -> ref.tracked).allMatch(ObjectMetadataRef::isLoaded),
        "A tracked reference holds its metadata.");
    assertEquals(loaded, refs.stream().filter(ref -> ref.tracked).count(), "A loaded reference is tracked.");
  }

  /**
   * Once cleared, the references that were tracked are tracked again when they are read, and fall under the bound
   * again, rather than being taken for tracked ones and kept for good.
   */
  @Test
  void aClearedCacheTracksWhatIsReadAgain() {
    ObjectMetadataCache cache = ObjectMetadataCache.bounded(2);
    ObjectMetadataRef a = ref("a", cache);
    ObjectMetadataRef b = ref("b", cache);
    a.get();
    b.get();

    cache.clear();
    assertEquals(0, cache.size());
    a.get();
    b.get();
    assertEquals(2, cache.size());

    ref("c", cache).get();
    ref("d", cache).get();
    assertFalse(a.isLoaded());
    assertFalse(b.isLoaded());
  }

  private ObjectMetadataRef ref(String key, ObjectMetadataCache cache) {
    store.put(key, JsonUtils.toJson(objectMetadata(key)));
    return ObjectMetadataRef.lazy(key, this::read, cache);
  }

  private String read(String key) {
    reads.incrementAndGet();
    return store.get(key);
  }

  private static ObjectMetadata objectMetadata(String versionId) {
    VersionedObjectMetadata version = new VersionedObjectMetadata();
    version.setEtag("etag-" + versionId);
    version.setSize(1L);
    return new ObjectMetadata(versionId, version);
  }

}
