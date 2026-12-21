package com.robothy.s3.core.iceberg;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

class FreshSchemaIdsTest {

  @Test
  void ids_are_assigned_from_one_in_the_order_of_the_iceberg_library() {
    ObjectNode schema = schema("""
        {"id":7,"name":"tags","required":false,"type":{"type":"list","element-id":8,"element-required":false,
          "element":{"type":"struct","fields":[{"id":9,"name":"k","required":false,"type":"string"}]}}},
        {"id":3,"name":"attrs","required":false,"type":{"type":"map","key-id":4,"key":"string",
          "value-id":5,"value-required":false,"value":"long"}},
        {"id":10,"name":"id","required":true,"type":"long"}""");

    assertEquals(7, FreshSchemaIds.assign(schema, null, null));

    // The direct fields first, then the list's element and its struct, then the map's key and value.
    JsonNode fields = schema.path("fields");
    assertEquals(1, fields.get(0).path("id").asInt());
    assertEquals(2, fields.get(1).path("id").asInt());
    assertEquals(3, fields.get(2).path("id").asInt());
    assertEquals(4, fields.get(0).path("type").path("element-id").asInt());
    assertEquals(5, fields.get(0).path("type").path("element").path("fields").get(0).path("id").asInt());
    assertEquals(6, fields.get(1).path("type").path("key-id").asInt());
    assertEquals(7, fields.get(1).path("type").path("value-id").asInt());
  }

  @Test
  void what_points_at_a_field_moves_with_it() {
    ObjectNode schema = schema("""
        {"id":5,"name":"a","required":true,"type":"long"},
        {"id":3,"name":"b","required":false,"type":"string"}""");
    schema.set("identifier-field-ids", IcebergJson.newArray().add(5));
    ObjectNode spec = IcebergJson.read("""
        {"spec-id":0,"fields":[{"source-id":3,"field-id":1000,"name":"b","transform":"identity"},
          {"source-ids":[5,3],"field-id":1001,"name":"ab","transform":"bucket[4]"}]}""");
    ObjectNode order = IcebergJson.read("""
        {"order-id":1,"fields":[
          {"source-id":5,"transform":"identity","direction":"asc","null-order":"nulls-first"}]}""");

    assertEquals(2, FreshSchemaIds.assign(schema, spec, order));

    assertEquals(1, schema.path("identifier-field-ids").get(0).asInt());
    assertEquals(2, spec.path("fields").get(0).path("source-id").asInt());
    assertEquals(1, spec.path("fields").get(1).path("source-ids").get(0).asInt());
    assertEquals(2, spec.path("fields").get(1).path("source-ids").get(1).asInt());
    assertEquals(1, order.path("fields").get(0).path("source-id").asInt());
  }

  @Test
  void a_schema_without_fields_has_no_last_column_id() {
    assertEquals(0, FreshSchemaIds.assign(schema(""), null, null));
  }

  @Test
  void fields_without_an_id_are_numbered_without_a_clash() {
    ObjectNode schema = schema("""
        {"name":"a","required":true,"type":"long"},
        {"name":"b","required":false,"type":"string"}""");

    assertEquals(2, FreshSchemaIds.assign(schema, null, null));
  }

  @Test
  void two_fields_with_the_same_id_are_refused() {
    ObjectNode schema = schema("""
        {"id":1,"name":"a","required":true,"type":"long"},
        {"id":1,"name":"b","required":false,"type":"string"}""");
    ObjectNode spec = IcebergJson.read("""
        {"spec-id":0,"fields":[{"source-id":1,"field-id":1000,"name":"a","transform":"identity"}]}""");

    // Before, the second field won the ID and the table was partitioned by b.
    IcebergCatalogException failure = assertThrows(IcebergCatalogException.class,
        () -> FreshSchemaIds.assign(schema, spec, null));
    assertEquals(400, failure.status());
    assertEquals("IllegalArgumentException", failure.type());
    assertEquals("Invalid schema: multiple fields for id 1", failure.getMessage());
  }

  @Test
  void a_nested_id_that_a_field_already_holds_is_refused() {
    ObjectNode schema = schema("""
        {"id":1,"name":"a","required":true,"type":"long"},
        {"id":2,"name":"tags","required":false,"type":{"type":"list","element-id":1,"element-required":false,
          "element":"string"}}""");

    IcebergCatalogException failure = assertThrows(IcebergCatalogException.class,
        () -> FreshSchemaIds.assign(schema, null, null));
    assertEquals("Invalid schema: multiple fields for id 1", failure.getMessage());
  }

  @Test
  void two_fields_of_a_struct_with_the_same_name_are_refused() {
    ObjectNode schema = schema("""
        {"id":1,"name":"a","required":true,"type":"long"},
        {"id":2,"name":"a","required":false,"type":"string"}""");

    IcebergCatalogException failure = assertThrows(IcebergCatalogException.class,
        () -> FreshSchemaIds.assign(schema, null, null));
    assertEquals(400, failure.status());
    assertEquals("Invalid schema: multiple fields for name a", failure.getMessage());
  }

  @Test
  void a_nested_field_that_shares_its_full_name_with_another_is_refused() {
    ObjectNode schema = schema("""
        {"id":1,"name":"a.b","required":true,"type":"long"},
        {"id":2,"name":"a","required":false,"type":{"type":"struct","fields":[
          {"id":3,"name":"b","required":false,"type":"string"}]}}""");

    IcebergCatalogException failure = assertThrows(IcebergCatalogException.class,
        () -> FreshSchemaIds.assign(schema, null, null));
    assertEquals("Invalid schema: multiple fields for name a.b", failure.getMessage());
  }

  @Test
  void the_same_name_in_two_structs_is_two_full_names() {
    ObjectNode schema = schema("""
        {"id":1,"name":"a","required":false,"type":{"type":"struct","fields":[
          {"id":2,"name":"x","required":false,"type":"string"}]}},
        {"id":3,"name":"b","required":false,"type":{"type":"map","key-id":4,"key":"string","value-id":5,
          "value-required":false,"value":{"type":"struct","fields":[
            {"id":6,"name":"x","required":false,"type":"string"}]}}}""");

    assertEquals(6, FreshSchemaIds.assign(schema, null, null));
  }

  private static ObjectNode schema(String fields) {
    return IcebergJson.read("{\"type\":\"struct\",\"schema-id\":0,\"fields\":[" + fields + "]}");
  }

}
