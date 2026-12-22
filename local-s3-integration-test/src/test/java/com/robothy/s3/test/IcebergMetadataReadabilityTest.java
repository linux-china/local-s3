package com.robothy.s3.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.robothy.s3.core.iceberg.IcebergCatalogException;
import com.robothy.s3.core.iceberg.IcebergCatalogService;
import com.robothy.s3.core.iceberg.IcebergIdentifier;
import com.robothy.s3.core.iceberg.IcebergJson;
import com.robothy.s3.core.s3tables.S3TablesArn;
import com.robothy.s3.core.s3tables.S3TablesException;
import com.robothy.s3.core.s3tables.S3TablesService;
import com.robothy.s3.core.service.manager.LocalS3Manager;
import com.robothy.s3.core.service.manager.iceberg.LocalS3IcebergManager;
import com.robothy.s3.core.service.manager.s3tables.LocalS3TablesManager;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.stream.Stream;
import org.apache.iceberg.PartitionSpec;
import org.apache.iceberg.Snapshot;
import org.apache.iceberg.TableMetadata;
import org.apache.iceberg.TableMetadataParser;
import org.apache.iceberg.types.Types;
import org.apache.iceberg.view.ViewMetadataParser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.JsonPointer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.exc.JsonNodeException;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Whether the Iceberg library reads back whatever the catalog accepts: see
 * {@code docs/data-tools.md#what-it-is-checked-against}. Each request is sent once for every way to spoil one of its
 * fields; the catalog may refuse it, but must not store metadata that no engine can load.
 *
 * <p>The rules of the catalog are its own, so this is what finds one that a new Iceberg release adds.
 */
@Tag("data-tools")
class IcebergMetadataReadabilityTest {

  private static final List<String> BAD_VALUES = List.of("null", "true", "\"nonsense\"", "\"\"", "-1", "1.5",
      "99999999999", "{}", "{\"a\":1}", "[]", "[\"zz\"]", "[null]", "[{\"a\":1}]");

  private static final String SCHEMA = """
      {"type":"struct","schema-id":0,"identifier-field-ids":[1],"fields":[
        {"id":1,"name":"id","required":true,"type":"long"},
        {"id":2,"name":"s","required":false,"type":"string","doc":"text"},
        {"id":3,"name":"d","required":false,"type":"decimal(9, 2)"},
        {"id":4,"name":"l","required":false,"type":{"type":"list","element-id":5,"element-required":false,
          "element":{"type":"struct","fields":[{"id":6,"name":"x","required":false,"type":"fixed[4]"}]}}},
        {"id":7,"name":"m","required":false,"type":{"type":"map","key-id":8,"key":"string","value-id":9,
          "value-required":false,"value":"timestamptz"}}]}""";

  private static final String CREATE_TABLE = """
      {"name":"t#n","schema":%s,"location":"s3://warehouse/db/t#n",
       "partition-spec":{"spec-id":0,"fields":[
         {"source-id":1,"field-id":1000,"name":"p","transform":"bucket[4]"},
         {"source-id":2,"field-id":1001,"name":"p2","transform":"truncate[2]"}]},
       "write-order":{"order-id":1,"fields":[
         {"source-id":1,"transform":"identity","direction":"asc","null-order":"nulls-first"}]},
       "properties":{"format-version":"3","owner":"test"}}""".formatted(SCHEMA);

  private static final String VIEW_VERSION = """
      {"version-id":1,"timestamp-ms":1700000000000,"schema-id":0,"summary":{"engine":"test"},"default-catalog":"c",
       "default-namespace":["db"],"representations":[{"type":"sql","sql":"SELECT 1","dialect":"spark"}]}""";

  private static final String CREATE_VIEW = """
      {"name":"v#n","schema":%s,"view-version":%s,"properties":{"owner":"test"}}""".formatted(SCHEMA, VIEW_VERSION);

  private static final String SNAPSHOT = """
      {"action":"add-snapshot","snapshot":{"snapshot-id":7,"parent-snapshot-id":3,"sequence-number":1,
        "timestamp-ms":1700000000000,"first-row-id":0,"added-rows":1,"schema-id":0,
        "manifest-list":"s3://warehouse/m","summary":{"operation":"append","a":"b"}}}""";

  private static final AtomicInteger UNIQUE = new AtomicInteger();

  private IcebergCatalogService catalog;

  private S3TablesService s3Tables;

  private String tableBucket;

  /**
   * A valid request.
   *
   * @param prepared the updates that the table takes before the request.
   */
  private record Request(String name, String body, String prepared) {
    @Override
    public String toString() {
      return name;
    }
  }

  @BeforeEach
  void createCatalogs() {
    LocalS3Manager s3Manager = LocalS3Manager.createInMemoryS3Manager();
    s3Manager.bucketService().createBucket("warehouse");
    catalog = LocalS3IcebergManager.createInMemory(null, s3Manager.bucketService(), s3Manager.objectService(),
        "s3://warehouse/", false).icebergCatalogService();
    catalog.createNamespace(IcebergJson.read("{\"namespace\":[\"db\"]}"));
    s3Tables = LocalS3TablesManager.createInMemory(null, s3Manager.bucketService(), s3Manager.objectService(),
        "us-east-1", S3TablesArn.DEFAULT_ACCOUNT_ID).s3TablesService();
    tableBucket = s3Tables.createTableBucket(IcebergJson.read("{\"name\":\"sales\"}")).path("arn").asString();
    s3Tables.createNamespace(tableBucket, IcebergJson.read("{\"namespace\":[\"ns\"]}"));
  }

  static Stream<Request> tableUpdates() {
    return Stream.of(
        update("add-schema", """
            {"action":"add-schema","schema":%s}""".formatted(SCHEMA.replace("\"s\"", "\"renamed\"")), ""),
        update("add-spec", """
            {"action":"add-spec","spec":{"spec-id":3,"fields":[
              {"source-id":1,"field-id":1005,"name":"q","transform":"bucket[8]"},
              {"source-id":2,"name":"q2","transform":"identity"}]}}""", ""),
        update("add-sort-order", """
            {"action":"add-sort-order","sort-order":{"order-id":2,"fields":[
              {"source-id":2,"transform":"identity","direction":"desc","null-order":"nulls-last"}]}}""", ""),
        update("add-snapshot", SNAPSHOT, ""),
        update("set-snapshot-ref", """
            {"action":"set-snapshot-ref","ref-name":"b","type":"branch","snapshot-id":7,"min-snapshots-to-keep":2,
             "max-snapshot-age-ms":5,"max-ref-age-ms":6}""", SNAPSHOT),
        update("set-statistics", """
            {"action":"set-statistics","snapshot-id":7,"statistics":{"snapshot-id":7,
              "statistics-path":"s3://warehouse/s","file-size-in-bytes":1,"file-footer-size-in-bytes":1,
              "blob-metadata":[{"type":"t","snapshot-id":7,"sequence-number":1,"fields":[1],
                "properties":{"a":"b"}}]}}""", ""),
        update("set-partition-statistics", """
            {"action":"set-partition-statistics","partition-statistics":{"snapshot-id":7,
              "statistics-path":"s3://warehouse/p","file-size-in-bytes":1}}""", ""),
        update("set-properties", "{\"action\":\"set-properties\",\"updates\":{\"a\":\"b\"}}", ""),
        update("add-encryption-key", """
            {"action":"add-encryption-key","encryption-key":{"key-id":"k","encrypted-key-metadata":"eA==",
              "encrypted-by-id":"b","properties":{"a":"b"}}}""", ""));
  }

  static Stream<Request> viewUpdates() {
    return Stream.of(
        update("add-schema", """
            {"action":"add-schema","schema":%s}""".formatted(SCHEMA.replace("\"s\"", "\"renamed\"")), ""),
        update("add-view-version", """
            {"action":"add-view-version","view-version":%s}""".formatted(
            VIEW_VERSION.replace("SELECT 1", "SELECT 2")), ""));
  }

  private static Request update(String action, String update, String prepared) {
    return new Request(action, updates(update), prepared);
  }

  private static String updates(String updates) {
    return "{\"requirements\":[],\"updates\":[" + updates + "]}";
  }

  @ParameterizedTest
  @ValueSource(strings = {"1", "2", "3"})
  void a_created_table_is_readable(String formatVersion) {
    assertReadable(CREATE_TABLE.replace("\"format-version\":\"3\"", "\"format-version\":\"" + formatVersion + "\""),
        false, (body, unique) -> catalog.createTable(List.of("db"), body));
  }

  @ParameterizedTest
  @MethodSource("tableUpdates")
  void an_updated_table_is_readable(Request request) {
    assertReadable(request.body(), false, (body, unique) -> {
      IcebergIdentifier table = IcebergIdentifier.of(List.of("db"), "t" + unique);
      catalog.createTable(List.of("db"), IcebergJson.read(CREATE_TABLE.replace("#n", unique)));
      if (!request.prepared().isEmpty()) {
        catalog.updateTable(table, IcebergJson.read(updates(request.prepared())), false);
      }
      return catalog.updateTable(table, body, false);
    });
  }

  @Test
  void a_created_view_is_readable() {
    assertReadable(CREATE_VIEW, true, (body, unique) -> catalog.createView(List.of("db"), body));
  }

  @ParameterizedTest
  @MethodSource("viewUpdates")
  void an_updated_view_is_readable(Request request) {
    assertReadable(request.body(), true, (body, unique) -> {
      catalog.createView(List.of("db"), IcebergJson.read(CREATE_VIEW.replace("#n", unique)));
      return catalog.updateTable(IcebergIdentifier.of(List.of("db"), "v" + unique), body, true);
    });
  }

  @ParameterizedTest
  @ValueSource(strings = {"schema", "schemaV2"})
  void a_table_of_s3_tables_is_readable(String schema) {
    assertReadable("""
        {"name":"t#n","format":"ICEBERG","metadata":{"iceberg":{"properties":{"owner":"test"},
          "%s":{"type":"struct","identifierFieldIds":[1],"fields":[{"id":1,"name":"a","type":"int","required":true},
            {"id":2,"name":"b","type":"string","required":false}]},
          "partitionSpec":{"specId":0,"fields":[{"sourceId":1,"fieldId":1000,"transform":"bucket[4]","name":"p"}]},
          "writeOrder":{"orderId":1,"fields":[
            {"sourceId":1,"transform":"identity","direction":"asc","nullOrder":"nulls-first"}]}}}}"""
        .formatted(schema), false, (body, unique) -> {
          s3Tables.createTable(tableBucket, "ns", body);
          return s3Tables.catalogOfWarehouse(tableBucket)
              .loadTable(IcebergIdentifier.of(List.of("ns"), "t" + unique), false);
        });
  }

  @ParameterizedTest
  @ValueSource(strings = {"long", "LONG", "Decimal(9,2)", "decimal( 9 , 2 )", "decimal(38,38)", "decimal(39,1)",
      "decimal(9,99)", "decimal(9)", "decimal", "decimal(0,0)", "fixed[1]", "fixed[ 16 ]", "fixed", "fixed[]", "fixed(3)",
      "fixed[0]", "timestamp_ns", "timestamptz_ns", "variant", "unknown", "geometry", "geometry(srid:3857)", "geometry()",
      "geometry( )", "geometry(a,b)", "geography", "geography(srid:4326)", "geography(srid:4326, spherical)",
      "geography(srid:4326,KARNEY)", "geography(srid:4326, zz)", "geography()", "geography(,)", "geography(a,)",
      "geography(srid:4326, spherical", "time", "date", "uuid", "binary", "string", " string", "varchar", "integer",
      "bigint", "timestamp_ltz", "tinyint", "null"})
  void the_catalog_knows_the_types_of_iceberg(String type) {
    boolean known;
    try {
      Types.fromTypeName(type);
      known = true;
    } catch (RuntimeException e) {
      known = false;
    }
    String create = CREATE_TABLE.replace("decimal(9, 2)", type);
    String problem = problem(create, false, (body, unique) -> catalog.createTable(List.of("db"), body));
    assertEquals(known, problem != null, type);
    assertTrue(!known || problem.isEmpty(), problem);
  }

  /** Send a request as it is, which has to succeed, and then once for every way to spoil one of its fields. */
  private static void assertReadable(String body, boolean view, BiFunction<ObjectNode, String, ObjectNode> send) {
    assertEquals("", problem(body, view, send), "The valid request.");

    List<String> unreadable = new ArrayList<>();
    JsonNode valid = IcebergJson.read(body);
    for (JsonPointer pointer : pointers(valid, JsonPointer.empty(), new ArrayList<>())) {
      for (String value : BAD_VALUES) {
        JsonNode spoiled = valid.deepCopy();
        JsonNode parent = spoiled.at(pointer.head());
        if (parent instanceof ObjectNode object) {
          object.set(pointer.last().getMatchingProperty(), read(value));
        } else {
          ((ArrayNode) parent).set(pointer.last().getMatchingIndex(), read(value));
        }
        collect(unreadable, pointer + " = " + value, problem(IcebergJson.write(spoiled), view, send));
      }

      JsonNode without = valid.deepCopy();
      JsonNode parent = without.at(pointer.head());
      if (parent instanceof ObjectNode object) {
        object.remove(pointer.last().getMatchingProperty());
      } else {
        ((ArrayNode) parent).remove(pointer.last().getMatchingIndex());
        JsonNode doubled = valid.deepCopy();
        ((ArrayNode) doubled.at(pointer.head())).add(valid.at(pointer).deepCopy());
        collect(unreadable, pointer + " doubled", problem(IcebergJson.write(doubled), view, send));
      }
      collect(unreadable, pointer + " removed", problem(IcebergJson.write(without), view, send));
    }
    assertTrue(unreadable.isEmpty(), () -> unreadable.size() + " requests are accepted, but can't be read back:\n"
        + String.join("\n", unreadable.subList(0, Math.min(20, unreadable.size()))));
  }

  private static JsonNode read(String value) {
    return IcebergJson.read("{\"value\":" + value + "}").get("value");
  }

  private static void collect(List<String> unreadable, String spoiled, String problem) {
    if (problem != null && !problem.isEmpty()) {
      unreadable.add(spoiled + " -> " + problem);
    }
  }

  /**
   * @return {@code null} if the request is refused, an empty string if Iceberg reads what it leaves, and otherwise why it
   *     doesn't.
   */
  private static String problem(String body, boolean view, BiFunction<ObjectNode, String, ObjectNode> send) {
    String unique = String.valueOf(UNIQUE.incrementAndGet());
    ObjectNode result;
    try {
      result = send.apply(IcebergJson.read(body.replace("#n", unique)), unique);
    } catch (IcebergCatalogException | S3TablesException | JsonNodeException e) {
      return null;
    }
    String metadata = IcebergJson.write(result.get("metadata"));
    try {
      if (view) {
        assertNotNull(ViewMetadataParser.fromJson("s3://warehouse/m", metadata).schema());
      } else {
        // The parts that the library reads only when they are asked for.
        TableMetadata table = TableMetadataParser.fromJson("s3://warehouse/m", metadata);
        table.specs().forEach(PartitionSpec::partitionType);
        table.snapshots().forEach(Snapshot::summary);
      }
      return "";
    } catch (RuntimeException e) {
      return e.toString();
    }
  }

  private static List<JsonPointer> pointers(JsonNode node, JsonPointer at, List<JsonPointer> pointers) {
    if (node instanceof ObjectNode object) {
      object.properties().forEach(property -> {
        JsonPointer pointer = at.appendProperty(property.getKey());
        pointers.add(pointer);
        pointers(property.getValue(), pointer, pointers);
      });
    } else if (node instanceof ArrayNode array) {
      for (int i = 0; i < array.size(); i++) {
        JsonPointer pointer = at.appendIndex(i);
        pointers.add(pointer);
        pointers(array.get(i), pointer, pointers);
      }
    }
    return pointers;
  }

}
