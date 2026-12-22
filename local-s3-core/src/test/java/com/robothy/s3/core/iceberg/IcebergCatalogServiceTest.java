package com.robothy.s3.core.iceberg;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.robothy.s3.core.service.manager.LocalS3Manager;
import com.robothy.s3.core.service.manager.iceberg.LocalS3IcebergManager;
import com.robothy.s3.core.storage.LocalS3Store;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.mockito.InOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The Iceberg catalog driven directly, in the documents of the REST protocol.
 *
 * <p>{@code IcebergRestCatalogIntegrationTest} of {@code local-s3-integration-test} drives the same catalog through
 * the real Iceberg client, which is what proves the metadata it writes is a table. These tests cover what is awkward
 * to provoke through a client that retries and refreshes on its own: a commit whose requirement no longer holds, a
 * commit that lost the race for the pointer, and the shape of the failures a client reads.
 */
class IcebergCatalogServiceTest {

  private static final String SCHEMA = """
      {"type":"struct","schema-id":0,"fields":[
        {"id":1,"name":"id","required":true,"type":"long"},
        {"id":2,"name":"name","required":false,"type":"string"}]}""";

  private IcebergCatalogService catalog;

  private IcebergMetadataFiles files;

  @BeforeEach
  void createCatalog() {
    LocalS3Manager s3Manager = LocalS3Manager.createInMemoryS3Manager();
    s3Manager.bucketService().createBucket("warehouse");
    LocalS3IcebergManager manager = LocalS3IcebergManager.createInMemory(null, s3Manager.bucketService(),
        s3Manager.objectService(), "s3://warehouse/", false);
    catalog = manager.icebergCatalogService();
    files = new IcebergMetadataFiles(s3Manager.bucketService(), s3Manager.objectService());
  }

  @Test
  void a_table_is_created_under_the_warehouse_and_loaded_back() {
    catalog.createNamespace(namespaceRequest("db"));
    ObjectNode created = createTable("db", "orders");

    String metadataLocation = created.path("metadata-location").asString();
    assertTrue(metadataLocation.startsWith("s3://warehouse/db/orders/metadata/00000-"),
        "A new table is placed under the warehouse: " + metadataLocation);
    assertTrue(metadataLocation.endsWith(".metadata.json"));
    assertEquals("s3://warehouse/db/orders", created.path("metadata").path("location").asString());
    assertEquals(2, created.path("metadata").path("format-version").asInt());
    // last-column-id is what a later commit asserts against, so it must be the largest id of the schema.
    assertEquals(2, created.path("metadata").path("last-column-id").asInt());
    assertEquals(-1, created.path("metadata").path("current-snapshot-id").asLong());
    assertNotNull(created.path("metadata").path("table-uuid").asString());

    ObjectNode loaded = catalog.loadTable(IcebergIdentifier.of(List.of("db"), "orders"), false);
    assertEquals(metadataLocation, loaded.path("metadata-location").asString());
    assertEquals(created.path("metadata").path("table-uuid").asString(),
        loaded.path("metadata").path("table-uuid").asString());
  }

  @Test
  void a_commit_whose_requirement_no_longer_holds_is_refused_as_a_commit_failure() {
    catalog.createNamespace(namespaceRequest("db"));
    ObjectNode created = createTable("db", "orders");
    String uuid = created.path("metadata").path("table-uuid").asString();

    // A commit that asserts the UUID of another table: the table moved under the writer.
    ObjectNode stale = IcebergJson.read("""
        {"requirements":[{"type":"assert-table-uuid","uuid":"00000000-0000-0000-0000-000000000000"}],
         "updates":[{"action":"set-properties","updates":{"owner":"tester"}}]}""");
    IcebergCatalogException failure = assertThrows(IcebergCatalogException.class,
        () -> catalog.updateTable(IcebergIdentifier.of(List.of("db"), "orders"), stale, false));
    assertEquals(409, failure.status());
    assertEquals("CommitFailedException", failure.type(),
        "A client only retries a commit when the failure is a CommitFailedException.");

    // The same commit with the right UUID is applied.
    ObjectNode good = IcebergJson.read("""
        {"requirements":[{"type":"assert-table-uuid","uuid":"%s"}],
         "updates":[{"action":"set-properties","updates":{"owner":"tester"}}]}""".formatted(uuid));
    ObjectNode committed = catalog.updateTable(IcebergIdentifier.of(List.of("db"), "orders"), good, false);
    assertEquals("tester", committed.path("metadata").path("properties").path("owner").asString());
    assertFalse(metadataLocation(committed).equals(created.path("metadata-location").asString()),
        "A commit writes a new metadata file rather than overwriting the current one.");
  }

  @Test
  void a_commit_records_the_file_it_supersedes_so_that_the_versions_can_be_walked_back() {
    catalog.createNamespace(namespaceRequest("db"));
    ObjectNode created = createTable("db", "orders");
    String first = created.path("metadata-location").asString();

    ObjectNode committed = catalog.updateTable(IcebergIdentifier.of(List.of("db"), "orders"),
        IcebergJson.read("""
            {"requirements":[],"updates":[{"action":"set-properties","updates":{"owner":"tester"}}]}"""), false);

    assertEquals(1, committed.path("metadata").path("metadata-log").size());
    assertEquals(first, committed.path("metadata").path("metadata-log").get(0).path("metadata-file").asString());
    assertTrue(metadataLocation(committed).contains("/00001-"), "The second version is numbered 00001.");
  }

  @Test
  void an_append_moves_the_main_branch_and_records_the_snapshot() {
    catalog.createNamespace(namespaceRequest("db"));
    createTable("db", "orders");

    ObjectNode commit = IcebergJson.read("""
        {"requirements":[{"type":"assert-ref-snapshot-id","ref":"main","snapshot-id":null}],
         "updates":[
           {"action":"add-snapshot","snapshot":{"snapshot-id":42,"sequence-number":1,"timestamp-ms":1700000000000,
             "manifest-list":"s3://warehouse/db/orders/metadata/snap-42.avro","summary":{"operation":"append"}}},
           {"action":"set-snapshot-ref","ref-name":"main","type":"branch","snapshot-id":42}]}""");
    ObjectNode committed = catalog.updateTable(IcebergIdentifier.of(List.of("db"), "orders"), commit, false);

    ObjectNode metadata = (ObjectNode) committed.get("metadata");
    assertEquals(42, metadata.path("current-snapshot-id").asLong());
    assertEquals(1, metadata.path("last-sequence-number").asLong());
    assertEquals(1, metadata.path("snapshots").size());
    assertEquals(42, metadata.path("refs").path("main").path("snapshot-id").asLong());
    assertEquals(1, metadata.path("snapshot-log").size());
    assertEquals(1700000000000L, metadata.path("snapshot-log").get(0).path("timestamp-ms").asLong());

    // The same commit again: main is no longer absent, so the writer is told the branch moved.
    IcebergCatalogException failure = assertThrows(IcebergCatalogException.class,
        () -> catalog.updateTable(IcebergIdentifier.of(List.of("db"), "orders"), commit, false));
    assertEquals(409, failure.status());
    assertEquals("CommitFailedException", failure.type());
  }

  @Test
  void a_rollback_to_an_existing_snapshot_is_logged_at_the_time_of_the_commit() {
    catalog.createNamespace(namespaceRequest("db"));
    createTable("db", "orders");
    IcebergIdentifier orders = IcebergIdentifier.of(List.of("db"), "orders");
    long now = System.currentTimeMillis();
    long first = now - 600_000;
    long second = now - 300_000;

    for (long[] snapshot : new long[][] {{1, first}, {2, second}}) {
      catalog.updateTable(orders, IcebergJson.read("""
          {"requirements":[],
           "updates":[
             {"action":"add-snapshot","snapshot":{"snapshot-id":%d,%s"sequence-number":%d,"timestamp-ms":%d,
               "manifest-list":"s3://warehouse/db/orders/metadata/snap-%d.avro","summary":{"operation":"append"}}},
             {"action":"set-snapshot-ref","ref-name":"main","type":"branch","snapshot-id":%d}]}""".formatted(
          snapshot[0], snapshot[0] == 1 ? "" : "\"parent-snapshot-id\":1,", snapshot[0], snapshot[1], snapshot[0],
          snapshot[0])), false);
    }
    long rollback = System.currentTimeMillis();
    ObjectNode committed = catalog.updateTable(orders, IcebergJson.read("""
        {"requirements":[{"type":"assert-ref-snapshot-id","ref":"main","snapshot-id":2}],
         "updates":[{"action":"set-snapshot-ref","ref-name":"main","type":"branch","snapshot-id":1}]}"""), false);

    ObjectNode metadata = (ObjectNode) committed.get("metadata");
    assertEquals(1, metadata.path("current-snapshot-id").asLong());
    JsonNode log = metadata.path("snapshot-log");
    assertEquals(3, log.size());
    assertEquals(first, log.get(0).path("timestamp-ms").asLong());
    assertEquals(second, log.get(1).path("timestamp-ms").asLong());
    assertEquals(1, log.get(2).path("snapshot-id").asLong());
    long logged = log.get(2).path("timestamp-ms").asLong();
    assertTrue(logged >= rollback,
        "Iceberg refuses to load a snapshot log that goes back in time, so a rollback is logged when it happens.");
    assertEquals(logged, metadata.path("last-updated-ms").asLong());
    assertFalse(IcebergJson.write(committed).contains("__"));
  }

  @Test
  void a_snapshot_replaced_on_main_within_the_same_commit_is_not_logged() {
    catalog.createNamespace(namespaceRequest("db"));
    createTable("db", "orders");
    IcebergIdentifier orders = IcebergIdentifier.of(List.of("db"), "orders");
    catalog.updateTable(orders, IcebergJson.read(appendAndPublish(1, null)), false);

    ObjectNode committed = catalog.updateTable(orders, IcebergJson.read("""
        {"requirements":[],"updates":[%s,%s]}""".formatted(
        appendAndPublishUpdates(2, 1L), appendAndPublishUpdates(3, 2L))), false);

    assertEquals(List.of(1L, 3L), snapshotLog(committed));
  }

  @Test
  void removing_a_snapshot_drops_the_snapshot_log_before_it() {
    catalog.createNamespace(namespaceRequest("db"));
    createTable("db", "orders");
    IcebergIdentifier orders = IcebergIdentifier.of(List.of("db"), "orders");
    catalog.updateTable(orders, IcebergJson.read(appendAndPublish(1, null)), false);
    catalog.updateTable(orders, IcebergJson.read(appendAndPublish(2, 1L)), false);
    catalog.updateTable(orders, IcebergJson.read(appendAndPublish(3, 2L)), false);

    ObjectNode committed = catalog.updateTable(orders, IcebergJson.read("""
        {"requirements":[],"updates":[{"action":"remove-snapshots","snapshot-ids":[2]}]}"""), false);

    // Keeping s1 would let a time-travel read between the commits of s2 and s3 land on s1.
    assertEquals(List.of(3L), snapshotLog(committed));
  }

  private static String appendAndPublish(long snapshotId, Long parentId) {
    return """
        {"requirements":[],"updates":[%s]}""".formatted(appendAndPublishUpdates(snapshotId, parentId));
  }

  private static String appendAndPublishUpdates(long snapshotId, Long parentId) {
    return """
        {"action":"add-snapshot","snapshot":{"snapshot-id":%d,%s"sequence-number":%d,"timestamp-ms":%d,
          "manifest-list":"s3://warehouse/db/orders/metadata/snap-%d.avro","summary":{"operation":"append"}}},
        {"action":"set-snapshot-ref","ref-name":"main","type":"branch","snapshot-id":%d}""".formatted(snapshotId,
        parentId == null ? "" : "\"parent-snapshot-id\":" + parentId + ",", snapshotId,
        System.currentTimeMillis(), snapshotId, snapshotId);
  }

  private static List<Long> snapshotLog(ObjectNode loadTableResult) {
    List<Long> ids = new ArrayList<>();
    loadTableResult.path("metadata").path("snapshot-log").forEach(entry -> ids.add(entry.path("snapshot-id").asLong()));
    return ids;
  }

  @Test
  void a_property_both_removed_and_set_is_refused() {
    catalog.createNamespace(namespaceRequest("db"));
    IcebergCatalogException failure = assertThrows(IcebergCatalogException.class,
        () -> catalog.updateNamespaceProperties(List.of("db"), IcebergJson.read("""
            {"removals":["k"],"updates":{"k":"v"}}""")));
    assertEquals(422, failure.status());
    assertEquals("UnprocessableEntityException", failure.type());
  }

  @Test
  void removing_a_snapshot_removes_its_statistics_too() {
    catalog.createNamespace(namespaceRequest("db"));
    createTable("db", "orders");
    IcebergIdentifier orders = IcebergIdentifier.of(List.of("db"), "orders");

    catalog.updateTable(orders, IcebergJson.read("""
        {"requirements":[],
         "updates":[
           {"action":"add-snapshot","snapshot":{"snapshot-id":1,"sequence-number":1,"timestamp-ms":1700000000000,
             "manifest-list":"s3://warehouse/db/orders/metadata/snap-1.avro","summary":{"operation":"append"}}},
           {"action":"add-snapshot","snapshot":{"snapshot-id":2,"parent-snapshot-id":1,"sequence-number":2,
             "timestamp-ms":1700000001000,"manifest-list":"s3://warehouse/db/orders/metadata/snap-2.avro",
             "summary":{"operation":"append"}}},
           {"action":"set-snapshot-ref","ref-name":"main","type":"branch","snapshot-id":2},
           {"action":"set-statistics","statistics":{"snapshot-id":1,"statistics-path":"s3://warehouse/s1.puffin",
             "file-size-in-bytes":10,"file-footer-size-in-bytes":5,"blob-metadata":[]}},
           {"action":"set-statistics","statistics":{"snapshot-id":2,"statistics-path":"s3://warehouse/s2.puffin",
             "file-size-in-bytes":10,"file-footer-size-in-bytes":5,"blob-metadata":[]}},
           {"action":"set-partition-statistics","partition-statistics":{"snapshot-id":1,
             "statistics-path":"s3://warehouse/p1.parquet","file-size-in-bytes":10}}]}"""), false);

    ObjectNode committed = catalog.updateTable(orders, IcebergJson.read("""
        {"requirements":[],"updates":[{"action":"remove-snapshots","snapshot-ids":[1]}]}"""), false);

    ObjectNode metadata = (ObjectNode) committed.get("metadata");
    assertEquals(1, metadata.path("snapshots").size());
    assertEquals(1, metadata.path("statistics").size(),
        "Expiring a snapshot deletes its puffin file, so the metadata must stop referring to it.");
    assertEquals(2, metadata.path("statistics").get(0).path("snapshot-id").asLong());
    assertEquals(0, metadata.path("partition-statistics").size());
  }

  @Test
  void an_added_schema_spec_or_sort_order_never_overwrites_an_existing_one() {
    catalog.createNamespace(namespaceRequest("db"));
    createTable("db", "orders");
    IcebergIdentifier orders = IcebergIdentifier.of(List.of("db"), "orders");

    // Each names ID 0, which is taken by something different: like Iceberg, the ID is re-assigned.
    ObjectNode metadata = (ObjectNode) catalog.updateTable(orders, IcebergJson.read("""
        {"requirements":[],
         "updates":[
           {"action":"add-schema","schema":{"type":"struct","schema-id":0,"fields":[
             {"id":1,"name":"zzz","required":true,"type":"string"}]}},
           {"action":"add-spec","spec":{"spec-id":0,"fields":[
             {"source-id":1,"field-id":1000,"name":"id_bucket","transform":"bucket[4]"}]}},
           {"action":"set-default-spec","spec-id":-1},
           {"action":"add-sort-order","sort-order":{"order-id":0,"fields":[
             {"source-id":1,"transform":"identity","direction":"asc","null-order":"nulls-first"}]}},
           {"action":"set-default-sort-order","sort-order-id":-1}]}"""), false).get("metadata");

    assertEquals(2, metadata.path("schemas").size());
    assertEquals(0, metadata.path("current-schema-id").asInt(), "No set-current-schema was sent.");
    assertEquals("long", metadata.path("schemas").get(0).path("fields").get(0).path("type").asString());
    assertEquals(1, metadata.path("schemas").get(1).path("schema-id").asInt());
    assertEquals(2, metadata.path("partition-specs").size());
    assertEquals(1, metadata.path("default-spec-id").asInt());
    assertEquals(2, metadata.path("sort-orders").size());
    assertEquals(1, metadata.path("default-sort-order-id").asInt());

    // Adding one that is already there, under whatever ID, reuses it, and -1 resolves to it.
    metadata = (ObjectNode) catalog.updateTable(orders, IcebergJson.read("""
        {"requirements":[],
         "updates":[
           {"action":"add-schema","schema":%s},
           {"action":"set-current-schema","schema-id":-1},
           {"action":"add-spec","spec":{"spec-id":7,"fields":[]}},
           {"action":"set-default-spec","spec-id":-1}]}""".formatted(SCHEMA.replace("\"schema-id\":0",
        "\"schema-id\":5"))), false).get("metadata");
    assertEquals(2, metadata.path("schemas").size());
    assertEquals(0, metadata.path("current-schema-id").asInt());
    assertEquals(2, metadata.path("partition-specs").size());
    assertEquals(0, metadata.path("default-spec-id").asInt());
  }

  @Test
  void the_fields_of_a_partition_spec_never_share_an_id() {
    catalog.createNamespace(namespaceRequest("db"));
    String fields = """
        [{"source-id":1,"name":"a","transform":"bucket[2]"},
         {"source-id":1,"field-id":%d,"name":"b","transform":"bucket[3]"},
         {"source-id":1,"name":"c","transform":"bucket[4]"}]""";
    ObjectNode created = catalog.createTable(List.of("db"), IcebergJson.read("""
        {"name":"orders","schema":%s,"partition-spec":{"fields":%s}}""".formatted(SCHEMA, fields.formatted(1000))));
    assertEquals(List.of(1001, 1000, 1002), partitionFieldIds(created, 0));

    // The IDs of an added spec continue after those of the table.
    IcebergIdentifier orders = IcebergIdentifier.of(List.of("db"), "orders");
    String addSpec = """
        {"requirements":[],"updates":[{"action":"add-spec","spec":{"fields":%s}}]}""";
    ObjectNode committed = catalog.updateTable(orders, IcebergJson.read(addSpec.formatted(
        fields.replace("bucket", "truncate").formatted(1003))), false);
    assertEquals(List.of(1004, 1003, 1005), partitionFieldIds(committed, 1));
    assertEquals(1005, committed.path("metadata").path("last-partition-id").asInt());

    String repeated = """
        [{"source-id":1,"field-id":1006,"name":"a","transform":"void"},
         {"source-id":1,"field-id":1006,"name":"b","transform":"identity"}]""";
    for (Executable request : List.<Executable>of(
        () -> catalog.updateTable(orders, IcebergJson.read(addSpec.formatted(repeated)), false),
        () -> catalog.createTable(List.of("db"), IcebergJson.read("""
            {"name":"repeated","schema":%s,"partition-spec":{"fields":%s}}""".formatted(SCHEMA, repeated))))) {
      IcebergCatalogException refused = assertThrows(IcebergCatalogException.class, request);
      assertEquals(400, refused.status());
      assertEquals("Invalid partition spec: multiple fields for id 1006", refused.getMessage());
    }
    assertEquals(2, catalog.loadTable(orders, false).path("metadata").path("partition-specs").size());
    assertFalse(catalog.tableExists(IcebergIdentifier.of(List.of("db"), "repeated"), false));
  }

  private static List<Integer> partitionFieldIds(ObjectNode loadTableResult, int spec) {
    List<Integer> ids = new ArrayList<>();
    loadTableResult.path("metadata").path("partition-specs").get(spec).path("fields")
        .forEach(field -> ids.add(field.path("field-id").asInt()));
    return ids;
  }

  @Test
  void a_snapshot_built_on_a_stale_table_is_refused_even_on_another_branch() {
    catalog.createNamespace(namespaceRequest("db"));
    catalog.createTable(List.of("db"), IcebergJson.read("""
        {"name":"orders","schema":%s,"properties":{"format-version":"3"}}""".formatted(SCHEMA)));
    IcebergIdentifier orders = IcebergIdentifier.of(List.of("db"), "orders");
    catalog.updateTable(orders, IcebergJson.read(snapshotCommit("main", 1, null, 1, 0)), false);

    // Two writers read the table at snapshot 1, and each commits to a branch of its own.
    ObjectNode committed = catalog.updateTable(orders, IcebergJson.read(snapshotCommit("main", 2, 1L, 2, 10)), false);
    assertEquals(20, committed.path("metadata").path("next-row-id").asLong());
    IcebergCatalogException stale = assertThrows(IcebergCatalogException.class,
        () -> catalog.updateTable(orders, IcebergJson.read(snapshotCommit("b", 3, 1L, 2, 10)), false));
    assertEquals(409, stale.status());
    assertEquals("CommitFailedException", stale.type(),
        "The second writer must refresh and retry, or its rows would reuse the row IDs of the first.");

    // A snapshot built on the refreshed table is accepted.
    committed = catalog.updateTable(orders, IcebergJson.read(snapshotCommit("b", 3, 1L, 3, 20)), false);
    assertEquals(30, committed.path("metadata").path("next-row-id").asLong());
    assertEquals(3, committed.path("metadata").path("last-sequence-number").asLong());

    IcebergCatalogException missing = assertThrows(IcebergCatalogException.class,
        () -> catalog.updateTable(orders, IcebergJson.read(snapshotCommit("c", 4, 3L, 4, null)), false));
    assertEquals(400, missing.status());
  }

  /** A commit that adds a snapshot of 10 rows and points {@code ref} at it. */
  private static String snapshotCommit(String ref, long snapshotId, Long parentId, long sequenceNumber,
                                       Integer firstRowId) {
    return """
        {"requirements":[],
         "updates":[
           {"action":"add-snapshot","snapshot":{"snapshot-id":%d,%s"sequence-number":%d,%s"added-rows":10,
             "timestamp-ms":1700000000000,"manifest-list":"s3://warehouse/db/orders/metadata/snap-%d.avro",
             "summary":{"operation":"append"}}},
           {"action":"set-snapshot-ref","ref-name":"%s","type":"branch","snapshot-id":%d}]}""".formatted(
        snapshotId, parentId == null ? "" : "\"parent-snapshot-id\":" + parentId + ",", sequenceNumber,
        firstRowId == null ? "" : "\"first-row-id\":" + firstRowId + ",", snapshotId, ref, snapshotId);
  }

  @Test
  void a_staged_create_writes_nothing_until_its_transaction_commits() {
    catalog.createNamespace(namespaceRequest("db"));
    ObjectNode request = IcebergJson.read(
        """
        {"name":"staged","stage-create":true,"schema":%s}""".formatted(SCHEMA));

    ObjectNode staged = catalog.createTable(List.of("db"), request);
    assertNull(staged.get("metadata-location"), "A staged create has no metadata file yet.");
    assertFalse(catalog.tableExists(IcebergIdentifier.of(List.of("db"), "staged"), false));

    // The transaction of the client then creates it with an assert-create requirement.
    ObjectNode commit = IcebergJson.read("""
        {"requirements":[{"type":"assert-create"}],
         "updates":[
           {"action":"assign-uuid","uuid":"11111111-1111-1111-1111-111111111111"},
           {"action":"upgrade-format-version","format-version":2},
           {"action":"add-schema","schema":%s},
           {"action":"set-current-schema","schema-id":-1},
           {"action":"set-location","location":"s3://warehouse/db/staged"}]}""".formatted(SCHEMA));
    ObjectNode committed = catalog.updateTable(IcebergIdentifier.of(List.of("db"), "staged"), commit, false);

    assertTrue(catalog.tableExists(IcebergIdentifier.of(List.of("db"), "staged"), false));
    assertEquals("11111111-1111-1111-1111-111111111111", committed.path("metadata").path("table-uuid").asString());
    assertEquals(0, committed.path("metadata").path("current-schema-id").asInt());
    assertEquals(2, committed.path("metadata").path("last-column-id").asInt());
    // The fields LocalS3 uses to resolve "the schema I just added" must never reach a client.
    assertFalse(IcebergJson.write(committed).contains("__last-added"));

    // A second assert-create now finds the table there.
    assertEquals("CommitFailedException", assertThrows(IcebergCatalogException.class,
        () -> catalog.updateTable(IcebergIdentifier.of(List.of("db"), "staged"), commit, false)).type());
  }

  @Test
  void a_namespace_that_holds_something_is_not_dropped() {
    catalog.createNamespace(namespaceRequest("db"));
    catalog.createNamespace(namespaceRequest("db", "schema"));

    // db holds the namespace db.schema.
    IcebergCatalogException holdsNamespace = assertThrows(IcebergCatalogException.class,
        () -> catalog.dropNamespace(List.of("db")));
    assertEquals(409, holdsNamespace.status());
    assertEquals("NamespaceNotEmptyException", holdsNamespace.type());

    // db.schema holds nothing yet, so it is dropped; once it holds a table it isn't.
    catalog.dropNamespace(List.of("db", "schema"));
    catalog.createNamespace(namespaceRequest("db", "schema"));
    catalog.createTable(List.of("db", "schema"),
        IcebergJson.read("""
            {"name":"items","schema":%s}""".formatted(SCHEMA)));
    assertEquals("NamespaceNotEmptyException", assertThrows(IcebergCatalogException.class,
        () -> catalog.dropNamespace(List.of("db", "schema"))).type(),
        "A namespace that holds a table is not empty either.");

    // Dropping the table empties it again.
    catalog.dropTable(IcebergIdentifier.of(List.of("db", "schema"), "items"), false, false);
    catalog.dropNamespace(List.of("db", "schema"));
    assertFalse(catalog.namespaceExists(List.of("db", "schema")));
  }

  @Test
  void a_purge_deletes_the_metadata_kept_elsewhere_with_write_metadata_path() {
    catalog.createNamespace(namespaceRequest("db"));
    ObjectNode created = catalog.createTable(List.of("db"),
        IcebergJson.read("""
            {"name":"orders","schema":%s,"properties":{"write.metadata.path":"s3://warehouse/meta/orders"}}"""
            .formatted(SCHEMA)));
    String metadataLocation = created.path("metadata-location").asString();
    assertTrue(metadataLocation.startsWith("s3://warehouse/meta/orders/"), metadataLocation);
    files.write("s3://warehouse/db/orders/data/part-0.parquet", "data");
    files.write("s3://warehouse/meta/orders/snap-1.avro", "manifest list");

    catalog.dropTable(IcebergIdentifier.of(List.of("db"), "orders"), false, true);

    assertThrows(IcebergCatalogException.class, () -> files.read(metadataLocation));
    assertThrows(IcebergCatalogException.class, () -> files.read("s3://warehouse/meta/orders/snap-1.avro"));
    assertThrows(IcebergCatalogException.class, () -> files.read("s3://warehouse/db/orders/data/part-0.parquet"));
  }

  @Test
  void a_purge_leaves_a_location_outside_the_warehouse_alone() {
    files.createBucketIfAbsent("s3://app-data");
    files.write("s3://app-data/shared/unrelated.csv", "not the table's");
    catalog.createNamespace(namespaceRequest("db"));
    catalog.createTable(List.of("db"), IcebergJson.read("""
        {"name":"orders","schema":%s,"location":"s3://app-data/shared"}""".formatted(SCHEMA)));

    catalog.dropTable(IcebergIdentifier.of(List.of("db"), "orders"), false, true);

    assertNotNull(files.read("s3://app-data/shared/unrelated.csv"));
    assertFalse(catalog.tableExists(IcebergIdentifier.of(List.of("db"), "orders"), false));
  }

  @Test
  void a_purge_keeps_a_metadata_directory_another_table_still_uses() {
    catalog.createNamespace(namespaceRequest("db"));
    String request = """
        {"name":"%s","schema":%s,"properties":{"write.metadata.path":"s3://warehouse/shared-meta"}}""";
    catalog.createTable(List.of("db"), IcebergJson.read(request.formatted("first", SCHEMA)));
    String second = catalog.createTable(List.of("db"), IcebergJson.read(request.formatted("second", SCHEMA)))
        .path("metadata-location").asString();

    catalog.dropTable(IcebergIdentifier.of(List.of("db"), "first"), false, true);

    assertNotNull(files.read(second));
  }

  @Test
  void a_purge_keeps_the_data_of_a_table_located_under_it_whose_metadata_is_elsewhere() {
    catalog.createNamespace(namespaceRequest("db"));
    catalog.createTable(List.of("db"), IcebergJson.read("""
        {"name":"outer","schema":%s,"location":"s3://warehouse/db/outer"}""".formatted(SCHEMA)));
    String inner = catalog.createTable(List.of("db"), IcebergJson.read("""
        {"name":"inner","schema":%s,"location":"s3://warehouse/db/outer/inner",
         "properties":{"write.metadata.path":"s3://warehouse/meta/inner"}}""".formatted(SCHEMA)))
        .path("metadata-location").asString();
    assertTrue(inner.startsWith("s3://warehouse/meta/inner/"), inner);
    files.write("s3://warehouse/db/outer/inner/data/part-0.parquet", "inner's data");

    catalog.dropTable(IcebergIdentifier.of(List.of("db"), "outer"), false, true);

    assertFalse(catalog.tableExists(IcebergIdentifier.of(List.of("db"), "outer"), false));
    assertNotNull(files.read("s3://warehouse/db/outer/inner/data/part-0.parquet"));
    assertNotNull(files.read(inner));
  }

  @Test
  void a_purge_follows_a_commit_that_moved_the_table_while_it_was_being_dropped() {
    LocalS3Manager s3Manager = LocalS3Manager.createInMemoryS3Manager();
    s3Manager.bucketService().createBucket("warehouse");
    IcebergCatalogStore store = spy(IcebergCatalogStore.create(LocalS3Store.inMemory()));
    IcebergCatalogService racing = new IcebergCatalogService(store, files = new IcebergMetadataFiles(
        s3Manager.bucketService(), s3Manager.objectService()), "s3://warehouse/");
    racing.createNamespace(namespaceRequest("db"));
    racing.createTable(List.of("db"), IcebergJson.read("""
        {"name":"orders","schema":%s}""".formatted(SCHEMA)));
    IcebergIdentifier orders = IcebergIdentifier.of(List.of("db"), "orders");
    files.write("s3://warehouse/moved/orders/data/part-0.parquet", "data");

    // A commit that moves the table lands between reading the locations to purge and removing the record.
    AtomicBoolean raced = new AtomicBoolean();
    doAnswer(invocation -> {
      if (raced.compareAndSet(false, true)) {
        racing.updateTable(orders, IcebergJson.read("""
            {"requirements":[],"updates":[{"action":"set-location","location":"s3://warehouse/moved/orders"}]}"""),
            false);
      }
      return invocation.callRealMethod();
    }).when(store).removeTable(any(IcebergTableRecord.class));

    racing.dropTable(orders, false, true);

    assertFalse(racing.tableExists(orders, false));
    assertThrows(IcebergCatalogException.class,
        () -> files.read("s3://warehouse/moved/orders/data/part-0.parquet"),
        "The location the commit moved the table to is purged, not only the one read before it.");
  }

  @Test
  void a_commit_that_loses_the_race_deletes_the_metadata_file_it_wrote() {
    LocalS3Manager s3Manager = LocalS3Manager.createInMemoryS3Manager();
    s3Manager.bucketService().createBucket("warehouse");
    IcebergCatalogStore store = spy(IcebergCatalogStore.create(LocalS3Store.inMemory()));
    IcebergCatalogService racing = new IcebergCatalogService(store, new IcebergMetadataFiles(
        s3Manager.bucketService(), s3Manager.objectService()), "s3://warehouse/");
    racing.createNamespace(namespaceRequest("db"));
    racing.createTable(List.of("db"), IcebergJson.read("""
        {"name":"orders","schema":%s}""".formatted(SCHEMA)));
    IcebergIdentifier orders = IcebergIdentifier.of(List.of("db"), "orders");

    // Another writer commits between the loser writing its metadata file and moving the pointer.
    AtomicBoolean raced = new AtomicBoolean();
    doAnswer(invocation -> {
      if (raced.compareAndSet(false, true)) {
        racing.updateTable(orders, IcebergJson.read("""
            {"requirements":[],"updates":[{"action":"set-properties","updates":{"winner":"true"}}]}"""), false);
      }
      return invocation.callRealMethod();
    }).when(store).replaceTable(any(IcebergTableRecord.class), any(IcebergTableRecord.class));

    IcebergCatalogException lost = assertThrows(IcebergCatalogException.class,
        () -> racing.updateTable(orders, IcebergJson.read("""
            {"requirements":[],"updates":[{"action":"set-properties","updates":{"loser":"true"}}]}"""), false));
    assertEquals(409, lost.status());

    List<String> metadataFiles = keysUnder(s3Manager, "db/orders/metadata/");
    assertEquals(2, metadataFiles.size(), "Only the create and the winning commit keep a file: " + metadataFiles);
    assertTrue(metadataFiles.contains(metadataLocation(racing.loadTable(orders, false))
        .substring("s3://warehouse/".length())));
  }

  @Test
  void a_transaction_that_fails_deletes_the_metadata_files_it_wrote() {
    LocalS3Manager s3Manager = LocalS3Manager.createInMemoryS3Manager();
    s3Manager.bucketService().createBucket("warehouse");
    IcebergCatalogStore store = spy(IcebergCatalogStore.create(LocalS3Store.inMemory()));
    IcebergCatalogService racing = new IcebergCatalogService(store, new IcebergMetadataFiles(
        s3Manager.bucketService(), s3Manager.objectService()), "s3://warehouse/");
    racing.createNamespace(namespaceRequest("db"));
    for (String name : List.of("a", "b")) {
      racing.createTable(List.of("db"), IcebergJson.read("""
          {"name":"%s","schema":%s}""".formatted(name, SCHEMA)));
    }
    IcebergIdentifier b = IcebergIdentifier.of(List.of("db"), "b");
    String aBefore = metadataLocation(racing.loadTable(IcebergIdentifier.of(List.of("db"), "a"), false));

    // b is committed to after the transaction prepared it, so the transaction moves a, loses b and rolls a back.
    AtomicBoolean raced = new AtomicBoolean();
    doAnswer(invocation -> {
      IcebergTableRecord expected = invocation.getArgument(0);
      if (expected.name().equals("b") && raced.compareAndSet(false, true)) {
        racing.updateTable(b, IcebergJson.read("""
            {"requirements":[],"updates":[{"action":"set-properties","updates":{"winner":"true"}}]}"""), false);
      }
      return invocation.callRealMethod();
    }).when(store).moveTable(any(), any());

    assertThrows(IcebergCatalogException.class, () -> racing.commitTransaction(transactionOverAAndB()));

    assertEquals(aBefore, metadataLocation(racing.loadTable(IcebergIdentifier.of(List.of("db"), "a"), false)));
    assertEquals(1, keysUnder(s3Manager, "db/a/metadata/").size(), "The rolled back file of a is deleted.");
    assertEquals(2, keysUnder(s3Manager, "db/b/metadata/").size(), "Only the create and the winner of b keep a file.");
  }

  @Test
  void a_transaction_moves_every_pointer_back_whatever_failed() {
    for (String failure : List.of("move", "write")) {
      LocalS3Manager s3Manager = LocalS3Manager.createInMemoryS3Manager();
      IcebergCatalogStore store = spy(IcebergCatalogStore.create(LocalS3Store.inMemory()));
      IcebergCatalogService failing = catalogWithAAndB(s3Manager, store);
      IcebergIdentifier a = IcebergIdentifier.of(List.of("db"), "a");
      IcebergIdentifier b = IcebergIdentifier.of(List.of("db"), "b");
      List<String> before = List.of(metadataLocation(failing.loadTable(a, false)),
          metadataLocation(failing.loadTable(b, false)));

      IllegalStateException full = new IllegalStateException("No space left on device");
      if ("move".equals(failure)) {
        doCallRealMethod().doThrow(full).doCallRealMethod().when(store).moveTable(any(), any());
      } else {
        doThrow(full).doCallRealMethod().when(store).commit();
      }
      assertSame(full, assertThrows(RuntimeException.class, () -> failing.commitTransaction(transactionOverAAndB())));

      assertEquals(before, List.of(metadataLocation(failing.loadTable(a, false)),
          metadataLocation(failing.loadTable(b, false))), "Failed to " + failure);
      assertEquals(2, keysUnder(s3Manager, "db/").size(), "Only the creates keep a file.");
      failing.commitTransaction(transactionOverAAndB());
      assertEquals("v", failing.loadTable(b, false).at("/metadata/properties/k").asString());
    }
  }

  /** MVStore writes the changes made so far with each commit, so a pointer that is committed alone can stay alone. */
  @Test
  void a_transaction_writes_its_pointers_together() {
    IcebergCatalogStore store = spy(IcebergCatalogStore.create(LocalS3Store.inMemory()));
    IcebergCatalogService transacting = catalogWithAAndB(LocalS3Manager.createInMemoryS3Manager(), store);
    clearInvocations(store);

    transacting.commitTransaction(transactionOverAAndB());

    InOrder order = inOrder(store);
    order.verify(store, times(2)).moveTable(any(), any());
    order.verify(store).commit();
    verify(store).commit();
  }

  /** MVStore closes itself when it fails to write: what it has in memory is read then, but can't be changed. */
  @Test
  void a_metadata_file_that_a_pointer_is_left_on_is_kept() {
    IcebergCatalogStore store = spy(IcebergCatalogStore.create(LocalS3Store.inMemory()));
    IcebergCatalogService closing = catalogWithAAndB(LocalS3Manager.createInMemoryS3Manager(), store);
    IllegalStateException full = new IllegalStateException("No space left on device");
    IllegalStateException closed = new IllegalStateException("This map is closed");

    doThrow(full).when(store).commit();
    doCallRealMethod().doCallRealMethod().doThrow(closed).when(store).moveTable(any(), any());
    assertSame(full, assertThrows(RuntimeException.class, () -> closing.commitTransaction(transactionOverAAndB())));
    for (String name : List.of("a", "b")) {
      assertEquals("v", closing.loadTable(IcebergIdentifier.of(List.of("db"), name), false)
          .at("/metadata/properties/k").asString());
    }

    doCallRealMethod().when(store).moveTable(any(), any());
    IcebergIdentifier a = IcebergIdentifier.of(List.of("db"), "a");
    assertSame(full, assertThrows(RuntimeException.class, () -> closing.updateTable(a, IcebergJson.read("""
        {"requirements":[],"updates":[{"action":"set-properties","updates":{"k":"alone"}}]}"""), false)));
    assertEquals("alone", closing.loadTable(a, false).at("/metadata/properties/k").asString());
  }

  private static IcebergCatalogService catalogWithAAndB(LocalS3Manager s3Manager, IcebergCatalogStore store) {
    s3Manager.bucketService().createBucket("warehouse");
    IcebergCatalogService service = new IcebergCatalogService(store, new IcebergMetadataFiles(
        s3Manager.bucketService(), s3Manager.objectService()), "s3://warehouse/");
    service.createNamespace(namespaceRequest("db"));
    for (String name : List.of("a", "b")) {
      service.createTable(List.of("db"), IcebergJson.read("""
          {"name":"%s","schema":%s}""".formatted(name, SCHEMA)));
    }
    return service;
  }

  private static ObjectNode transactionOverAAndB() {
    String change = """
        {"identifier":{"namespace":["db"],"name":"%s"},"requirements":[],
         "updates":[{"action":"set-properties","updates":{"k":"v"}}]}""";
    return IcebergJson.read("""
        {"table-changes":[%s,%s]}""".formatted(change.formatted("a"), change.formatted("b")));
  }

  private static List<String> keysUnder(LocalS3Manager s3Manager, String prefix) {
    List<String> keys = new ArrayList<>();
    s3Manager.objectService().listObjectVersions("warehouse", null, null, 1000, prefix, null)
        .getVersions().forEach(version -> keys.add(version.key()));
    return keys;
  }

  @Test
  void a_missing_namespace_and_a_missing_table_are_told_apart() {
    IcebergCatalogException missingNamespace = assertThrows(IcebergCatalogException.class,
        () -> catalog.loadNamespace(List.of("nope")));
    assertEquals(404, missingNamespace.status());
    assertEquals("NoSuchNamespaceException", missingNamespace.type());

    catalog.createNamespace(namespaceRequest("db"));
    IcebergCatalogException missingTable = assertThrows(IcebergCatalogException.class,
        () -> catalog.loadTable(IcebergIdentifier.of(List.of("db"), "nope"), false));
    assertEquals(404, missingTable.status());
    assertEquals("NoSuchTableException", missingTable.type(),
        "The type is how a client tells a missing table from a missing namespace.");
  }

  @Test
  void nested_namespaces_are_listed_under_their_parent_only() {
    catalog.createNamespace(namespaceRequest("db"));
    catalog.createNamespace(namespaceRequest("db", "schema"));
    catalog.createNamespace(namespaceRequest("db", "schema", "inner"));
    catalog.createNamespace(namespaceRequest("other"));

    assertEquals(2, catalog.listNamespaces(List.of()).path("namespaces").size());
    assertEquals(1, catalog.listNamespaces(List.of("db")).path("namespaces").size());
    assertEquals("schema", catalog.listNamespaces(List.of("db")).path("namespaces").get(0).get(1).asString());
    assertEquals(1, catalog.listNamespaces(List.of("db", "schema")).path("namespaces").size());
    assertEquals(0, catalog.listNamespaces(List.of("other")).path("namespaces").size());
  }

  @Test
  void a_nested_namespace_created_without_its_parent_is_listed_under_it() {
    catalog.createNamespace(namespaceRequest("x"));
    catalog.createNamespace(namespaceRequest("a", "b", "c"));

    assertEquals("[[\"a\"],[\"x\"]]", catalog.listNamespaces(List.of()).path("namespaces").toString());
    assertEquals("[[\"a\",\"b\"]]", catalog.listNamespaces(List.of("a")).path("namespaces").toString());
    assertEquals("[[\"a\",\"b\",\"c\"]]",
        catalog.listNamespaces(List.of("a", "b")).path("namespaces").toString());
    assertFalse(catalog.namespaceExists(List.of("a")), "The parent is listed, not created.");
    assertEquals(404, assertThrows(IcebergCatalogException.class,
        () -> catalog.listNamespaces(List.of("nope"))).status());
    assertEquals(404, assertThrows(IcebergCatalogException.class,
        () -> catalog.listNamespaces(List.of("a", "b", "c", "d"))).status());
  }

  @Test
  void register_with_overwrite_moves_an_existing_table_to_the_file() {
    catalog.createNamespace(namespaceRequest("db"));
    String one = createTable("db", "one").path("metadata-location").asString();
    createTable("db", "two");

    IcebergCatalogException taken = assertThrows(IcebergCatalogException.class,
        () -> catalog.registerTable(List.of("db"), registerRequest("two", one, false), false));
    assertEquals(409, taken.status());

    ObjectNode result = catalog.registerTable(List.of("db"), registerRequest("two", one, true), false);
    assertEquals(one, result.path("metadata-location").asString());
    IcebergIdentifier identifier = IcebergIdentifier.of(List.of("db"), "two");
    assertEquals(one, catalog.metadataLocationOf(identifier));

    ObjectNode created = catalog.registerTable(List.of("db"), registerRequest("three", one, true), false);
    assertEquals(one, created.path("metadata-location").asString(), "An overwrite of a free name registers it.");
  }

  @Test
  void register_with_overwrite_does_not_replace_a_view() {
    catalog.createNamespace(namespaceRequest("db"));
    String one = createTable("db", "one").path("metadata-location").asString();
    catalog.registerTable(List.of("db"), registerRequest("view", one, false), true);

    IcebergCatalogException taken = assertThrows(IcebergCatalogException.class,
        () -> catalog.registerTable(List.of("db"), registerRequest("view", one, true), false));
    assertEquals(409, taken.status());
    assertTrue(catalog.tableExists(IcebergIdentifier.of(List.of("db"), "view"), true));
  }

  @Test
  void a_table_of_one_namespace_is_not_a_table_of_another_with_the_same_prefix() {
    catalog.createNamespace(namespaceRequest("db"));
    catalog.createNamespace(namespaceRequest("db", "schema"));
    createTable("db", "orders");
    ObjectNode nested = catalog.createTable(List.of("db", "schema"),
        IcebergJson.read("""
            {"name":"items","schema":%s}""".formatted(SCHEMA)));
    assertNotNull(nested.path("metadata-location").asString());

    assertEquals(1, catalog.listTables(List.of("db"), false).path("identifiers").size());
    assertEquals("orders",
        catalog.listTables(List.of("db"), false).path("identifiers").get(0).path("name").asString());
    assertEquals(1, catalog.listTables(List.of("db", "schema"), false).path("identifiers").size());
    assertEquals("items",
        catalog.listTables(List.of("db", "schema"), false).path("identifiers").get(0).path("name").asString());
  }

  @Test
  void a_location_outside_the_object_store_is_refused() {
    catalog.createNamespace(namespaceRequest("db"));
    ObjectNode request = IcebergJson.read("""
        {"name":"elsewhere","location":"file:///tmp/orders","schema":%s}""".formatted(SCHEMA));

    IcebergCatalogException refused = assertThrows(IcebergCatalogException.class,
        () -> catalog.createTable(List.of("db"), request));
    assertEquals(400, refused.status());
    assertTrue(refused.getMessage().contains("s3://"), refused.getMessage());
  }

  @Test
  void an_update_that_the_catalog_does_not_know_is_refused_rather_than_ignored() {
    catalog.createNamespace(namespaceRequest("db"));
    createTable("db", "orders");

    IcebergCatalogException refused = assertThrows(IcebergCatalogException.class,
        () -> catalog.updateTable(IcebergIdentifier.of(List.of("db"), "orders"),
            IcebergJson.read("""
                {"requirements":[],"updates":[{"action":"teleport-table","to":"mars"}]}"""), false));
    assertEquals(400, refused.status(),
        "Silently dropping an update would answer the client metadata it never asked for.");
  }

  @Test
  void main_cannot_be_set_to_a_tag() {
    catalog.createNamespace(namespaceRequest("db"));
    createTable("db", "orders");
    IcebergIdentifier orders = IcebergIdentifier.of(List.of("db"), "orders");
    catalog.updateTable(orders, IcebergJson.read(appendAndPublish(1, null)), false);

    IcebergCatalogException refused = assertThrows(IcebergCatalogException.class,
        () -> catalog.updateTable(orders, IcebergJson.read("""
            {"requirements":[],"updates":[{"action":"set-snapshot-ref","ref-name":"main","type":"tag","snapshot-id":1}]}
            """), false));
    assertEquals(400, refused.status());
  }

  @Test
  void a_transaction_without_changes_or_changing_a_table_twice_is_refused() {
    catalog.createNamespace(namespaceRequest("db"));
    createTable("db", "orders");

    IcebergCatalogException empty = assertThrows(IcebergCatalogException.class,
        () -> catalog.commitTransaction(IcebergJson.read("""
            {"table-changes":[]}""")));
    assertEquals(400, empty.status());

    String change = """
        {"identifier":{"namespace":["db"],"name":"orders"},"requirements":[],
         "updates":[{"action":"set-properties","updates":{"k":"v"}}]}""";
    IcebergCatalogException twice = assertThrows(IcebergCatalogException.class,
        () -> catalog.commitTransaction(IcebergJson.read("""
            {"table-changes":[%s,%s]}""".formatted(change, change))));
    assertEquals(400, twice.status(), "The second change could only ever lose its compare-and-set to the first.");
  }

  @Test
  void replacing_a_view_with_what_it_already_says_logs_nothing() {
    catalog.createNamespace(namespaceRequest("db"));
    IcebergIdentifier view = createView("v", "select 1", "spark");

    ObjectNode replaced = catalog.updateTable(view, replaceView(2, "select 1", "spark"), true);

    JsonNode metadata = replaced.path("metadata");
    assertEquals(1, metadata.path("current-version-id").asInt());
    assertEquals(1, metadata.path("versions").size());
    assertEquals(1, metadata.path("version-log").size());
  }

  @Test
  void a_view_version_made_current_again_is_logged_at_the_time_of_the_commit() {
    catalog.createNamespace(namespaceRequest("db"));
    IcebergIdentifier view = createView("v", "select 1", "spark");
    catalog.updateTable(view, replaceView(2, "select 2", "spark"), true);

    long reactivated = System.currentTimeMillis();
    ObjectNode committed = catalog.updateTable(view, IcebergJson.read("""
        {"requirements":[],"updates":[{"action":"set-current-view-version","view-version-id":1}]}"""), true);

    JsonNode log = committed.path("metadata").path("version-log");
    assertEquals(3, log.size());
    assertEquals(1, log.get(2).path("version-id").asInt());
    assertTrue(log.get(2).path("timestamp-ms").asLong() >= reactivated,
        "Version 1 was made long before it became current again.");
  }

  @Test
  void a_view_keeps_only_its_newest_versions() {
    catalog.createNamespace(namespaceRequest("db"));
    IcebergIdentifier view = createView("v", "select 1", "spark");
    catalog.updateTable(view, IcebergJson.read("""
        {"requirements":[],"updates":[{"action":"set-properties","updates":{"version.history.num-entries":"2"}}]}"""),
        true);
    catalog.updateTable(view, replaceView(2, "select 2", "spark"), true);
    ObjectNode committed = catalog.updateTable(view, replaceView(3, "select 3", "spark"), true);

    JsonNode metadata = committed.path("metadata");
    List<Integer> versions = new ArrayList<>();
    metadata.path("versions").forEach(version -> versions.add(version.path("version-id").asInt()));
    assertEquals(List.of(2, 3), versions);
    List<Integer> log = new ArrayList<>();
    metadata.path("version-log").forEach(entry -> log.add(entry.path("version-id").asInt()));
    assertEquals(List.of(2, 3), log);
  }

  @Test
  void replacing_a_view_must_keep_its_dialects_unless_allowed_not_to() {
    catalog.createNamespace(namespaceRequest("db"));
    IcebergIdentifier view = createView("v", "select 1", "spark");

    IcebergCatalogException refused = assertThrows(IcebergCatalogException.class,
        () -> catalog.updateTable(view, replaceView(2, "select 1", "trino"), true));
    assertEquals(400, refused.status());

    catalog.updateTable(view, IcebergJson.read("""
        {"requirements":[],"updates":[{"action":"set-properties","updates":{"replace.drop-dialect.allowed":"true"}}]}"""),
        true);
    ObjectNode replaced = catalog.updateTable(view, replaceView(2, "select 1", "trino"), true);
    assertEquals(2, replaced.path("metadata").path("current-version-id").asInt());
  }

  @Test
  void the_uuid_of_a_view_cannot_be_reassigned() {
    catalog.createNamespace(namespaceRequest("db"));
    IcebergIdentifier view = createView("v", "select 1", "spark");
    String uuid = catalog.loadTable(view, true).path("metadata").path("view-uuid").asString();

    ObjectNode same = catalog.updateTable(view, IcebergJson.read("""
        {"requirements":[],"updates":[{"action":"assign-uuid","uuid":"%s"},
          {"action":"add-schema","schema":%s}]}""".formatted(uuid, SCHEMA)), true);
    assertFalse(same.path("metadata").has("last-column-id"), "last-column-id belongs to a table.");

    IcebergCatalogException refused = assertThrows(IcebergCatalogException.class,
        () -> catalog.updateTable(view, IcebergJson.read("""
            {"requirements":[],"updates":[{"action":"assign-uuid","uuid":"00000000-0000-0000-0000-000000000000"}]}"""),
            true));
    assertEquals(400, refused.status());
  }

  private IcebergIdentifier createView(String name, String sql, String dialect) {
    catalog.createView(List.of("db"), IcebergJson.read("""
        {"name":"%s","schema":%s,"view-version":%s}""".formatted(name, SCHEMA, viewVersion(1, sql, dialect))));
    return IcebergIdentifier.of(List.of("db"), name);
  }

  private static ObjectNode replaceView(int versionId, String sql, String dialect) {
    return IcebergJson.read("""
        {"requirements":[],"updates":[{"action":"add-view-version","view-version":%s},
          {"action":"set-current-view-version","view-version-id":-1}]}""".formatted(
        viewVersion(versionId, sql, dialect)));
  }

  private static String viewVersion(int versionId, String sql, String dialect) {
    return """
        {"version-id":%d,"timestamp-ms":%d,"schema-id":0,"summary":{},"default-namespace":["db"],
         "representations":[{"type":"sql","sql":"%s","dialect":"%s"}]}""".formatted(versionId,
        System.currentTimeMillis() - 600_000, sql, dialect);
  }

  private ObjectNode createTable(String namespace, String name) {
    return catalog.createTable(List.of(namespace),
        IcebergJson.read("""
            {"name":"%s","schema":%s}""".formatted(name, SCHEMA)));
  }

  private static ObjectNode registerRequest(String name, String metadataLocation, boolean overwrite) {
    ObjectNode request = IcebergJson.newObject();
    request.put("name", name);
    request.put("metadata-location", metadataLocation);
    request.put("overwrite", overwrite);
    return request;
  }

  private static ObjectNode namespaceRequest(String... levels) {
    ObjectNode request = IcebergJson.newObject();
    var namespace = request.putArray("namespace");
    for (String level : levels) {
      namespace.add(level);
    }
    return request;
  }

  private static String metadataLocation(ObjectNode loadTableResult) {
    return loadTableResult.path("metadata-location").asString();
  }

}
