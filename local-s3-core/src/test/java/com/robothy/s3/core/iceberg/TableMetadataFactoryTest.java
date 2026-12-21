package com.robothy.s3.core.iceberg;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

class TableMetadataFactoryTest {

  private static final String LOCATION = "s3://warehouse/db/orders";

  @Test
  void a_new_table_is_numbered_by_the_catalog() {
    ObjectNode metadata = TableMetadataFactory.createTableMetadata(LOCATION, IcebergJson.read("""
        {"name":"orders",
         "schema":{"type":"struct","schema-id":4,"fields":[
           {"id":3,"name":"id","required":true,"type":"long"},
           {"id":4,"name":"region","required":false,"type":"string"}]},
         "partition-spec":{"spec-id":3,"fields":[{"source-id":4,"name":"region","transform":"identity"}]},
         "write-order":{"order-id":5,"fields":[
           {"source-id":3,"transform":"identity","direction":"asc","null-order":"nulls-first"}]},
         "properties":{"format-version":"3","owner":"test"}}"""));

    assertEquals(3, metadata.path("format-version").asInt());
    assertFalse(metadata.path("properties").has("format-version"));
    assertEquals("test", metadata.path("properties").path("owner").asString());
    assertEquals(0L, metadata.path("next-row-id").asLong(-1));

    JsonNode schema = metadata.path("schemas").get(0);
    assertEquals(0, schema.path("schema-id").asInt());
    assertEquals(1, schema.path("fields").get(0).path("id").asInt());
    assertEquals(2, schema.path("fields").get(1).path("id").asInt());
    assertEquals(2, metadata.path("last-column-id").asInt());

    JsonNode spec = metadata.path("partition-specs").get(0);
    assertEquals(0, spec.path("spec-id").asInt());
    assertEquals(2, spec.path("fields").get(0).path("source-id").asInt());
    assertEquals(1000, spec.path("fields").get(0).path("field-id").asInt());
    assertEquals(1000, metadata.path("last-partition-id").asInt());

    assertEquals(1, metadata.path("default-sort-order-id").asInt());
    assertEquals(1, metadata.path("sort-orders").get(0).path("fields").get(0).path("source-id").asInt());
  }

  @Test
  void an_unpartitioned_unsorted_table_gets_the_specs_iceberg_reserves_for_it() {
    ObjectNode metadata = TableMetadataFactory.createTableMetadata(LOCATION, IcebergJson.read("""
        {"name":"orders","schema":{"type":"struct","fields":[]}}"""));

    assertEquals(TableMetadataFactory.DEFAULT_FORMAT_VERSION, metadata.path("format-version").asInt());
    assertEquals(0, metadata.path("last-column-id").asInt());
    assertEquals(999, metadata.path("last-partition-id").asInt());
    assertEquals(0, metadata.path("default-sort-order-id").asInt());
    assertFalse(metadata.has("next-row-id"));
  }

  @Test
  void a_partition_by_an_id_that_two_fields_share_is_refused() {
    // The request of review 1.1: answered 200 before, and partitioned by b instead of a.
    IcebergCatalogException failure = assertThrows(IcebergCatalogException.class,
        () -> TableMetadataFactory.createTableMetadata(LOCATION, IcebergJson.read("""
            {"name":"orders",
             "schema":{"type":"struct","fields":[
               {"id":1,"name":"a","required":true,"type":"long"},
               {"id":1,"name":"b","required":false,"type":"string"}]},
             "partition-spec":{"fields":[{"source-id":1,"name":"a","transform":"identity"}]}}""")));
    assertEquals(400, failure.status());
    assertEquals("Invalid schema: multiple fields for id 1", failure.getMessage());
  }

  @Test
  void a_request_without_a_schema_or_with_an_unknown_format_version_is_refused() {
    assertEquals(400, assertThrows(IcebergCatalogException.class,
        () -> TableMetadataFactory.createTableMetadata(LOCATION, IcebergJson.read("{\"name\":\"orders\"}")))
        .status());
    assertEquals("Unsupported format version: v4", assertThrows(IcebergCatalogException.class,
        () -> TableMetadataFactory.createTableMetadata(LOCATION, IcebergJson.read("""
            {"name":"orders","schema":{"type":"struct","fields":[]},"properties":{"format-version":4}}""")))
        .getMessage());
  }

}
