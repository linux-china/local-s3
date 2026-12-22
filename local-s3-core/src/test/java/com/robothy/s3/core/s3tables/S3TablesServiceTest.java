package com.robothy.s3.core.s3tables;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

import com.robothy.s3.core.iceberg.IcebergCatalogException;
import com.robothy.s3.core.iceberg.IcebergCatalogService;
import com.robothy.s3.core.iceberg.IcebergCatalogStore;
import com.robothy.s3.core.iceberg.IcebergIdentifier;
import com.robothy.s3.core.iceberg.IcebergJson;
import com.robothy.s3.core.iceberg.IcebergMetadataFiles;
import com.robothy.s3.core.service.BucketService;
import com.robothy.s3.core.service.manager.LocalS3Manager;
import com.robothy.s3.core.service.manager.s3tables.LocalS3TablesManager;
import com.robothy.s3.core.storage.LocalS3Store;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.exc.JsonNodeException;
import tools.jackson.databind.node.ObjectNode;

/**
 * The S3 Tables API driven directly, in the documents of the protocol.
 *
 * <p>{@code S3TablesIntegrationTest} of {@code local-s3-integration-test} drives the same API through the real
 * {@code S3TablesClient}, which is what proves the wire format. These tests cover what is awkward to provoke through a
 * client: a stale version token, a table that appeared in the catalog of a table bucket without going through this API,
 * and the failures a client reads.
 */
class S3TablesServiceTest {

  private static final String SCHEMA = """
      {"iceberg":{"schema":{"fields":[
        {"name":"id","type":"long","required":true},
        {"name":"name","type":"string"}]}}}""";

  private S3TablesService s3Tables;

  private BucketService buckets;

  /**
   * The object store of the service, which stands in for the {@code S3FileIO} of a client that writes the next
   * metadata file of a table itself.
   */
  private IcebergMetadataFiles files;

  @BeforeEach
  void createService() {
    LocalS3Manager s3Manager = LocalS3Manager.createInMemoryS3Manager();
    buckets = s3Manager.bucketService();
    files = new IcebergMetadataFiles(s3Manager.bucketService(), s3Manager.objectService());
    LocalS3TablesManager manager = LocalS3TablesManager.createInMemory(null, s3Manager.bucketService(),
        s3Manager.objectService(), "us-east-1", S3TablesArn.DEFAULT_ACCOUNT_ID);
    s3Tables = manager.s3TablesService();
  }

  @Test
  void a_table_bucket_is_created_with_a_bucket_of_the_service_behind_it() {
    String arn = createTableBucket("sales");
    assertEquals("arn:aws:s3tables:us-east-1:000000000000:bucket/sales", arn);
    // The tables of a table bucket are objects of an ordinary bucket, which is what lets an engine's S3FileIO reach
    // them and a test look at what was written.
    assertNotNull(buckets.getBucket("sales--table-s3"));
    assertEquals("s3://sales--table-s3", s3Tables.getTableBucket(arn).path("warehouseLocation").asString(
        "s3://sales--table-s3"));
  }

  @Test
  void a_bucket_taken_by_another_owner_gives_the_table_bucket_one_of_its_own() {
    buckets.createBucket("my-sales--table-s3");
    String arn = createTableBucket("my-sales");
    String warehouse = s3Tables.catalogOfWarehouse(arn).warehouse();
    assertTrue(warehouse.matches("s3://my-sales-[0-9a-f]{8}--table-s3"), warehouse);
    // Deleting the table bucket must not be able to take the files of the bucket with it.
    assertNotEquals("s3://my-sales--table-s3", warehouse);
  }

  @Test
  void the_bucket_of_a_long_table_bucket_name_stays_a_valid_bucket_name() {
    String fits = "a".repeat(53);
    assertEquals(fits + "--table-s3", S3TablesService.warehouseBucket(fits));

    String name = "a".repeat(63);
    String bucket = S3TablesService.warehouseBucket(name);
    assertEquals(63, bucket.length(), bucket);
    assertTrue(bucket.matches("a{44}-[0-9a-f]{8}--table-s3"), bucket);
    assertEquals(bucket, S3TablesService.warehouseBucket(name));
    assertNotEquals(bucket, S3TablesService.warehouseBucket("a".repeat(62) + "b"));

    String arn = createTableBucket(name);
    assertEquals("s3://" + bucket, s3Tables.catalogOfWarehouse(arn).warehouse());
    assertNotNull(buckets.getBucket(bucket));

    // Taken: the random name must fit as well.
    buckets.createBucket(S3TablesService.warehouseBucket("b".repeat(63)));
    String taken = s3Tables.catalogOfWarehouse(createTableBucket("b".repeat(63))).warehouse();
    assertTrue(taken.matches("s3://b{44}-[0-9a-f]{8}--table-s3"), taken);
    assertNotEquals("s3://" + S3TablesService.warehouseBucket("b".repeat(63)), taken);
  }

  @Test
  void a_table_bucket_name_follows_the_rules_of_amazon() {
    for (String name : List.of("ab", "a".repeat(64), "my_sales", "my.sales", "Sales", "-sales", "sales-",
        "xn--sales", "sthree-sales", "amzn-s3-demo-sales", "awssales", "sales-s3alias", "sales--ol-s3", "sales--x-s3",
        "sales--table-s3")) {
      assertEquals(400, assertThrows(S3TablesException.class, () -> createTableBucket(name)).status(), name);
    }
    createTableBucket("abc");
    createTableBucket("a".repeat(63));
    createTableBucket("0-sales-1");
  }

  @Test
  void a_namespace_name_follows_the_rules_of_amazon() {
    String arn = createTableBucket("names");
    for (String name : List.of("my-namespace", "my.namespace", "Db", "_db", "a".repeat(256), "aws", "aws_db")) {
      assertEquals(400, assertThrows(S3TablesException.class,
          () -> s3Tables.createNamespace(arn, namespaceRequest(name))).status(), name);
    }
    for (String name : List.of("d", "db_", "0_sales", "a".repeat(255))) {
      s3Tables.createNamespace(arn, namespaceRequest(name));
    }
  }

  @Test
  void a_table_name_follows_the_rules_of_amazon() {
    String arn = createTableBucket("names");
    s3Tables.createNamespace(arn, namespaceRequest("db"));
    for (String name : List.of("my-table", "my.table", "Orders", "_orders", "a".repeat(256))) {
      assertEquals(400, assertThrows(S3TablesException.class, () -> createTable(arn, "db", name)).status(), name);
    }
    createTable(arn, "db", "aws_orders");
    createTable(arn, "db", "a".repeat(255));
    ObjectNode table = createTable(arn, "db", "orders");

    ObjectNode rename = IcebergJson.newObject();
    rename.put("newName", "my-orders");
    rename.put("versionToken", table.path("versionToken").asString());
    assertEquals(400, assertThrows(S3TablesException.class,
        () -> s3Tables.renameTable(arn, "db", "orders", rename)).status());
  }

  @Test
  void a_table_bucket_created_twice_leaves_no_bucket_behind() {
    String arn = createTableBucket("sales");
    int before = buckets.listBuckets().size();

    assertEquals(409, assertThrows(S3TablesException.class, () -> createTableBucket("sales")).status());
    assertEquals(before, buckets.listBuckets().size());
    assertEquals("s3://sales--table-s3", s3Tables.catalogOfWarehouse(arn).warehouse());
  }

  @Test
  void a_table_is_created_in_a_namespace_and_answered_by_name_and_by_arn() {
    String arn = createTableBucket("lake");
    s3Tables.createNamespace(arn, namespaceRequest("db"));
    ObjectNode created = createTable(arn, "db", "orders");

    String tableArn = created.path("tableARN").asString();
    assertTrue(tableArn.startsWith("arn:aws:s3tables:us-east-1:000000000000:bucket/lake/table/"), tableArn);

    ObjectNode table = s3Tables.getTable(arn, "db", "orders", null);
    assertEquals("orders", table.path("name").asString());
    assertEquals("ICEBERG", table.path("format").asString());
    assertEquals("customer", table.path("type").asString());
    assertEquals(created.path("versionToken").asString(), table.path("versionToken").asString());
    assertTrue(table.path("metadataLocation").asString().endsWith(".metadata.json"));
    assertTrue(table.path("warehouseLocation").asString().startsWith("s3://lake--table-s3/db/orders"));
    assertEquals("db", table.path("namespace").get(0).asString());

    // The ARN names the ID the service assigned, so it addresses the same table.
    assertEquals("orders", s3Tables.getTable(null, null, null, tableArn).path("name").asString());
  }

  @Test
  void a_field_without_an_id_never_takes_the_id_of_another_field() {
    String arn = createTableBucket("mixed");
    s3Tables.createNamespace(arn, namespaceRequest("db"));
    // b leaves its id out, and its position is the id that a holds. Before, b took it, and the table was partitioned
    // by b. Now b gets 3, the next free ID, and c, whose position b has just taken, gets 4.
    createTable(arn, "db", "orders", """
        {"iceberg":{"schema":{"fields":[
          {"id":2,"name":"a","type":"long","required":true},
          {"name":"b","type":"string"},
          {"name":"c","type":"string"}]},
         "partitionSpec":{"fields":[{"sourceId":2,"name":"a","transform":"identity"}]},
         "writeOrder":{"fields":[
           {"sourceId":4,"transform":"identity","direction":"asc","nullOrder":"nulls-first"}]}}}""");

    JsonNode metadata = s3Tables.catalogOfWarehouse(arn)
        .loadTable(IcebergIdentifier.of(List.of("db"), "orders"), false).path("metadata");
    // The catalog re-assigns a, b and c to 1, 2 and 3.
    JsonNode fields = metadata.path("schemas").get(0).path("fields");
    assertEquals(List.of("a", "b", "c"), List.of(fields.get(0).path("name").asString(),
        fields.get(1).path("name").asString(), fields.get(2).path("name").asString()));
    assertEquals(1, metadata.path("partition-specs").get(0).path("fields").get(0).path("source-id").asInt(),
        "Partitioned by a, as asked.");
    assertEquals(3, metadata.path("sort-orders").get(0).path("fields").get(0).path("source-id").asInt(),
        "Sorted by c.");
  }

  @Test
  void fields_without_an_id_are_numbered_by_their_position() {
    String arn = createTableBucket("positions");
    s3Tables.createNamespace(arn, namespaceRequest("db"));
    createTable(arn, "db", "orders", """
        {"iceberg":{"schema":{"fields":[
          {"name":"a","type":"long","required":true},
          {"name":"b","type":"string"}]},
         "partitionSpec":{"fields":[{"sourceId":2,"name":"b","transform":"identity"}]}}}""");

    JsonNode metadata = s3Tables.catalogOfWarehouse(arn)
        .loadTable(IcebergIdentifier.of(List.of("db"), "orders"), false).path("metadata");
    assertEquals(2, metadata.path("partition-specs").get(0).path("fields").get(0).path("source-id").asInt());
  }

  @Test
  void two_fields_with_the_same_id_or_name_are_refused() {
    String arn = createTableBucket("duplicates");
    s3Tables.createNamespace(arn, namespaceRequest("db"));

    IcebergCatalogException sameId = assertThrows(IcebergCatalogException.class, () -> createTable(arn, "db", "ids", """
        {"iceberg":{"schema":{"fields":[
          {"id":1,"name":"a","type":"long"},
          {"id":1,"name":"b","type":"string"}]}}}"""));
    assertEquals(400, sameId.status());
    assertEquals("Invalid schema: multiple fields for id 1", sameId.getMessage());

    IcebergCatalogException sameName = assertThrows(IcebergCatalogException.class,
        () -> createTable(arn, "db", "names", """
            {"iceberg":{"schema":{"fields":[
              {"name":"a","type":"long"},
              {"name":"a","type":"string"}]}}}"""));
    assertEquals(400, sameName.status());
    assertEquals("Invalid schema: multiple fields for name a", sameName.getMessage());

    // Neither left a table behind.
    assertEquals(0, s3Tables.listTables(arn, null, null, null, null).path("tables").size());
  }

  @Test
  void a_partition_field_without_an_id_never_takes_the_id_of_another_one() {
    String arn = createTableBucket("partition-ids");
    s3Tables.createNamespace(arn, namespaceRequest("db"));
    createTable(arn, "db", "orders", partitionedBy("", "\"fieldId\":1000,", "\"fieldId\":null,", "\"fieldId\":1005,"));

    JsonNode metadata = s3Tables.catalogOfWarehouse(arn)
        .loadTable(IcebergIdentifier.of(List.of("db"), "orders"), false).path("metadata");
    List<Integer> ids = new ArrayList<>();
    metadata.path("partition-specs").get(0).path("fields").forEach(field -> ids.add(field.path("field-id").asInt()));
    assertEquals(List.of(1001, 1000, 1002, 1005), ids);
    assertEquals(1005, metadata.path("last-partition-id").asInt());
  }

  @Test
  void two_partition_fields_with_the_same_id_are_refused() {
    String arn = createTableBucket("partition-duplicates");
    s3Tables.createNamespace(arn, namespaceRequest("db"));

    IcebergCatalogException sameId = assertThrows(IcebergCatalogException.class, () -> createTable(arn, "db", "orders",
        partitionedBy("\"fieldId\":1003,", "", "\"fieldId\":1003,")));
    assertEquals(400, sameId.status());
    assertEquals("Invalid partition spec: multiple fields for id 1003", sameId.getMessage());

    assertEquals(0, s3Tables.listTables(arn, null, null, null, null).path("tables").size());
  }

  /**
   * The metadata of a table that is partitioned by one column in several ways.
   *
   * @param fieldIds the {@code fieldId} property of each partition field, with the comma after it; empty for none.
   */
  private static String partitionedBy(String... fieldIds) {
    StringBuilder fields = new StringBuilder();
    for (int i = 0; i < fieldIds.length; i++) {
      fields.append(i == 0 ? "" : ",").append("""
          {"sourceId":1,%s"name":"p%d","transform":"bucket[%d]"}""".formatted(fieldIds[i], i, i + 2));
    }
    return """
        {"iceberg":{"schema":{"fields":[{"id":1,"name":"a","type":"long"}]},
         "partitionSpec":{"fields":[%s]}}}""".formatted(fields);
  }

  @Test
  void a_commit_needs_the_current_version_token() {
    String arn = createTableBucket("commits");
    s3Tables.createNamespace(arn, namespaceRequest("db"));
    ObjectNode created = createTable(arn, "db", "t");
    String stale = created.path("versionToken").asString();
    String first = s3Tables.getTableMetadataLocation(arn, "db", "t").path("metadataLocation").asString();

    ObjectNode commit = IcebergJson.newObject();
    commit.put("versionToken", stale);
    commit.put("metadataLocation", copyOfMetadata(arn, first, "00001"));
    ObjectNode committed = s3Tables.updateTableMetadataLocation(arn, "db", "t", commit);
    assertNotEquals(stale, committed.path("versionToken").asString(), "A commit draws a new token.");

    // The same commit again, with the token it started from, is refused rather than overwriting the one that won.
    S3TablesException failure = assertThrows(S3TablesException.class,
        () -> s3Tables.updateTableMetadataLocation(arn, "db", "t", commit));
    assertEquals(409, failure.status());
    assertEquals("ConflictException", failure.errorType());
    // And the commit that won is still the one the table is at.
    assertEquals(committed.path("metadataLocation").asString(),
        s3Tables.getTableMetadataLocation(arn, "db", "t").path("metadataLocation").asString());
  }

  @Test
  void a_commit_to_a_metadata_file_that_isnt_there_leaves_the_token_alone() {
    String arn = createTableBucket("rollback");
    s3Tables.createNamespace(arn, namespaceRequest("db"));
    ObjectNode created = createTable(arn, "db", "t");
    String token = created.path("versionToken").asString();

    ObjectNode commit = IcebergJson.newObject();
    commit.put("versionToken", token);
    commit.put("metadataLocation", "s3://rollback--table-s3/db/t/metadata/does-not-exist.metadata.json");
    assertThrows(RuntimeException.class, () -> s3Tables.updateTableMetadataLocation(arn, "db", "t", commit));

    // The commit didn't land, so the token the client holds is still the current one and it can retry with it.
    assertEquals(token, s3Tables.getTableMetadataLocation(arn, "db", "t").path("versionToken").asString());
  }

  @Test
  void a_table_created_over_the_iceberg_endpoint_is_a_table_of_this_api() {
    String arn = createTableBucket("shared");
    // Straight through the catalog of the table bucket, which is what the Iceberg REST endpoint of that table bucket
    // does: nothing of this API is involved.
    IcebergCatalogService catalog = s3Tables.catalogOfWarehouse(arn);
    catalog.createNamespace(IcebergJson.read("{\"namespace\":[\"db\"]}"));
    catalog.createTable(List.of("db"), IcebergJson.read("""
        {"name":"from_engine","schema":{"type":"struct","fields":[
          {"id":1,"name":"id","required":true,"type":"long"}]}}"""));

    // It is listed, it has an ARN, and it can be addressed by it.
    ObjectNode listed = s3Tables.listTables(arn, null, null, null, null);
    assertEquals(1, listed.path("tables").size());
    assertEquals("from_engine", listed.path("tables").get(0).path("name").asString());
    String tableArn = listed.path("tables").get(0).path("tableARN").asString();
    assertEquals("from_engine", s3Tables.getTable(null, null, null, tableArn).path("name").asString());
    // And the namespace the engine created is a namespace of this API.
    assertEquals(1, s3Tables.listNamespaces(arn, null, null, null).path("namespaces").size());
  }

  @Test
  void a_commit_over_the_iceberg_endpoint_draws_a_new_version_token() {
    String arn = createTableBucket("cross");
    s3Tables.createNamespace(arn, namespaceRequest("db"));
    String token = createTable(arn, "db", "t").path("versionToken").asString();

    // A commit that went through the catalog rather than through this API, which is what an engine on the Iceberg REST
    // endpoint of the same table bucket does.
    IcebergCatalogService catalog = s3Tables.catalogOfWarehouse(arn);
    String first = catalog.metadataLocationOf(IcebergIdentifier.of(List.of("db"), "t"));
    String second = copyOfMetadata(arn, first, "00001");
    catalog.setMetadataLocation(IcebergIdentifier.of(List.of("db"), "t"), first, second);

    // A commit built on the pointer from before that one is refused even though it reads the latest pointer itself,
    // rather than overwriting a commit that was already acknowledged.
    String stale = copyOfMetadata(arn, first, "00002");
    assertEquals(409, assertThrows(IcebergCatalogException.class,
        () -> catalog.setMetadataLocation(IcebergIdentifier.of(List.of("db"), "t"), first, stale)).status());
    assertEquals(second, catalog.metadataLocationOf(IcebergIdentifier.of(List.of("db"), "t")));

    // The token this API vends follows it, so the one the client is still holding is refused: the two protocols commit
    // against one another safely.
    String now = s3Tables.getTableMetadataLocation(arn, "db", "t").path("versionToken").asString();
    assertNotEquals(token, now);
    ObjectNode commit = IcebergJson.newObject();
    commit.put("versionToken", token);
    commit.put("metadataLocation", first);
    assertEquals(409, assertThrows(S3TablesException.class,
        () -> s3Tables.updateTableMetadataLocation(arn, "db", "t", commit)).status());
  }

  @Test
  void a_table_dropped_over_the_iceberg_endpoint_is_gone_from_this_api() {
    String arn = createTableBucket("probe");
    s3Tables.createNamespace(arn, namespaceRequest("db"));
    String tableArn = createTable(arn, "db", "t").path("tableARN").asString();
    s3Tables.tagResource(tableArn, IcebergJson.read("{\"tags\":{\"team\":\"data\"}}"));

    // What an engine on the Iceberg REST endpoint does on DROP TABLE: nothing of this API is involved.
    s3Tables.catalogOfWarehouse(arn).dropTable(IcebergIdentifier.of(List.of("db"), "t"), false, true);

    assertEquals(404, assertThrows(S3TablesException.class, () -> s3Tables.getTable(arn, "db", "t", null)).status());
    assertEquals(404, assertThrows(S3TablesException.class,
        () -> s3Tables.getTable(null, null, null, tableArn)).status());
    assertEquals(404, assertThrows(S3TablesException.class, () -> s3Tables.listTagsForResource(tableArn)).status());

    // The name can be taken again, by a table of its own.
    String again = createTable(arn, "db", "t").path("tableARN").asString();
    assertNotEquals(tableArn, again);
    assertEquals(0, s3Tables.listTagsForResource(again).path("tags").size());
    assertEquals(again, s3Tables.getTable(arn, "db", "t", null).path("tableARN").asString());
  }

  @Test
  void a_table_renamed_over_the_iceberg_endpoint_leaves_its_old_name_free() {
    String arn = createTableBucket("moved");
    s3Tables.createNamespace(arn, namespaceRequest("db"));
    String tableArn = createTable(arn, "db", "t").path("tableARN").asString();

    s3Tables.catalogOfWarehouse(arn).renameTable(IcebergJson.read("""
        {"source":{"namespace":["db"],"name":"t"},"destination":{"namespace":["db"],"name":"u"}}"""), false);

    assertEquals(404, assertThrows(S3TablesException.class, () -> s3Tables.getTable(arn, "db", "t", null)).status());
    assertEquals(404, assertThrows(S3TablesException.class,
        () -> s3Tables.getTable(null, null, null, tableArn)).status());
    assertEquals("u", s3Tables.getTable(arn, "db", "u", null).path("name").asString());
    createTable(arn, "db", "t");
    assertEquals(2, s3Tables.listTables(arn, "db", null, null, null).path("tables").size());
  }

  @Test
  void a_table_bucket_created_again_under_a_name_knows_nothing_of_the_old_one() {
    String arn = createTableBucket("reborn");
    s3Tables.createNamespace(arn, namespaceRequest("db"));
    createTable(arn, "db", "t");
    // Dropped over the Iceberg REST endpoint, and the table bucket deleted before this API was asked about the table.
    IcebergCatalogService catalog = s3Tables.catalogOfWarehouse(arn);
    catalog.dropTable(IcebergIdentifier.of(List.of("db"), "t"), false, true);
    catalog.dropNamespace(List.of("db"));
    s3Tables.deleteTableBucket(arn);

    String again = createTableBucket("reborn");
    s3Tables.createNamespace(again, namespaceRequest("db"));
    createTable(again, "db", "t");
    assertEquals(1, s3Tables.listTables(again, "db", null, null, null).path("tables").size());
  }

  @Test
  void a_table_bucket_whose_deletion_failed_stays_usable() {
    S3TablesStore store = useSpiedStore();
    String arn = createTableBucket("fragile");

    doThrow(new IllegalStateException("write failed")).when(store).removeBucket(any());
    assertThrows(IllegalStateException.class, () -> s3Tables.deleteTableBucket(arn));
    doCallRealMethod().when(store).removeBucket(any());

    // The catalog it closed on the way must not outlive the failure.
    s3Tables.createNamespace(arn, namespaceRequest("db"));
    createTable(arn, "db", "t");
    assertEquals(1, s3Tables.listTables(arn, "db", null, null, null).path("tables").size());
  }

  @Test
  void a_table_bucket_is_deleted_even_when_its_bucket_cannot_be_emptied() {
    LocalS3Manager s3Manager = LocalS3Manager.createInMemoryS3Manager();
    IcebergMetadataFiles metadataFiles = spy(new IcebergMetadataFiles(s3Manager.bucketService(),
        s3Manager.objectService()));
    LocalS3Store localS3Store = LocalS3Store.inMemory();
    s3Tables = new S3TablesService(S3TablesStore.create(localS3Store), s3Manager.bucketService(), metadataFiles,
        (tableBucket, warehouse) -> {
          S3TablesStore.CatalogMaps maps = S3TablesStore.catalogMaps(tableBucket);
          return new IcebergCatalogService(IcebergCatalogStore.create(localS3Store, maps.namespacesMap(),
              maps.tablesMap()), metadataFiles, warehouse, true, true);
        }, "us-east-1", S3TablesArn.DEFAULT_ACCOUNT_ID);
    String arn = createTableBucket("stuck");

    // Not a LocalS3Exception: a failure of the storage under the bucket.
    doThrow(new UncheckedIOException(new IOException("disk failed"))).when(metadataFiles).empty(any());
    s3Tables.deleteTableBucket(arn);

    assertEquals(404, assertThrows(S3TablesException.class, () -> s3Tables.getTableBucket(arn)).status());
  }

  @Test
  void a_table_bucket_created_again_never_gets_the_closed_catalog_of_the_deleted_one() {
    S3TablesStore store = useSpiedStore();
    String arn = createTableBucket("reborn");
    s3Tables.deleteTableBucket(arn);

    // A request lands right after the new record is stored, before createTableBucket goes on.
    AtomicBoolean landed = new AtomicBoolean();
    doAnswer(invocation -> {
      boolean stored = (boolean) invocation.callRealMethod();
      if (stored && landed.compareAndSet(false, true)) {
        s3Tables.createNamespace(arn, namespaceRequest("early"));
      }
      return stored;
    }).when(store).putBucketIfAbsent(any());
    assertEquals(arn, createTableBucket("reborn"));

    assertTrue(landed.get());
    s3Tables.createNamespace(arn, namespaceRequest("later"));
    assertEquals(2, s3Tables.listNamespaces(arn, null, null, null).path("namespaces").size());
  }

  @Test
  void a_late_delete_leaves_a_table_bucket_created_again_under_the_name_be() {
    S3TablesStore store = useSpiedStore();
    String arn = createTableBucket("raced");

    // Another delete of the table bucket, and a create under the name, land just before this delete removes it.
    AtomicBoolean landed = new AtomicBoolean();
    doAnswer(invocation -> {
      if (landed.compareAndSet(false, true)) {
        s3Tables.deleteTableBucket(arn);
        createTableBucket("raced");
        s3Tables.tagResource(arn, IcebergJson.read("{\"tags\":{\"team\":\"data\"}}"));
      }
      return invocation.callRealMethod();
    }).when(store).removeBucket(any());
    assertEquals(404, assertThrows(S3TablesException.class, () -> s3Tables.deleteTableBucket(arn)).status());
    doCallRealMethod().when(store).removeBucket(any());

    assertTrue(landed.get());
    assertEquals("data", s3Tables.listTagsForResource(arn).path("tags").path("team").asString());
    // Creating a table writes to the warehouse, which must have been left be too.
    s3Tables.createNamespace(arn, namespaceRequest("db"));
    createTable(arn, "db", "t");
    assertEquals(1, s3Tables.listTables(arn, "db", null, null, null).path("tables").size());
  }

  /**
   * The store under the service that {@linkplain #useSpiedStore} made, which a test looks at the maps of.
   */
  private LocalS3Store spiedLocalS3Store;

  @Test
  void deleting_a_table_bucket_removes_the_maps_of_its_catalog() {
    useSpiedStore();
    String arn = createTableBucket("gone");
    s3Tables.createNamespace(arn, namespaceRequest("db"));
    IcebergCatalogService held = s3Tables.catalogOfWarehouse(arn);
    s3Tables.deleteNamespace(arn, "db");
    S3TablesStore.CatalogMaps maps = S3TablesStore.catalogMaps("gone");
    assertTrue(spiedLocalS3Store.store().hasMap(maps.namespacesMap()));

    s3Tables.deleteTableBucket(arn);
    assertFalse(spiedLocalS3Store.store().hasMap(maps.namespacesMap()));
    assertFalse(spiedLocalS3Store.store().hasMap(maps.tablesMap()));
    // A request that got the catalog before the delete reads it empty, and is refused a namespace.
    assertEquals(0, held.listNamespaces(List.of()).path("namespaces").size());
    assertThrows(IcebergCatalogException.class,
        () -> held.createNamespace(IcebergJson.read("{\"namespace\":[\"late\"]}")));

    // A table bucket created again under the name opens fresh maps.
    String again = createTableBucket("gone");
    s3Tables.createNamespace(again, namespaceRequest("db"));
    assertEquals(1, s3Tables.listNamespaces(again, null, null, null).path("namespaces").size());
  }

  @Test
  void a_delete_leaves_the_catalog_maps_of_a_table_bucket_created_again_under_the_name_be() {
    S3TablesStore store = useSpiedStore();
    String arn = createTableBucket("reused");
    AtomicBoolean landed = new AtomicBoolean();
    // Between the removal of the record and the cleanup of the catalog: the name is free, a table bucket is created
    // under it, and its catalog — over maps of the same names — gets a namespace.
    doAnswer(invocation -> {
      if (landed.compareAndSet(false, true)) {
        createTableBucket("reused");
        s3Tables.createNamespace(arn, namespaceRequest("db"));
      }
      return invocation.callRealMethod();
    }).when(store).removeTags(any());
    s3Tables.deleteTableBucket(arn);
    doCallRealMethod().when(store).removeTags(any());

    assertTrue(landed.get());
    assertTrue(spiedLocalS3Store.store().hasMap(S3TablesStore.catalogMaps("reused").namespacesMap()));
    assertEquals(1, s3Tables.listNamespaces(arn, null, null, null).path("namespaces").size());
  }

  /**
   * Replace the service with one over a store that a test can make fail or race.
   */
  private S3TablesStore useSpiedStore() {
    LocalS3Manager s3Manager = LocalS3Manager.createInMemoryS3Manager();
    LocalS3Store localS3Store = LocalS3Store.inMemory();
    spiedLocalS3Store = localS3Store;
    S3TablesStore store = spy(S3TablesStore.create(localS3Store));
    IcebergMetadataFiles metadataFiles = new IcebergMetadataFiles(s3Manager.bucketService(), s3Manager.objectService());
    s3Tables = new S3TablesService(store, s3Manager.bucketService(), metadataFiles, (tableBucket, warehouse) -> {
      S3TablesStore.CatalogMaps maps = S3TablesStore.catalogMaps(tableBucket);
      return new IcebergCatalogService(IcebergCatalogStore.create(localS3Store, maps.namespacesMap(), maps.tablesMap()),
          metadataFiles, warehouse, true, true);
    }, "us-east-1", S3TablesArn.DEFAULT_ACCOUNT_ID);
    return store;
  }

  @Test
  void a_table_bucket_and_a_namespace_are_deleted_only_once_they_are_empty() {
    String arn = createTableBucket("ordered");
    s3Tables.createNamespace(arn, namespaceRequest("db"));
    createTable(arn, "db", "t");

    assertEquals(409, assertThrows(S3TablesException.class, () -> s3Tables.deleteTableBucket(arn)).status());
    assertEquals(409, assertThrows(S3TablesException.class, () -> s3Tables.deleteNamespace(arn, "db")).status());

    s3Tables.deleteTable(arn, "db", "t", null);
    s3Tables.deleteNamespace(arn, "db");
    s3Tables.deleteTableBucket(arn);
    assertEquals(404, assertThrows(S3TablesException.class, () -> s3Tables.getTableBucket(arn)).status());
    // The bucket behind the table bucket goes with it.
    assertThrows(RuntimeException.class, () -> buckets.getBucket("ordered--table-s3"));
  }

  @Test
  void deleting_a_table_bucket_takes_the_files_of_tables_dropped_without_a_purge_with_it() {
    String arn = createTableBucket("leftover");
    IcebergCatalogService catalog = s3Tables.catalogOfWarehouse(arn);
    catalog.createNamespace(IcebergJson.read("{\"namespace\":[\"db\"]}"));
    catalog.createTable(List.of("db"), IcebergJson.read("""
        {"name":"t","schema":{"type":"struct","fields":[{"id":1,"name":"id","required":true,"type":"long"}]}}"""));
    // What an engine on the Iceberg REST endpoint does when it drops a table without purgeRequested.
    catalog.dropTable(IcebergIdentifier.of(List.of("db"), "t"), false, false);
    catalog.dropNamespace(List.of("db"));

    s3Tables.deleteTableBucket(arn);
    assertThrows(RuntimeException.class, () -> buckets.getBucket("leftover--table-s3"));

    // A table bucket created again under the name gets the bucket of the name, rather than one beside the orphan.
    String again = createTableBucket("leftover");
    assertEquals("s3://leftover--table-s3", s3Tables.catalogOfWarehouse(again).warehouse());
  }

  @Test
  void a_request_that_found_a_table_bucket_before_it_was_deleted_creates_nothing_in_it() {
    String arn = createTableBucket("closing");
    // What an Iceberg REST request holds once it has resolved its warehouse.
    IcebergCatalogService stale = s3Tables.catalogOfWarehouse(arn);
    s3Tables.deleteTableBucket(arn);

    assertEquals(404, assertThrows(IcebergCatalogException.class,
        () -> stale.createNamespace(IcebergJson.read("{\"namespace\":[\"db\"]}"))).status());

    // A table bucket created again under the name starts from an empty catalog of its own.
    createTableBucket("closing");
    s3Tables.createNamespace(arn, namespaceRequest("db"));
    assertEquals(1, s3Tables.listNamespaces(arn, null, null, null).path("namespaces").size());
  }

  @Test
  void deleting_a_table_takes_its_files_with_it() {
    String arn = createTableBucket("purged");
    s3Tables.createNamespace(arn, namespaceRequest("db"));
    createTable(arn, "db", "t");
    String location = s3Tables.getTable(arn, "db", "t", null).path("warehouseLocation").asString();
    String bucket = location.substring("s3://".length(), location.indexOf('/', "s3://".length()));

    s3Tables.deleteTable(arn, "db", "t", null);
    assertTrue(buckets.getBucket(bucket) != null);
    assertFalse(s3Tables.listTables(arn, null, null, null, null).path("tables").iterator().hasNext());
  }

  @Test
  void deleting_a_table_purges_only_inside_its_warehouse() {
    String arn = createTableBucket("confined");
    IcebergCatalogService catalog = s3Tables.catalogOfWarehouse(arn);
    catalog.createNamespace(IcebergJson.read("{\"namespace\":[\"db\"]}"));
    buckets.createBucket("app-data");
    files.write("s3://app-data/orders/data/part-0.parquet", "business data");
    catalog.createTable(List.of("db"), IcebergJson.read("""
        {"name":"outside","location":"s3://app-data/orders","schema":{"type":"struct","fields":[
          {"id":1,"name":"id","required":true,"type":"long"}]}}"""));
    String outsideMetadata = catalog.metadataLocationOf(IcebergIdentifier.of(List.of("db"), "outside"));
    createTable(arn, "db", "inside");
    String insideMetadata = s3Tables.getTableMetadataLocation(arn, "db", "inside").path("metadataLocation").asString();

    s3Tables.deleteTable(arn, "db", "outside", null);
    s3Tables.deleteTable(arn, "db", "inside", null);

    assertEquals("business data", files.read("s3://app-data/orders/data/part-0.parquet"));
    assertNotNull(files.read(outsideMetadata));
    assertThrows(IcebergCatalogException.class, () -> files.read(insideMetadata));
  }

  @Test
  void a_delete_and_a_commit_with_the_same_token_never_both_win() throws Exception {
    String arn = createTableBucket("races");
    s3Tables.createNamespace(arn, namespaceRequest("db"));
    try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
      for (int i = 0; i < 50; i++) {
        String name = "t" + i;
        String token = createTable(arn, "db", name).path("versionToken").asString();
        String first = s3Tables.getTableMetadataLocation(arn, "db", name).path("metadataLocation").asString();
        ObjectNode commit = IcebergJson.newObject();
        commit.put("versionToken", token);
        commit.put("metadataLocation", copyOfMetadata(arn, first, "00001"));

        CountDownLatch start = new CountDownLatch(1);
        Future<Boolean> committed = executor.submit(() -> wins(start,
            () -> s3Tables.updateTableMetadataLocation(arn, "db", name, commit)));
        Future<Boolean> deleted = executor.submit(() -> wins(start,
            () -> s3Tables.deleteTable(arn, "db", name, token)));
        start.countDown();

        boolean commitWon = committed.get();
        boolean deleteWon = deleted.get();
        assertFalse(commitWon && deleteWon, "Both requests held the same token, so only one of them may win.");
        if (commitWon) {
          assertEquals(commit.path("metadataLocation").asString(),
              s3Tables.getTableMetadataLocation(arn, "db", name).path("metadataLocation").asString());
        }
      }
    }
  }

  @Test
  void tags_added_and_removed_at_once_are_all_kept() throws Exception {
    String arn = createTableBucket("tagged");
    s3Tables.tagResource(arn, IcebergJson.read("{\"tags\":{\"gone\":\"x\"}}"));
    int writers = 8;
    try (ExecutorService executor = Executors.newFixedThreadPool(writers + 1)) {
      CountDownLatch start = new CountDownLatch(1);
      List<Future<?>> futures = new java.util.ArrayList<>();
      for (int w = 0; w < writers; w++) {
        int writer = w;
        futures.add(executor.submit(() -> {
          start.await();
          for (int i = 0; i < 20; i++) {
            s3Tables.tagResource(arn, IcebergJson.read("{\"tags\":{\"k" + writer + "-" + i + "\":\"v\"}}"));
          }
          return null;
        }));
      }
      futures.add(executor.submit(() -> {
        start.await();
        s3Tables.untagResource(arn, List.of("gone"));
        return null;
      }));
      start.countDown();
      for (Future<?> future : futures) {
        future.get();
      }
    }
    ObjectNode tags = (ObjectNode) s3Tables.listTagsForResource(arn).path("tags");
    assertEquals(writers * 20, tags.size());
    assertFalse(tags.has("gone"));
  }

  @Test
  void two_configurations_stored_on_a_table_bucket_at_once_both_stay() throws Exception {
    try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
      for (int i = 0; i < 50; i++) {
        String arn = createTableBucket("configs-" + i);
        ObjectNode policy = IcebergJson.newObject();
        policy.put("resourcePolicy", "{\"Version\":\"2012-10-17\"}");
        ObjectNode encryption = IcebergJson.newObject();
        encryption.set("encryptionConfiguration", IcebergJson.read("{\"sseAlgorithm\":\"aws:kms\"}"));

        CountDownLatch start = new CountDownLatch(1);
        Future<Boolean> policyPut = executor.submit(() -> wins(start,
            () -> s3Tables.putTableBucketPolicy(arn, policy)));
        Future<Boolean> encryptionPut = executor.submit(() -> wins(start,
            () -> s3Tables.putTableBucketEncryption(arn, encryption)));
        start.countDown();

        assertTrue(policyPut.get() && encryptionPut.get());
        assertEquals(policy.path("resourcePolicy").asString(),
            s3Tables.getTableBucketPolicy(arn).path("resourcePolicy").asString());
        assertEquals("aws:kms", s3Tables.getTableBucketEncryption(arn)
            .path("encryptionConfiguration").path("sseAlgorithm").asString());
      }
    }
  }

  @Test
  void a_policy_stored_on_a_table_neither_undoes_a_commit_nor_brings_back_a_deleted_table() throws Exception {
    String arn = createTableBucket("table-configs");
    s3Tables.createNamespace(arn, namespaceRequest("db"));
    ObjectNode policy = IcebergJson.newObject();
    policy.put("resourcePolicy", "{\"Version\":\"2012-10-17\"}");
    try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
      for (int i = 0; i < 50; i++) {
        String name = "t" + i;
        String token = createTable(arn, "db", name).path("versionToken").asString();
        String first = s3Tables.getTableMetadataLocation(arn, "db", name).path("metadataLocation").asString();
        ObjectNode commit = IcebergJson.newObject();
        commit.put("versionToken", token);
        commit.put("metadataLocation", copyOfMetadata(arn, first, "00001"));

        CountDownLatch start = new CountDownLatch(1);
        Future<Boolean> committed = executor.submit(() -> wins(start,
            () -> s3Tables.updateTableMetadataLocation(arn, "db", name, commit)));
        Future<Boolean> policyPut = executor.submit(() -> wins(start,
            () -> s3Tables.putTablePolicy(arn, "db", name, policy)));
        start.countDown();

        assertTrue(committed.get() && policyPut.get());
        ObjectNode location = s3Tables.getTableMetadataLocation(arn, "db", name);
        assertEquals(commit.path("metadataLocation").asString(), location.path("metadataLocation").asString());
        assertNotEquals(token, location.path("versionToken").asString());
        assertEquals(policy.path("resourcePolicy").asString(),
            s3Tables.getTablePolicy(arn, "db", name).path("resourcePolicy").asString());

        CountDownLatch next = new CountDownLatch(1);
        Future<Boolean> deleted = executor.submit(() -> wins(next,
            () -> s3Tables.deleteTable(arn, "db", name, null)));
        policyPut = executor.submit(() -> wins(next,
            () -> s3Tables.putTablePolicy(arn, "db", name, policy)));
        next.countDown();

        assertTrue(deleted.get());
        policyPut.get();
        S3TablesException gone = assertThrows(S3TablesException.class,
            () -> s3Tables.getTable(arn, "db", name, null));
        assertEquals(404, gone.status());
      }
    }
  }

  /**
   * Run a request once the latch opens; {@code false} if it was refused as a conflict, or found the table already
   * deleted.
   */
  private static boolean wins(CountDownLatch start, Runnable request) throws InterruptedException {
    start.await();
    try {
      request.run();
      return true;
    } catch (S3TablesException e) {
      assertTrue(e.status() == 409 || e.status() == 404, e.getMessage());
      return false;
    }
  }

  @Test
  void a_rename_moves_the_table_and_keeps_its_arn() {
    String arn = createTableBucket("renames");
    s3Tables.createNamespace(arn, namespaceRequest("db"));
    s3Tables.createNamespace(arn, namespaceRequest("other"));
    String tableArn = createTable(arn, "db", "before").path("tableARN").asString();

    ObjectNode rename = IcebergJson.newObject();
    rename.put("newNamespaceName", "other");
    rename.put("newName", "after");
    s3Tables.renameTable(arn, "db", "before", rename);

    ObjectNode table = s3Tables.getTable(null, null, null, tableArn);
    assertEquals("after", table.path("name").asString());
    assertEquals("other", table.path("namespace").get(0).asString());
    assertEquals(404, assertThrows(S3TablesException.class,
        () -> s3Tables.getTable(arn, "db", "before", null)).status());
  }

  @Test
  void a_rename_refuses_a_name_that_create_table_would_refuse() {
    String arn = createTableBucket("bad-renames");
    s3Tables.createNamespace(arn, namespaceRequest("db"));
    createTable(arn, "db", "before");

    for (String newName : List.of("After", "with space", "")) {
      ObjectNode rename = IcebergJson.newObject();
      rename.put("newName", newName);
      assertEquals(400, assertThrows(S3TablesException.class,
          () -> s3Tables.renameTable(arn, "db", "before", rename)).status(), newName);
    }
    assertEquals("before", s3Tables.getTable(arn, "db", "before", null).path("name").asString());
  }

  @Test
  void the_names_and_the_shapes_the_api_refuses() {
    assertEquals(400, assertThrows(S3TablesException.class,
        () -> s3Tables.createTableBucket(IcebergJson.read("{\"name\":\"Not Valid\"}"))).status());
    assertEquals(400, assertThrows(S3TablesException.class,
        () -> s3Tables.createTableBucket(IcebergJson.newObject())).status());
    assertEquals(400, assertThrows(S3TablesException.class,
        () -> s3Tables.getTableBucket("arn:aws:s3:::not-a-table-bucket")).status());

    String arn = createTableBucket("refusals");
    // One level of namespace, whatever the shape of the field suggests.
    assertEquals(400, assertThrows(S3TablesException.class,
        () -> s3Tables.createNamespace(arn, IcebergJson.read("{\"namespace\":[\"a\",\"b\"]}"))).status());
    s3Tables.createNamespace(arn, namespaceRequest("db"));
    assertEquals(400, assertThrows(S3TablesException.class, () -> s3Tables.createTable(arn, "db",
        IcebergJson.read("{\"name\":\"t\",\"format\":\"DELTA\"}"))).status());
  }

  @Test
  void the_table_buckets_cannot_see_one_anothers_namespaces() {
    String first = createTableBucket("first");
    String second = createTableBucket("second");
    s3Tables.createNamespace(first, namespaceRequest("db"));

    assertEquals(1, s3Tables.listNamespaces(first, null, null, null).path("namespaces").size());
    assertEquals(0, s3Tables.listNamespaces(second, null, null, null).path("namespaces").size());
    assertEquals(404, assertThrows(S3TablesException.class,
        () -> s3Tables.getNamespace(second, "db")).status());
  }

  @Test
  void a_listing_is_paged_by_a_continuation_token() {
    String arn = createTableBucket("paged");
    for (String name : List.of("a", "b", "c")) {
      s3Tables.createNamespace(arn, namespaceRequest(name));
    }
    ObjectNode first = s3Tables.listNamespaces(arn, null, null, 2);
    assertEquals(2, first.path("namespaces").size());
    assertEquals("b", first.path("continuationToken").asString());
    ObjectNode second = s3Tables.listNamespaces(arn, null, first.path("continuationToken").asString(), 2);
    assertEquals(1, second.path("namespaces").size());
    assertEquals("c", second.path("namespaces").get(0).path("namespace").get(0).asString());
    assertTrue(second.path("continuationToken").isMissingNode());
  }

  @Test
  void a_page_size_outside_1_to_1000_is_refused_rather_than_clamped() {
    String arn = createTableBucket("sized");
    s3Tables.createNamespace(arn, namespaceRequest("db"));
    createTable(arn, "db", "t");

    for (int size : new int[] {0, -1, 1001}) {
      S3TablesException buckets = assertThrows(S3TablesException.class,
          () -> s3Tables.listTableBuckets(null, null, size, null));
      assertEquals(400, buckets.status(), "maxBuckets=" + size);
      assertEquals("BadRequestException", buckets.errorType());
      assertTrue(buckets.getMessage().contains("maxBuckets"), buckets.getMessage());
      assertEquals(400, assertThrows(S3TablesException.class,
          () -> s3Tables.listNamespaces(arn, null, null, size)).status(), "maxNamespaces=" + size);
      assertEquals(400, assertThrows(S3TablesException.class,
          () -> s3Tables.listTables(arn, null, null, null, size)).status(), "maxTables=" + size);
    }

    // The page size is checked before the table bucket is looked up, as Amazon checks its input first.
    String missing = "arn:aws:s3tables:us-east-1:000000000000:bucket/missing";
    assertEquals(400, assertThrows(S3TablesException.class,
        () -> s3Tables.listNamespaces(missing, null, null, 0)).status());
    assertEquals(400, assertThrows(S3TablesException.class,
        () -> s3Tables.listTables(missing, null, null, null, 0)).status());

    for (int size : new int[] {1, 1000}) {
      assertEquals(1, s3Tables.listTableBuckets(null, null, size, null).path("tableBuckets").size());
      assertEquals(1, s3Tables.listNamespaces(arn, null, null, size).path("namespaces").size());
      assertEquals(1, s3Tables.listTables(arn, null, null, null, size).path("tables").size());
    }
  }

  /**
   * Tags that can't be read fail the request before anything is stored, so that the corrected request isn't answered
   * with a conflict.
   */
  @Test
  void invalidTagsLeaveNoTableBucketAndNoTableBehind() {
    ObjectNode invalidTags = IcebergJson.read("{\"team\":{\"name\":\"data\"}}");
    ObjectNode bucket = IcebergJson.newObject();
    bucket.put("name", "tagged");
    bucket.set("tags", invalidTags);
    assertThrows(JsonNodeException.class, () -> s3Tables.createTableBucket(bucket));
    String arn = createTableBucket("tagged");

    s3Tables.createNamespace(arn, namespaceRequest("db"));
    ObjectNode table = IcebergJson.newObject();
    table.put("name", "orders");
    table.put("format", "ICEBERG");
    table.set("metadata", IcebergJson.read(SCHEMA));
    table.set("tags", invalidTags);
    assertThrows(JsonNodeException.class, () -> s3Tables.createTable(arn, "db", table));
    assertTrue(s3Tables.listTables(arn, "db", null, null, null).path("tables").isEmpty());
    assertFalse(createTable(arn, "db", "orders").path("tableARN").asString().isEmpty());
  }

  private String createTableBucket(String name) {
    ObjectNode request = IcebergJson.newObject();
    request.put("name", name);
    return s3Tables.createTableBucket(request).path("arn").asString();
  }

  private static ObjectNode namespaceRequest(String namespace) {
    ObjectNode request = IcebergJson.newObject();
    request.set("namespace", IcebergJson.newArray().add(namespace));
    return request;
  }

  private ObjectNode createTable(String tableBucketArn, String namespace, String name) {
    return createTable(tableBucketArn, namespace, name, SCHEMA);
  }

  private ObjectNode createTable(String tableBucketArn, String namespace, String name, String metadata) {
    ObjectNode request = IcebergJson.newObject();
    request.put("name", name);
    request.put("format", "ICEBERG");
    request.set("metadata", IcebergJson.read(metadata));
    return s3Tables.createTable(tableBucketArn, namespace, request);
  }

  /**
   * A copy of a metadata file under another version number, which stands in for the next metadata file that a client of
   * this API writes itself before it asks for the pointer to be moved.
   */
  private String copyOfMetadata(String tableBucketArn, String metadataLocation, String version) {
    assertNotNull(s3Tables.catalogOfWarehouse(tableBucketArn));
    String next = metadataLocation.replaceFirst("/[0-9]+-", "/" + version + "-");
    files.write(next, files.read(metadataLocation));
    return next;
  }

  @Test
  void a_create_that_iceberg_could_not_read_back_leaves_no_table() {
    String arn = createTableBucket("strict");
    s3Tables.createNamespace(arn, namespaceRequest("sales"));
    for (String iceberg : List.of(
        "\"schema\":{}", "\"schema\":[]", "\"schema\":{\"fields\":[\"a\"]}",
        "\"schema\":{\"fields\":[{\"name\":\"a\",\"type\":\"nonsense\"}]}",
        "\"schemaV2\":{\"type\":\"struct\"}",
        "\"schema\":{\"fields\":[{\"name\":\"a\",\"type\":\"int\"}]},\"partitionSpec\":{\"fields\":["
            + "{\"sourceId\":1,\"transform\":\"identity\",\"name\":\"p\"},"
            + "{\"sourceId\":1,\"transform\":\"bucket[4]\",\"name\":\"p\"}]}",
        "\"schema\":{\"fields\":[{\"name\":\"a\",\"type\":\"int\"}]},\"partitionSpec\":{\"fields\":\"a\"}",
        "\"schema\":{\"fields\":[{\"name\":\"a\",\"type\":\"int\"}]},\"writeOrder\":{\"fields\":[{\"sourceId\":1,"
            + "\"direction\":\"up\"}]}")) {
      RuntimeException refused = assertThrows(RuntimeException.class,
          () -> createTable(arn, "sales", "orders", "{\"iceberg\":{" + iceberg + "}}"));
      int status = refused instanceof S3TablesException e ? e.status() : ((IcebergCatalogException) refused).status();
      assertEquals(400, status, iceberg);
      assertEquals(0, s3Tables.listTables(arn, null, null, null, null).path("tables").size(), iceberg);
    }
  }

  @Test
  void a_version_token_of_another_type_is_refused_rather_than_ignored() {
    String arn = createTableBucket("strict");
    s3Tables.createNamespace(arn, namespaceRequest("sales"));
    createTable(arn, "sales", "orders");

    assertThrows(JsonNodeException.class, () -> s3Tables.renameTable(arn, "sales", "orders", IcebergJson.read("""
        {"newName":"renamed","versionToken":{"token":"stale"}}""")));
    assertThrows(JsonNodeException.class, () -> s3Tables.renameTable(arn, "sales", "orders", IcebergJson.read("""
        {"newName":"renamed","newNamespaceName":["other"]}""")));

    assertEquals("orders", s3Tables.listTables(arn, null, null, null, null).at("/tables/0/name").asString());
  }

}
