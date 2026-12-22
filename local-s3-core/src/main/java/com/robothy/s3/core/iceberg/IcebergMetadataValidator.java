package com.robothy.s3.core.iceberg;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Checks what a request adds to the metadata of a table or a view, before it is stored: see
 * {@code docs/data-tools.md#what-it-is-checked-against}.
 *
 * <p>The rules are what the parsers of the Iceberg library fail on, rather than all that the specification asks for: a
 * client that is merely unusual keeps working, and the metadata of a table that no engine could load is never written.
 */
final class IcebergMetadataValidator {

  private static final Set<String> PRIMITIVE_TYPES = Set.of("boolean", "int", "long", "float", "double", "date", "time",
      "timestamp", "timestamptz", "timestamp_ns", "timestamptz_ns", "string", "uuid", "binary", "unknown", "variant");

  private static final Pattern DECIMAL = Pattern.compile("decimal\\(\\s*(\\d{1,2})\\s*,\\s*\\d{1,9}\\s*\\)");

  private static final int MAX_DECIMAL_PRECISION = 38;

  /** The types that take parameters, besides {@linkplain #DECIMAL}. */
  private static final Pattern PARAMETERIZED_TYPE = Pattern.compile("fixed\\[\\s*\\d{1,9}\\s*]"
      + "|geometry\\s*(\\(\\s*[^)\\s][^)]*\\))?"
      + "|geography\\s*(\\(\\s*[^,)\\s][^,)]*(,\\s*(spherical|vincenty|thomas|andoyer|karney)\\s*)?\\))?");

  private IcebergMetadataValidator() {
  }

  /**
   * An object of a create request that may be left out.
   *
   * @return the object; {@code null} if the request has none.
   */
  @Nullable
  static JsonNode optionalObject(ObjectNode request, String field) {
    return request.hasNonNull(field) ? require(request, field, "create request", JsonNode::isObject, "an object") : null;
  }

  /*
   * Schemas.
   */

  /**
   * Check a schema.
   *
   * @param schema the schema.
   * @param idsAssigned whether the catalog assigns the IDs of the fields, as it does for a new table, so that a field may
   *     come without one.
   */
  static void requireSchema(JsonNode schema, boolean idsAssigned) {
    String what = "schema";
    if (!"struct".equals(schema.path("type").asString(null))) {
      throw invalid(what, "its type must be struct.");
    }
    Set<Integer> identifiers = new HashSet<>();
    requireStruct(schema, idsAssigned, true, identifiers);
    if (schema.hasNonNull("identifier-field-ids")) {
      for (JsonNode id : requireArray(schema, "identifier-field-ids", what)) {
        if (!isInt(id)) {
          throw invalid(what, "identifier-field-ids must be a list of integers.");
        }
        if (!identifiers.contains(id.asInt())) {
          throw invalid(what, "the field " + id.asInt() + " can't be an identifier field, which is a required field of a"
              + " primitive type other than float and double, and not within a list, a map or an optional field.");
        }
      }
    }
    if (!idsAssigned) {
      // Assigning fresh IDs is what finds two fields with the same one, or with the same name; the copy is dropped.
      FreshSchemaIds.assign((ObjectNode) schema.deepCopy(), null, null);
    }
  }

  /**
   * @param required whether the struct is always there, i.e. it is the schema, or a required field of one that is.
   * @param identifiers collects the IDs of the fields that can be an identifier field.
   */
  private static void requireStruct(JsonNode struct, boolean idsAssigned, boolean required, Set<Integer> identifiers) {
    for (JsonNode field : requireObjects(struct, "fields", "schema")) {
      requireString(field, "name", "schema");
      if (!idsAssigned) {
        requireInt(field, "id", "schema");
      }
      requireBoolean(field, "required", "schema");
      if (field.hasNonNull("doc")) {
        requireString(field, "doc", "schema");
      }
      boolean always = required && field.path("required").asBoolean();
      JsonNode type = field.path("type");
      requireType(type, field.path("name").asString(), idsAssigned, always, identifiers);
      if (always && type.isString() && isInt(field.path("id"))
          && !Set.of("float", "double").contains(type.asString().toLowerCase(Locale.ROOT))) {
        identifiers.add(field.path("id").asInt());
      }
    }
  }

  private static void requireType(JsonNode type, String field, boolean idsAssigned, boolean required,
                                  Set<Integer> identifiers) {
    if (type.isString()) {
      if (!isPrimitiveType(type.asString())) {
        throw invalid("schema", "the type " + type + " of the field " + field + " is not a type of Iceberg.");
      }
      return;
    }
    switch (type.path("type").asString("")) {
      case "struct" -> requireStruct(type, idsAssigned, required, identifiers);
      case "list" -> {
        if (!idsAssigned) {
          requireInt(type, "element-id", "schema");
        }
        requireBoolean(type, "element-required", "schema");
        requireType(type.path("element"), field + ".element", idsAssigned, false, identifiers);
      }
      case "map" -> {
        if (!idsAssigned) {
          requireInt(type, "key-id", "schema");
          requireInt(type, "value-id", "schema");
        }
        requireBoolean(type, "value-required", "schema");
        requireType(type.path("key"), field + ".key", idsAssigned, false, identifiers);
        requireType(type.path("value"), field + ".value", idsAssigned, false, identifiers);
      }
      default -> throw invalid("schema", "the field " + field + " must have a type, which is the name of a primitive"
          + " type, or a struct, a list or a map.");
    }
  }

  private static boolean isPrimitiveType(String type) {
    String name = type.toLowerCase(Locale.ROOT);
    Matcher decimal = DECIMAL.matcher(name);
    return PRIMITIVE_TYPES.contains(name) || PARAMETERIZED_TYPE.matcher(name).matches()
        || decimal.matches() && Integer.parseInt(decimal.group(1)) <= MAX_DECIMAL_PRECISION;
  }

  /*
   * Partition specs and sort orders.
   */

  /**
   * Check the {@code fields} of a partition spec, whose {@code field-id}s the catalog assigns if they are left out.
   */
  static void requirePartitionSpec(JsonNode spec) {
    String what = "partition spec";
    Set<String> names = new HashSet<>();
    for (JsonNode field : requireObjects(spec, "fields", what)) {
      require(field, "name", what, name -> name.isString() && !name.asString().isEmpty(), "a string that isn't empty");
      requireTransform(field, what);
      if (field.hasNonNull("field-id")) {
        requireInt(field, "field-id", what);
      }
      if (!names.add(field.path("name").asString())) {
        throw invalid(what, "multiple fields for name " + field.path("name").asString());
      }
    }
  }

  static void requireSortOrder(JsonNode order) {
    String what = "sort order";
    for (JsonNode field : requireObjects(order, "fields", what)) {
      requireTransform(field, what);
      requireOneOf(field, "direction", what, "asc", "desc");
      requireOneOf(field, "null-order", what, "nulls-first", "nulls-last");
    }
  }

  private static void requireTransform(JsonNode field, String what) {
    requireString(field, "transform", what);
    // A transform of several arguments names them in source-ids instead, e.g. in a v3 spec.
    if (field.has("source-ids") && !field.has("source-id")) {
      requireInts(field, "source-ids", what);
    } else {
      requireInt(field, "source-id", what);
    }
  }

  /*
   * Snapshots, and what refers to them.
   */

  static void requireSnapshot(JsonNode snapshot) {
    String what = "snapshot";
    requireLong(snapshot, "snapshot-id", what);
    requireLong(snapshot, "timestamp-ms", what);
    if (snapshot.has("parent-snapshot-id")) {
      requireLong(snapshot, "parent-snapshot-id", what);
    }
    if (snapshot.has("sequence-number")) {
      requireLong(snapshot, "sequence-number", what);
    }
    if (snapshot.hasNonNull("schema-id")) {
      requireInt(snapshot, "schema-id", what);
    }
    if (snapshot.has("manifest-list")) {
      requireString(snapshot, "manifest-list", what);
    } else {
      // The snapshot of a v1 table may list its manifests itself.
      requireStrings(snapshot, "manifests", what);
    }
    if (snapshot.has("summary")) {
      requireStringMap(snapshot, "summary", what);
    }
    if (snapshot.hasNonNull("first-row-id")) {
      requireNonNegative(snapshot, "first-row-id", what);
      requireNonNegative(snapshot, "added-rows", what);
    } else if (snapshot.hasNonNull("added-rows")) {
      requireLong(snapshot, "added-rows", what);
    }
    if (snapshot.hasNonNull("key-id")) {
      requireString(snapshot, "key-id", what);
    }
  }

  static void requireSnapshotRef(JsonNode ref) {
    String what = "snapshot ref";
    requireOneOf(ref, "type", what, "branch", "tag");
    for (String field : List.of("min-snapshots-to-keep", "max-snapshot-age-ms", "max-ref-age-ms")) {
      if (!ref.has(field)) {
        continue;
      }
      requireLong(ref, field, what);
      if (ref.path(field).asLong() <= 0) {
        throw invalid(what, field + " must be greater than 0.");
      }
      if (!"max-ref-age-ms".equals(field) && "tag".equalsIgnoreCase(ref.path("type").asString())) {
        throw invalid(what, "a tag has no " + field + ".");
      }
    }
    if (ref.has("min-snapshots-to-keep")) {
      requireInt(ref, "min-snapshots-to-keep", what);
    }
  }

  static void requireStatistics(JsonNode statistics) {
    String what = "statistics file";
    requireStatisticsFile(statistics, what);
    requireLong(statistics, "file-footer-size-in-bytes", what);
    for (JsonNode blob : requireObjects(statistics, "blob-metadata", what)) {
      requireString(blob, "type", what);
      requireLong(blob, "snapshot-id", what);
      requireLong(blob, "sequence-number", what);
      requireInts(blob, "fields", what);
      if (blob.has("properties")) {
        requireStringMap(blob, "properties", what);
      }
    }
  }

  static void requirePartitionStatistics(JsonNode statistics) {
    requireStatisticsFile(statistics, "partition statistics file");
  }

  private static void requireStatisticsFile(JsonNode statistics, String what) {
    requireLong(statistics, "snapshot-id", what);
    requireString(statistics, "statistics-path", what);
    requireLong(statistics, "file-size-in-bytes", what);
  }

  static void requireEncryptionKey(JsonNode key) {
    String what = "encryption key";
    requireString(key, "key-id", what);
    requireString(key, "encrypted-key-metadata", what);
    if (key.hasNonNull("encrypted-by-id")) {
      requireString(key, "encrypted-by-id", what);
    }
    if (key.has("properties")) {
      requireStringMap(key, "properties", what);
    }
  }

  /*
   * Views.
   */

  /**
   * Check the version of a view, whose ID, and whose timestamp if it is left out, the catalog assigns. The ID of its
   * schema is left to the caller, since that of a new view is assigned too.
   */
  static void requireViewVersion(JsonNode version) {
    String what = "view version";
    if (version.hasNonNull("timestamp-ms")) {
      requireLong(version, "timestamp-ms", what);
    }
    requireStringMap(version, "summary", what);
    if (version.hasNonNull("default-catalog")) {
      requireString(version, "default-catalog", what);
    }
    requireStrings(version, "default-namespace", what);
    for (JsonNode representation : requireObjects(version, "representations", what)) {
      requireString(representation, "type", what);
      if ("sql".equalsIgnoreCase(representation.path("type").asString())) {
        requireString(representation, "sql", what);
        requireString(representation, "dialect", what);
      }
    }
  }

  static void requireViewSchemaId(JsonNode version) {
    requireInt(version, "schema-id", "view version");
  }

  /*
   * Single fields.
   */

  private static JsonNode requireArray(JsonNode node, String field, String what) {
    return require(node, field, what, JsonNode::isArray, "a list");
  }

  private static JsonNode requireObjects(JsonNode node, String field, String what) {
    return requireAll(node, field, what, JsonNode::isObject, "objects");
  }

  private static void requireStrings(JsonNode node, String field, String what) {
    requireAll(node, field, what, JsonNode::isString, "strings");
  }

  private static void requireInts(JsonNode node, String field, String what) {
    requireAll(node, field, what, IcebergMetadataValidator::isInt, "integers");
  }

  private static JsonNode requireAll(JsonNode node, String field, String what, Predicate<JsonNode> valid, String kind) {
    JsonNode values = requireArray(node, field, what);
    for (JsonNode value : values) {
      if (!valid.test(value)) {
        throw invalid(what, field + " must be a list of " + kind + ".");
      }
    }
    return values;
  }

  private static void requireStringMap(JsonNode node, String field, String what) {
    for (JsonNode value : require(node, field, what, JsonNode::isObject, "an object").values()) {
      if (!value.isString()) {
        throw invalid(what, "the values of " + field + " must be strings.");
      }
    }
  }

  private static void requireString(JsonNode node, String field, String what) {
    require(node, field, what, JsonNode::isString, "a string");
  }

  private static void requireBoolean(JsonNode node, String field, String what) {
    require(node, field, what, JsonNode::isBoolean, "true or false");
  }

  private static void requireInt(JsonNode node, String field, String what) {
    require(node, field, what, IcebergMetadataValidator::isInt, "an integer");
  }

  private static void requireLong(JsonNode node, String field, String what) {
    require(node, field, what, IcebergMetadataValidator::isLong, "an integer");
  }

  private static void requireNonNegative(JsonNode node, String field, String what) {
    require(node, field, what, value -> isLong(value) && value.asLong() >= 0, "an integer that isn't negative");
  }

  private static void requireOneOf(JsonNode node, String field, String what, String one, String other) {
    require(node, field, what,
        value -> value.isString() && (one.equalsIgnoreCase(value.asString()) || other.equalsIgnoreCase(value.asString())),
        one + " or " + other);
  }

  private static JsonNode require(JsonNode node, String field, String what, Predicate<JsonNode> valid, String kind) {
    JsonNode value = node.get(field);
    if (value == null || !valid.test(value)) {
      throw invalid(what, field + (value == null ? " is required, and" : "") + " must be " + kind + ".");
    }
    return value;
  }

  private static boolean isInt(@Nullable JsonNode value) {
    return value != null && value.isIntegralNumber() && value.canConvertToInt();
  }

  private static boolean isLong(JsonNode value) {
    return value.isIntegralNumber() && value.canConvertToLong();
  }

  private static IcebergCatalogException invalid(String what, String problem) {
    return IcebergCatalogException.badRequest("Invalid " + what + ": " + problem);
  }

}
