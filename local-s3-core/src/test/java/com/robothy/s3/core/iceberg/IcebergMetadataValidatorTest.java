package com.robothy.s3.core.iceberg;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.robothy.s3.core.service.manager.LocalS3Manager;
import com.robothy.s3.core.service.manager.iceberg.LocalS3IcebergManager;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.node.ObjectNode;

/**
 * What the catalog refuses because Iceberg couldn't read it back: see
 * {@code docs/data-tools.md#what-it-is-checked-against}. {@code IcebergMetadataReadabilityTest} of
 * {@code local-s3-integration-test} compares the rules with the Iceberg library.
 */
class IcebergMetadataValidatorTest {

  private static final IcebergIdentifier TABLE = IcebergIdentifier.of(List.of("db"), "t");

  private static final IcebergIdentifier VIEW = IcebergIdentifier.of(List.of("db"), "v");

  private static final String SCHEMA = """
      {"type":"struct","fields":[{"id":1,"name":"id","required":true,"type":"long"},
        {"id":2,"name":"s","required":false,"type":"string"}]}""";

  private static final String VIEW_VERSION = """
      {"version-id":1,"schema-id":0,"summary":{},"default-namespace":["db"],
       "representations":[{"type":"sql","sql":"SELECT 1","dialect":"spark"}]}""";

  private IcebergCatalogService catalog;

  @BeforeEach
  void createCatalog() {
    LocalS3Manager s3Manager = LocalS3Manager.createInMemoryS3Manager();
    s3Manager.bucketService().createBucket("warehouse");
    catalog = LocalS3IcebergManager.createInMemory(null, s3Manager.bucketService(), s3Manager.objectService(),
        "s3://warehouse/", false).icebergCatalogService();
    catalog.createNamespace(IcebergJson.read("{\"namespace\":[\"db\"]}"));
    create("t", "\"schema\":" + SCHEMA);
    catalog.createView(List.of("db"), IcebergJson.read("""
        {"name":"v","schema":%s,"view-version":%s}""".formatted(SCHEMA, VIEW_VERSION)));
  }

  @ParameterizedTest
  @ValueSource(strings = {"boolean", "int", "long", "float", "double", "date", "time", "timestamp", "timestamptz",
      "timestamp_ns", "timestamptz_ns", "string", "uuid", "binary", "unknown", "variant", "decimal(9,2)",
      "decimal( 38 , 0 )", "fixed[16]", "geometry", "geometry(srid:3857)", "geography", "geography(srid:4326)",
      "geography(srid:4326, karney)", "LONG"})
  void a_type_of_iceberg_is_accepted(String type) {
    assertDoesNotThrow(() -> create("typed", "\"schema\":" + SCHEMA.replace("\"string\"", "\"" + type + "\"")));
  }

  @ParameterizedTest
  @ValueSource(strings = {"\"nonsense\"", "\"\"", "\"varchar\"", "\"decimal\"", "\"decimal(39,0)\"", "\"fixed\"",
      "\"geometry()\"", "\"geography(srid:4326, flat)\"", "null", "7", "{}", "{\"type\":\"struct\"}",
      "{\"type\":\"list\",\"element-id\":3,\"element-required\":true}",
      "{\"type\":\"list\",\"element-id\":3,\"element\":\"long\"}",
      "{\"type\":\"map\",\"key-id\":3,\"key\":\"nonsense\",\"value-id\":4,\"value\":\"long\",\"value-required\":true}"})
  void a_type_that_iceberg_does_not_have_is_refused(String type) {
    String schema = SCHEMA.replace("\"string\"", type);
    assertRefused(() -> create("typed", "\"schema\":" + schema));
    assertUpdateRefused(TABLE, "{\"action\":\"add-schema\",\"schema\":" + schema + "}");
    assertUpdateRefused(VIEW, "{\"action\":\"add-schema\",\"schema\":" + schema + "}");
  }

  @ParameterizedTest
  @ValueSource(strings = {"{}", "{\"type\":\"struct\"}", "{\"type\":\"struct\",\"fields\":null}",
      "{\"type\":\"struct\",\"fields\":[\"a\"]}", "{\"type\":\"struct\",\"fields\":[{}]}", "{\"fields\":[]}",
      "{\"type\":\"struct\",\"fields\":[],\"identifier-field-ids\":[1]}"})
  void a_schema_that_iceberg_cannot_read_is_refused(String schema) {
    assertRefused(() -> create("other", "\"schema\":" + schema));
    assertUpdateRefused(TABLE, "{\"action\":\"add-schema\",\"schema\":" + schema + "}");
  }

  @Test
  void only_a_required_field_of_a_primitive_type_is_an_identifier() {
    String schema = """
        {"type":"struct","identifier-field-ids":[%d],"fields":[
          {"id":1,"name":"id","required":true,"type":"long"},
          {"id":2,"name":"optional","required":false,"type":"long"},
          {"id":3,"name":"ratio","required":true,"type":"double"},
          {"id":4,"name":"s","required":true,"type":{"type":"struct","fields":[
            {"id":5,"name":"id","required":true,"type":"long"}]}},
          {"id":6,"name":"l","required":true,"type":{"type":"list","element-id":7,"element-required":true,
            "element":"long"}},
          {"id":8,"name":"o","required":false,"type":{"type":"struct","fields":[
            {"id":9,"name":"id","required":true,"type":"long"}]}}]}""";
    for (int id : List.of(1, 5)) {
      create("identified" + id, "\"schema\":" + schema.formatted(id));
    }
    for (int id : List.of(2, 3, 4, 6, 7, 8, 9, 10)) {
      assertRefused(() -> create("unidentified", "\"schema\":" + schema.formatted(id)));
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "{\"action\":\"add-schema\",\"schema\":{\"type\":\"struct\",\"fields\":[{\"name\":\"a\",\"required\":true,\"type\":\"int\"}]}}",
      "{\"action\":\"add-schema\",\"schema\":{\"type\":\"struct\",\"fields\":[{\"id\":1,\"name\":\"a\",\"required\":true,\"type\":\"int\"},"
          + "{\"id\":1,\"name\":\"b\",\"required\":true,\"type\":\"int\"}]}}",
      "{\"action\":\"add-spec\",\"spec\":{}}",
      "{\"action\":\"add-spec\",\"spec\":{\"fields\":[{\"source-id\":1,\"name\":\"p\"}]}}",
      "{\"action\":\"add-spec\",\"spec\":{\"fields\":[{\"source-id\":1,\"name\":\"p\",\"transform\":\"identity\"},"
          + "{\"source-id\":2,\"name\":\"p\",\"transform\":\"identity\"}]}}",
      "{\"action\":\"add-sort-order\",\"sort-order\":{\"order-id\":1,\"fields\":\"id\"}}",
      "{\"action\":\"add-sort-order\",\"sort-order\":{\"order-id\":1,\"fields\":[\"id\"]}}",
      "{\"action\":\"add-snapshot\",\"snapshot\":{}}",
      "{\"action\":\"add-snapshot\",\"snapshot\":{\"snapshot-id\":\"7\",\"timestamp-ms\":1,\"manifest-list\":\"s3://m\"}}",
      "{\"action\":\"add-snapshot\",\"snapshot\":{\"snapshot-id\":7,\"timestamp-ms\":1}}",
      "{\"action\":\"set-statistics\",\"statistics\":{\"snapshot-id\":7}}",
      "{\"action\":\"set-partition-statistics\",\"partition-statistics\":{}}",
      "{\"action\":\"add-encryption-key\",\"encryption-key\":{\"key-id\":\"k\"}}"})
  void an_update_that_iceberg_cannot_read_is_refused(String update) {
    assertUpdateRefused(TABLE, update);
  }

  @Test
  void a_snapshot_of_a_v1_table_may_list_its_manifests() {
    create("v1", "\"properties\":{\"format-version\":\"1\"},\"schema\":" + SCHEMA);

    ObjectNode updated = update(IcebergIdentifier.of(List.of("db"), "v1"), """
        {"action":"add-snapshot","snapshot":{"snapshot-id":7,"timestamp-ms":1,"manifests":["s3://warehouse/m"]}}""");

    assertEquals(7, updated.at("/metadata/snapshots/0/snapshot-id").asLong());
  }

  @Test
  void the_snapshot_id_beside_a_statistics_file_is_stored_inside_it() {
    ObjectNode updated = update(TABLE, """
        {"action":"set-statistics","snapshot-id":7,"statistics":{"statistics-path":"s3://warehouse/s",
         "file-size-in-bytes":1,"file-footer-size-in-bytes":1,"blob-metadata":[]}}""");

    assertEquals(7, updated.at("/metadata/statistics/0/snapshot-id").asLong());
  }

  @ParameterizedTest
  @ValueSource(strings = {"{}", "{\"schema-id\":0,\"summary\":{},\"default-namespace\":[\"db\"]}",
      "{\"schema-id\":0,\"summary\":{},\"default-namespace\":[\"db\"],\"representations\":[{\"type\":\"sql\"}]}",
      "{\"schema-id\":0,\"summary\":{\"a\":1},\"default-namespace\":[\"db\"],\"representations\":[]}"})
  void a_view_version_that_iceberg_cannot_read_is_refused(String version) {
    assertRefused(() -> catalog.createView(List.of("db"), IcebergJson.read("""
        {"name":"other","schema":%s,"view-version":%s}""".formatted(SCHEMA, version))));
    assertUpdateRefused(VIEW, "{\"action\":\"add-view-version\",\"view-version\":" + version + "}");
  }

  @ParameterizedTest
  @CsvSource({"partition-spec, '\"id\"'", "write-order, []", "properties, 5"})
  void a_part_of_a_create_that_is_no_object_is_refused_rather_than_ignored(String field, String value) {
    assertRefused(() -> create("other", "\"schema\":" + SCHEMA + ",\"" + field + "\":" + value));
    create("other", "\"schema\":" + SCHEMA + ",\"" + field + "\":null");
  }

  private ObjectNode create(String name, String rest) {
    return catalog.createTable(List.of("db"), IcebergJson.read("{\"name\":\"" + name + "\"," + rest + "}"));
  }

  private ObjectNode update(IcebergIdentifier identifier, String update) {
    return catalog.updateTable(identifier, IcebergJson.read("{\"requirements\":[],\"updates\":[" + update + "]}"),
        identifier.equals(VIEW));
  }

  private void assertUpdateRefused(IcebergIdentifier identifier, String update) {
    boolean view = identifier.equals(VIEW);
    ObjectNode before = catalog.loadTable(identifier, view);
    assertRefused(() -> update(identifier, update));
    assertEquals(before, catalog.loadTable(identifier, view));
  }

  private static void assertRefused(Runnable request) {
    IcebergCatalogException refused = assertThrows(IcebergCatalogException.class, request::run);
    assertEquals(400, refused.status());
    assertEquals("IllegalArgumentException", refused.type());
    assertTrue(refused.getMessage().startsWith("Invalid "), refused.getMessage());
  }

}
