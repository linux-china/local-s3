package com.robothy.s3.core.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.io.InputStream;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class TransactionalStorageTest {

  private final Storage delegate = Storage.createInMemory();

  private final TransactionalStorage storage = new TransactionalStorage(delegate);

  @Test
  void deletesImmediatelyOutsideTransaction() {
    Long id = storage.put("Hello".getBytes());
    storage.delete(id);
    assertFalse(delegate.isExist(id));
    assertEquals(id, storage.delete(id), "Deleting missing content does nothing.");
  }

  @Test
  void commitDeletesTheDeletedObjects() {
    Long existing = storage.put("Hello".getBytes());

    assertTrue(storage.begin());
    Long written = storage.put("Hi".getBytes());
    storage.delete(existing);
    assertTrue(storage.isExist(existing), "Deletion is deferred until commit.");
    assertEquals(666L, storage.delete(666L), "Deleting missing content does nothing.");
    storage.commit();

    assertFalse(delegate.isExist(existing));
    assertArrayEquals("Hi".getBytes(), delegate.getBytes(written));
  }

  @Test
  void rollbackKeepsTheDeletedObjectsAndDeletesTheWrittenOnes() {
    Long existing = storage.put("Hello".getBytes());

    assertTrue(storage.begin());
    Long written = storage.put("Hi".getBytes());
    storage.put(existing, "Hello again".getBytes());
    storage.delete(existing);
    storage.rollback();

    assertFalse(delegate.isExist(written));
    assertArrayEquals("Hello again".getBytes(), delegate.getBytes(existing),
        "Overwritten objects existed before the transaction and are kept.");
  }

  /**
   * A deletion within a transaction is recorded and performed without asking the underlying storage whether the content
   * exists, which a file system answers with a system call per object; the underlying storage tells content that is
   * gone itself. Only a rollback asks, since a write is recorded before it is made.
   */
  @Test
  void deletesWithoutAskingWhetherTheContentExists() {
    AtomicInteger lookups = new AtomicInteger();
    Storage counting = new Storage() {
      @Override
      public Long put(Long id, byte[] data) {
        return delegate.put(id, data);
      }

      @Override
      public Long put(Long id, InputStream data) {
        return delegate.put(id, data);
      }

      @Override
      public long size(Long id) {
        return delegate.size(id);
      }

      @Override
      public byte[] getBytes(Long id) {
        return delegate.getBytes(id);
      }

      @Override
      public InputStream getInputStream(Long id) {
        return delegate.getInputStream(id);
      }

      @Override
      public InputStream getInputStream(Long id, long position, long length) {
        return delegate.getInputStream(id, position, length);
      }

      @Override
      public Long delete(Long id) {
        return delegate.delete(id);
      }

      @Override
      public boolean isExist(Long id) {
        lookups.incrementAndGet();
        return delegate.isExist(id);
      }
    };
    TransactionalStorage storage = new TransactionalStorage(counting);
    List<Long> ids = List.of(delegate.put("a".getBytes()), delegate.put("b".getBytes()), 666L);

    assertTrue(storage.begin());
    ids.forEach(storage::delete);
    storage.commitLater().run();

    assertEquals(0, lookups.get());
    assertFalse(delegate.isExist(ids.get(0)));
    assertFalse(delegate.isExist(ids.get(1)));

    assertTrue(storage.begin());
    Long written = storage.put(7L, "written".getBytes());
    storage.rollback();
    assertFalse(delegate.isExist(written));
  }

  @Test
  void onlyTheOutermostCallerOwnsTheTransaction() {
    assertTrue(storage.begin());
    assertFalse(storage.begin());
    storage.commit();
    assertThrows(IllegalStateException.class, storage::commit);
    assertThrows(IllegalStateException.class, storage::rollback);
  }

}
