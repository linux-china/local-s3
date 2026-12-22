package com.robothy.s3.core.iceberg;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Applies the {@code requirements} and the {@code updates} of a commit to the metadata of a table or a view, which is
 * what a commit to an Iceberg REST catalog is: the client doesn't send the new metadata, it sends the conditions that
 * the table it read must still satisfy and the changes to apply to it, and the catalog decides whether the commit wins.
 *
 * <p>The requirements are checked first, against the metadata as it now is, and all of them before anything is
 * applied. A requirement that doesn't hold means another writer committed in between, and the commit is refused with
 * {@code 409 CommitFailedException}, which is the answer a client retries on: it refreshes the table, replays its
 * changes against the new metadata and commits again. That retry is why the requirements must be checked exactly —
 * accepting a commit that should have lost would silently drop the other writer's work.
 *
 * <p>The updates are then applied in order to a copy of the metadata, so that a failure partway leaves the table as it
 * was. An update whose action LocalS3 doesn't know is refused rather than ignored, for the same reason: dropping it
 * would answer a client with metadata that isn't what it asked for.
 */
final class IcebergMetadataUpdater {

  private static final String REPLACE_DROP_DIALECT_ALLOWED = "replace.drop-dialect.allowed";
  private static final String VERSION_HISTORY_SIZE = "version.history.num-entries";
  private static final int VERSION_HISTORY_SIZE_DEFAULT = 10;

  private IcebergMetadataUpdater() {
  }

  /**
   * Check the requirements of a commit.
   *
   * @param base the metadata of the table as it now is; {@code null} if the table doesn't exist.
   * @param requirements the {@code requirements} of the request; {@code null} for none.
   * @param view whether the target is a view, whose UUID is asserted under another name.
   * @throws IcebergCatalogException if a requirement doesn't hold.
   */
  static void checkRequirements(@Nullable ObjectNode base, @Nullable JsonNode requirements, boolean view) {
    if (requirements == null || !requirements.isArray()) {
      return;
    }
    for (JsonNode requirement : requirements) {
      String type = requirement.path("type").asString("");
      if ("assert-create".equals(type)) {
        if (base != null) {
          throw IcebergCatalogException.commitFailed("Requirement failed: table already exists");
        }
        continue;
      }
      if (base == null) {
        throw IcebergCatalogException.commitFailed(
            "Requirement failed: " + (view ? "view" : "table") + " does not exist");
      }
      switch (type) {
        case "assert-table-uuid" -> assertEquals("UUID does not match",
            base.path("table-uuid").asString(null), requirement.path("uuid").asString(null));
        case "assert-view-uuid" -> assertEquals("view UUID does not match",
            base.path("view-uuid").asString(null), requirement.path("uuid").asString(null));
        case "assert-ref-snapshot-id" -> assertRef(base, requirement);
        case "assert-last-assigned-field-id" -> assertInt(base, "last-column-id",
            requirement, "last-assigned-field-id", "last assigned field id changed");
        case "assert-current-schema-id" -> assertInt(base, "current-schema-id",
            requirement, "current-schema-id", "current schema changed");
        case "assert-last-assigned-partition-id" -> assertInt(base, "last-partition-id",
            requirement, "last-assigned-partition-id", "last assigned partition id changed");
        case "assert-default-spec-id" -> assertInt(base, "default-spec-id",
            requirement, "default-spec-id", "default partition spec changed");
        case "assert-default-sort-order-id" -> assertInt(base, "default-sort-order-id",
            requirement, "default-sort-order-id", "default sort order changed");
        default -> throw IcebergCatalogException.badRequest("Unsupported requirement: " + type);
      }
    }
  }

  private static void assertEquals(String what, String current, String expected) {
    if (expected == null || !expected.equals(current)) {
      throw IcebergCatalogException.commitFailed(
          "Requirement failed: " + what + ": expected " + expected + " != " + current);
    }
  }

  private static void assertInt(ObjectNode base, String field, JsonNode requirement, String expectedField,
                                String what) {
    JsonNode expected = requirement.get(expectedField);
    if (expected == null || !expected.isIntegralNumber()) {
      throw IcebergCatalogException.badRequest("Invalid requirement: " + expectedField + " is required.");
    }
    int current = base.path(field).asInt(-1);
    if (current != expected.asInt()) {
      throw IcebergCatalogException.commitFailed(
          "Requirement failed: " + what + ": expected id " + expected.asInt() + " != " + current);
    }
  }

  /**
   * Check that a branch or a tag is where the commit expects it, which is the requirement that decides an ordinary
   * append: two writers that both append to {@code main} from the same snapshot send the same expected snapshot ID,
   * and only the first to commit finds it there.
   */
  private static void assertRef(ObjectNode base, JsonNode requirement) {
    String ref = requirement.path("ref").asString("");
    JsonNode expected = requirement.get("snapshot-id");
    JsonNode current = base.path("refs").get(ref);
    if (expected == null || expected.isNull()) {
      if (current != null) {
        throw IcebergCatalogException.commitFailed(
            "Requirement failed: branch or tag " + ref + " already exists");
      }
      return;
    }
    if (current == null) {
      throw IcebergCatalogException.commitFailed("Requirement failed: branch or tag " + ref
          + " is missing, expected " + expected.asLong());
    }
    long currentSnapshot = current.path("snapshot-id").asLong(-1);
    if (currentSnapshot != expected.asLong()) {
      throw IcebergCatalogException.commitFailed("Requirement failed: branch " + ref + " has changed: expected id "
          + expected.asLong() + " != " + currentSnapshot);
    }
  }

  /**
   * Apply the updates of a commit to the metadata of a table.
   *
   * @param base the metadata as it now is, which isn't modified.
   * @param updates the {@code updates} of the request; {@code null} for none.
   * @return the new metadata.
   * @throws IcebergCatalogException if an update can't be read or isn't supported.
   */
  static ObjectNode applyToTable(ObjectNode base, @Nullable JsonNode updates) {
    ObjectNode metadata = base.deepCopy();
    if (updates != null && updates.isArray()) {
      for (JsonNode update : updates) {
        applyTableUpdate(metadata, update);
      }
      updateSnapshotLog(metadata, updates);
    }
    // Never back in time: the next commit logs this value in metadata-log, which Iceberg also requires to be sorted,
    // and a snapshot is dated by the clock of its client.
    metadata.put("last-updated-ms", Math.max(lastUpdatedMillis(metadata), base.path("last-updated-ms").asLong(0)));
    return metadata;
  }

  /**
   * Rebuild the snapshot log once all the updates of a commit are applied, the way Iceberg's
   * {@code TableMetadata.Builder} does: a snapshot added and published on {@code main} by this commit but then
   * replaced by another one of it was never current to a reader, so it isn't logged; and once a snapshot is removed,
   * the log before its last entry is dropped, since keeping it would let a time-travel read between that entry and the
   * next land on an older snapshot instead of failing.
   */
  private static void updateSnapshotLog(ObjectNode metadata, JsonNode updates) {
    long current = metadata.path("current-snapshot-id").asLong(-1);
    Set<Long> added = new HashSet<>();
    Set<Long> intermediate = new HashSet<>();
    boolean removed = false;
    for (JsonNode update : updates) {
      switch (update.path("action").asString("")) {
        case "add-snapshot" -> added.add(update.path("snapshot").path("snapshot-id").asLong(-1));
        case "set-snapshot-ref" -> {
          long snapshotId = update.path("snapshot-id").asLong(-1);
          if ("main".equals(update.path("ref-name").asString("")) && added.contains(snapshotId)
              && snapshotId != current) {
            intermediate.add(snapshotId);
          }
        }
        case "remove-snapshots" -> removed = true;
        default -> {
        }
      }
    }
    if (intermediate.isEmpty() && !removed) {
      return;
    }
    Set<Long> snapshots = new HashSet<>();
    for (JsonNode snapshot : metadata.path("snapshots")) {
      snapshots.add(snapshot.path("snapshot-id").asLong(-1));
    }
    ArrayNode log = array(metadata, "snapshot-log");
    ArrayNode kept = IcebergJson.newArray();
    for (JsonNode entry : log) {
      long snapshotId = entry.path("snapshot-id").asLong(-1);
      if (snapshots.contains(snapshotId)) {
        if (!intermediate.contains(snapshotId)) {
          kept.add(entry);
        }
      } else if (removed) {
        kept.removeAll();
      }
    }
    metadata.set("snapshot-log", kept);
  }

  /**
   * The time of this commit, the way Iceberg's {@code TableMetadata.Builder} picks it: the timestamp of the snapshot
   * of this commit that was last added or had a ref moved to it, otherwise the time it is first asked for, which then
   * stays fixed for the rest of the commit.
   */
  private static long lastUpdatedMillis(ObjectNode metadata) {
    JsonNode time = metadata.get("__last-updated-ms");
    if (time != null && time.isIntegralNumber()) {
      return time.asLong();
    }
    long now = System.currentTimeMillis();
    metadata.put("__last-updated-ms", now);
    return now;
  }

  /**
   * Apply the updates of a commit to the metadata of a view.
   *
   * @param base the metadata as it now is, which isn't modified.
   * @param updates the {@code updates} of the request; {@code null} for none.
   * @return the new metadata.
   * @throws IcebergCatalogException if an update can't be read or isn't supported.
   */
  static ObjectNode applyToView(ObjectNode base, @Nullable JsonNode updates) {
    ObjectNode metadata = base.deepCopy();
    if (updates != null && updates.isArray()) {
      for (JsonNode update : updates) {
        applyViewUpdate(metadata, update);
      }
    }
    // Like ViewMetadata.Builder.build(): one history entry per commit, then the checks and the expiry that look at the
    // view as the whole commit leaves it.
    JsonNode historyEntry = metadata.get("__history-entry");
    if (historyEntry != null && historyEntry.isObject()) {
      array(metadata, "version-log").add(historyEntry);
    }
    JsonNode previous = base.has("current-version-id") && base.get("versions") instanceof ArrayNode baseVersions
        ? findById(baseVersions, "version-id", base.path("current-version-id").asInt())
        : null;
    if (previous != null && !"true".equalsIgnoreCase(
        metadata.path("properties").path(REPLACE_DROP_DIALECT_ALLOWED).asString("false"))) {
      checkNoDialectDropped(previous, findById(array(metadata, "versions"), "version-id",
          metadata.path("current-version-id").asInt()));
    }
    expireViewVersions(metadata);
    return metadata;
  }

  private static void checkNoDialectDropped(JsonNode previous, @Nullable JsonNode current) {
    Set<String> before = sqlDialects(previous);
    Set<String> after = current == null ? Set.of() : sqlDialects(current);
    if (!after.containsAll(before)) {
      throw IcebergCatalogException.badRequest("Cannot replace view due to loss of view dialects ("
          + REPLACE_DROP_DIALECT_ALLOWED + "=false):\nPrevious dialects: " + before + "\nNew dialects: " + after);
    }
  }

  private static Set<String> sqlDialects(JsonNode version) {
    Set<String> dialects = new TreeSet<>();
    for (JsonNode representation : version.path("representations")) {
      if ("sql".equals(representation.path("type").asString(""))) {
        dialects.add(representation.path("dialect").asString("").toLowerCase(Locale.ROOT));
      }
    }
    return dialects;
  }

  /**
   * Keep the newest {@code version.history.num-entries} versions of a view, like {@code ViewMetadata.Builder} does, but
   * never one this commit added or the current one. The history before an entry of an expired version is dropped as
   * well, for the same reason as the snapshot log's: a lookup by time would otherwise land on an older version.
   */
  private static void expireViewVersions(ObjectNode metadata) {
    int historySize;
    String property = metadata.path("properties").path(VERSION_HISTORY_SIZE).asString(null);
    try {
      historySize = property == null ? VERSION_HISTORY_SIZE_DEFAULT : Integer.parseInt(property.trim());
    } catch (NumberFormatException e) {
      throw IcebergCatalogException.badRequest("Invalid " + VERSION_HISTORY_SIZE + ": " + property);
    }
    if (historySize <= 0) {
      throw IcebergCatalogException.badRequest(VERSION_HISTORY_SIZE + " must be positive but was " + historySize);
    }
    int current = metadata.path("current-version-id").asInt();
    Set<Integer> mustKeep = new HashSet<>(ids(metadata, "__added-version-ids"));
    mustKeep.add(current);
    int numVersionsToKeep = Math.max(mustKeep.size(), historySize);
    ArrayNode versions = array(metadata, "versions");
    if (versions.size() <= numVersionsToKeep) {
      return;
    }

    List<Integer> newestFirst = new ArrayList<>();
    versions.forEach(version -> newestFirst.add(version.path("version-id").asInt()));
    newestFirst.sort(Comparator.reverseOrder());
    Set<Integer> retained = new HashSet<>(mustKeep);
    for (int versionId : newestFirst) {
      if (retained.size() >= numVersionsToKeep) {
        break;
      }
      retained.add(versionId);
    }

    ArrayNode keptVersions = IcebergJson.newArray();
    versions.forEach(version -> {
      if (retained.contains(version.path("version-id").asInt())) {
        keptVersions.add(version);
      }
    });
    metadata.set("versions", keptVersions);
    ArrayNode keptHistory = IcebergJson.newArray();
    for (JsonNode entry : array(metadata, "version-log")) {
      if (retained.contains(entry.path("version-id").asInt())) {
        keptHistory.add(entry);
      } else {
        keptHistory.removeAll();
      }
    }
    metadata.set("version-log", keptHistory);
  }

  private static void applyTableUpdate(ObjectNode metadata, JsonNode update) {
    String action = update.path("action").asString("");
    switch (action) {
      case "assign-uuid" -> metadata.put("table-uuid", required(update, "uuid").asString());
      case "upgrade-format-version" -> upgradeFormatVersion(metadata, update);
      case "add-schema" -> addSchema(metadata, update);
      case "set-current-schema" -> setCurrentSchema(metadata, update);
      case "add-spec" -> addSpec(metadata, update);
      case "set-default-spec" -> setDefaultId(metadata, update, "spec-id", "default-spec-id", "partition-specs");
      case "add-sort-order" -> addSortOrder(metadata, update);
      case "set-default-sort-order" ->
          setDefaultId(metadata, update, "sort-order-id", "default-sort-order-id", "sort-orders");
      case "add-snapshot" -> addSnapshot(metadata, update);
      case "remove-snapshots" -> removeSnapshots(metadata, update);
      case "set-snapshot-ref" -> setSnapshotRef(metadata, update);
      case "remove-snapshot-ref" -> removeSnapshotRef(metadata, update);
      case "set-location" -> metadata.put("location", required(update, "location").asString());
      case "set-properties" -> setProperties(metadata, update);
      case "remove-properties" -> removeProperties(metadata, update);
      case "set-statistics" -> setStatistics(metadata, update, "statistics");
      case "remove-statistics" -> removeStatistics(metadata, update, "statistics");
      case "set-partition-statistics", "add-partition-statistics" ->
          setStatistics(metadata, update, "partition-statistics");
      case "remove-partition-statistics" -> removeStatistics(metadata, update, "partition-statistics");
      case "remove-partition-specs" -> removeById(metadata, "partition-specs", "spec-id",
          ids(update, "spec-ids"), metadata.path("default-spec-id").asInt(0), "default partition spec");
      case "remove-schemas" -> removeById(metadata, "schemas", "schema-id",
          ids(update, "schema-ids"), metadata.path("current-schema-id").asInt(0), "current schema");
      case "enable-row-lineage" -> enableRowLineage(metadata);
      case "add-encryption-key" -> addEncryptionKey(metadata, update);
      case "remove-encryption-key" -> removeEncryptionKey(metadata, update);
      default -> throw IcebergCatalogException.badRequest("Unsupported table update: " + action);
    }
  }

  private static void applyViewUpdate(ObjectNode metadata, JsonNode update) {
    String action = update.path("action").asString("");
    switch (action) {
      case "assign-uuid" -> assignViewUuid(metadata, update);
      case "upgrade-format-version" -> metadata.put("format-version",
          Math.max(metadata.path("format-version").asInt(1), required(update, "format-version").asInt()));
      case "add-schema" -> registerSchema(metadata, update);
      case "add-view-version" -> addViewVersion(metadata, update);
      case "set-current-view-version" -> setCurrentViewVersion(metadata, update);
      case "set-location" -> metadata.put("location", required(update, "location").asString());
      case "set-properties" -> setProperties(metadata, update);
      case "remove-properties" -> removeProperties(metadata, update);
      default -> throw IcebergCatalogException.badRequest("Unsupported view update: " + action);
    }
  }

  /*
   * Table updates.
   */

  private static void upgradeFormatVersion(ObjectNode metadata, JsonNode update) {
    int requested = required(update, "format-version").asInt();
    int current = metadata.path("format-version").asInt(TableMetadataFactory.DEFAULT_FORMAT_VERSION);
    if (requested < current) {
      throw IcebergCatalogException.badRequest(
          "Cannot downgrade v" + current + " table to v" + requested);
    }
    if (requested > TableMetadataFactory.MAX_FORMAT_VERSION) {
      throw IcebergCatalogException.badRequest("Unsupported format version: v" + requested);
    }
    if (current < 2 && requested >= 2 && !metadata.has("last-sequence-number")) {
      metadata.put("last-sequence-number", 0);
    }
    if (requested >= TableMetadataFactory.ROW_LINEAGE_FORMAT_VERSION && !metadata.hasNonNull("next-row-id")) {
      // From v3 on, every row has an ID, and next-row-id is a required field: a v3 table without it can't be read.
      metadata.put("next-row-id", 0L);
    }
    metadata.put("format-version", requested);
  }

  /**
   * Register a schema and carry {@code last-column-id} forward. Like Iceberg's {@code reuseOrCreateNewSchemaId}, the
   * ID the client names is ignored: two replace transactions from the same base name the same new ID, and the second
   * must not overwrite the schema that the snapshots of the first already point at.
   */
  private static void addSchema(ObjectNode metadata, JsonNode update) {
    ObjectNode schema = registerSchema(metadata, update);
    metadata.put("last-column-id",
        Math.max(metadata.path("last-column-id").asInt(0), IcebergJson.maxFieldId(schema)));
  }

  /**
   * Register a schema the way {@link #addSchema} does, without {@code last-column-id}, which only a table has.
   */
  private static ObjectNode registerSchema(ObjectNode metadata, JsonNode update) {
    ObjectNode schema = objectField(update, "schema");
    IcebergMetadataValidator.requireSchema(schema, false);
    ArrayNode schemas = array(metadata, "schemas");
    JsonNode same = findSame(schemas, existing -> sameSchema(existing, schema));
    int schemaId = same != null ? same.path("schema-id").asInt() : nextId(schemas, "schema-id");
    if (same == null) {
      schema.put("schema-id", schemaId);
      schemas.add(schema);
    }
    metadata.put("__last-added-schema-id", schemaId);
    return schema;
  }

  private static void setCurrentSchema(ObjectNode metadata, JsonNode update) {
    int requested = required(update, "schema-id").asInt();
    int schemaId = requested == -1 ? lastAdded(metadata, "__last-added-schema-id", "schema") : requested;
    if (findById(array(metadata, "schemas"), "schema-id", schemaId) == null) {
      throw IcebergCatalogException.badRequest("Cannot set current schema to unknown schema: " + schemaId);
    }
    metadata.put("current-schema-id", schemaId);
  }

  private static void addSpec(ObjectNode metadata, JsonNode update) {
    ObjectNode spec = objectField(update, "spec");
    IcebergMetadataValidator.requirePartitionSpec(spec);
    ArrayNode specs = array(metadata, "partition-specs");
    // Field IDs don't take part, like PartitionSpec.compatibleWith: a client re-adding a spec may not know them.
    JsonNode same = findSame(specs, existing -> samePartitionFields(existing.path("fields"), spec.path("fields")));
    if (same != null) {
      metadata.put("__last-added-spec-id", same.path("spec-id").asInt());
      return;
    }
    int specId = nextId(specs, "spec-id");
    spec.put("spec-id", specId);
    // A field the client didn't assign an ID gets the next free one, like an unassigned field of a create request.
    TableMetadataFactory.assignPartitionFieldIds(spec.path("fields"), Math.max(metadata.path("last-partition-id")
        .asInt(TableMetadataFactory.PARTITION_FIELD_ID_START - 1) + 1, TableMetadataFactory.PARTITION_FIELD_ID_START));
    specs.add(spec);
    metadata.put("last-partition-id",
        Math.max(metadata.path("last-partition-id").asInt(TableMetadataFactory.PARTITION_FIELD_ID_START - 1),
            TableMetadataFactory.lastPartitionId(spec)));
    metadata.put("__last-added-spec-id", specId);
  }

  private static void addSortOrder(ObjectNode metadata, JsonNode update) {
    ObjectNode order = objectField(update, "sort-order");
    IcebergMetadataValidator.requireSortOrder(order);
    ArrayNode orders = array(metadata, "sort-orders");
    JsonNode same = findSame(orders, existing -> existing.path("fields").equals(order.path("fields")));
    int orderId;
    if (same != null) {
      orderId = same.path("order-id").asInt();
    } else {
      // Iceberg reserves 0 for the unsorted order, so a sorted one starts at 1.
      orderId = order.path("fields").isEmpty() ? 0 : Math.max(1, nextId(orders, "order-id"));
      order.put("order-id", orderId);
      orders.add(order);
    }
    metadata.put("__last-added-sort-order-id", orderId);
  }

  /**
   * Set the default partition spec or sort order, resolving the {@code -1} that a client sends to mean "the one this
   * commit just added".
   */
  private static void setDefaultId(ObjectNode metadata, JsonNode update, String field, String defaultField,
                                   String collection) {
    int requested = required(update, field).asInt();
    String kind = "partition-specs".equals(collection) ? "spec" : "sort order";
    int id = requested == -1 ? lastAdded(metadata, "__last-added-" + field, kind) : requested;
    String idField = "partition-specs".equals(collection) ? "spec-id" : "order-id";
    if (findById(array(metadata, collection), idField, id) == null) {
      throw IcebergCatalogException.badRequest("Cannot set default " + kind + " to unknown id: " + id);
    }
    metadata.put(defaultField, id);
  }

  /**
   * Add a snapshot, which is what an append, an overwrite or a delete of a client produces. It doesn't become the
   * current snapshot here: the {@code set-snapshot-ref} of the same commit moves {@code main} to it.
   */
  private static void addSnapshot(ObjectNode metadata, JsonNode update) {
    ObjectNode snapshot = objectField(update, "snapshot");
    IcebergMetadataValidator.requireSnapshot(snapshot);
    long snapshotId = snapshot.path("snapshot-id").asLong(-1);
    ArrayNode snapshots = array(metadata, "snapshots");
    for (JsonNode existing : snapshots) {
      if (existing.path("snapshot-id").asLong(-1) == snapshotId) {
        throw IcebergCatalogException.badRequest("Snapshot already exists for id: " + snapshotId);
      }
    }
    int formatVersion = metadata.path("format-version").asInt(TableMetadataFactory.DEFAULT_FORMAT_VERSION);
    if (formatVersion > 1) {
      // assert-ref-snapshot-id only guards the ref being moved, so two writers that start from the same base and
      // commit to different branches both pass the requirements; this is what tells the second one it is stale.
      long sequenceNumber = snapshot.path("sequence-number").asLong(0);
      long lastSequenceNumber = metadata.path("last-sequence-number").asLong(0);
      if (sequenceNumber <= lastSequenceNumber && snapshot.hasNonNull("parent-snapshot-id")) {
        throw IcebergCatalogException.commitFailed("Cannot add snapshot with sequence number " + sequenceNumber
            + " older than last sequence number " + lastSequenceNumber);
      }
      metadata.put("last-sequence-number", Math.max(lastSequenceNumber, sequenceNumber));
    }
    if (formatVersion >= TableMetadataFactory.ROW_LINEAGE_FORMAT_VERSION) {
      advanceRowId(metadata, snapshot);
    }
    snapshots.add(snapshot);
    array(metadata, "__added-snapshot-ids").add(snapshotId);
    if (snapshot.path("timestamp-ms").isIntegralNumber()) {
      metadata.put("__last-updated-ms", snapshot.path("timestamp-ms").asLong());
    }
  }

  /**
   * Move {@code next-row-id} past the rows that a snapshot added, which is what hands the next snapshot a range of row
   * IDs of its own.
   *
   * <p>The client takes the first row ID of the snapshot it builds from the {@code next-row-id} of the table it read,
   * and the catalog is what makes that count go up. A snapshot that starts below it was built on a stale table, and
   * accepting it would hand two snapshots the same range — which is exactly what row lineage exists to prevent.
   */
  private static void advanceRowId(ObjectNode metadata, ObjectNode snapshot) {
    if (!snapshot.hasNonNull("first-row-id")) {
      throw IcebergCatalogException.badRequest("Cannot add a snapshot: first-row-id is null");
    }
    long nextRowId = metadata.path("next-row-id").asLong(0);
    long firstRowId = snapshot.path("first-row-id").asLong();
    if (firstRowId < nextRowId) {
      throw IcebergCatalogException.commitFailed("Cannot add a snapshot, first-row-id is behind table next-row-id: "
          + firstRowId + " < " + nextRowId);
    }
    metadata.put("next-row-id", nextRowId + snapshot.path("added-rows").asLong(0));
  }

  private static void removeSnapshots(ObjectNode metadata, JsonNode update) {
    Set<Long> removed = new HashSet<>();
    for (JsonNode id : update.path("snapshot-ids")) {
      removed.add(id.asLong());
    }
    if (removed.isEmpty()) {
      return;
    }
    ArrayNode snapshots = array(metadata, "snapshots");
    for (int i = snapshots.size() - 1; i >= 0; i--) {
      if (removed.contains(snapshots.get(i).path("snapshot-id").asLong(-1))) {
        snapshots.remove(i);
      }
    }
    // A ref that points at a snapshot that is gone would leave the table unreadable, and so would a log entry.
    ObjectNode refs = object(metadata, "refs");
    List<String> danglingRefs = new ArrayList<>();
    for (Map.Entry<String, JsonNode> ref : refs.properties()) {
      if (removed.contains(ref.getValue().path("snapshot-id").asLong(-1))) {
        danglingRefs.add(ref.getKey());
      }
    }
    danglingRefs.forEach(refs::remove);
    // The snapshot log is rebuilt once the whole commit is applied, see updateSnapshotLog().
    // Expiring a snapshot deletes its puffin files as unreferenced, so statistics left behind would point at nothing.
    for (String collection : List.of("statistics", "partition-statistics")) {
      ArrayNode collected = array(metadata, collection);
      for (int i = collected.size() - 1; i >= 0; i--) {
        if (removed.contains(collected.get(i).path("snapshot-id").asLong(-1))) {
          collected.remove(i);
        }
      }
    }
    if (removed.contains(metadata.path("current-snapshot-id").asLong(-1))) {
      metadata.put("current-snapshot-id", -1L);
    }
  }

  /**
   * Move a branch or a tag. Moving {@code main} is what publishes a snapshot: it becomes the current snapshot of the
   * table, and the move is recorded in the snapshot log, which is what a time-travel read by timestamp walks.
   */
  private static void setSnapshotRef(ObjectNode metadata, JsonNode update) {
    String name = required(update, "ref-name").asString();
    long snapshotId = required(update, "snapshot-id").asLong();
    JsonNode snapshot = findSnapshot(metadata, snapshotId);
    if (snapshot == null) {
      throw IcebergCatalogException.badRequest(
          "Cannot set " + name + " to unknown snapshot: " + snapshotId);
    }
    String type = update.path("type").asString("branch");
    if ("main".equals(name) && !"branch".equals(type)) {
      throw IcebergCatalogException.badRequest("Cannot set main to a tag, it must be a branch");
    }
    ObjectNode ref = IcebergJson.newObject();
    ref.put("snapshot-id", snapshotId);
    ref.put("type", type);
    copyIfPresent(update, ref, "min-snapshots-to-keep");
    copyIfPresent(update, ref, "max-snapshot-age-ms");
    copyIfPresent(update, ref, "max-ref-age-ms");
    IcebergMetadataValidator.requireSnapshotRef(ref);
    object(metadata, "refs").set(name, ref);

    if (addedInThisCommit(metadata, snapshotId) && snapshot.path("timestamp-ms").isIntegralNumber()) {
      metadata.put("__last-updated-ms", snapshot.path("timestamp-ms").asLong());
    }
    if ("main".equals(name)) {
      long previous = metadata.path("current-snapshot-id").asLong(-1);
      metadata.put("current-snapshot-id", snapshotId);
      if (previous != snapshotId) {
        // A rollback to an existing snapshot is logged at the time of the commit, not of the snapshot: Iceberg refuses
        // to load a log that goes back in time, and a time-travel read would land on the snapshot rolled back from.
        ObjectNode entry = IcebergJson.newObject();
        entry.put("timestamp-ms", lastUpdatedMillis(metadata));
        entry.put("snapshot-id", snapshotId);
        array(metadata, "snapshot-log").add(entry);
      }
    }
  }

  private static boolean addedInThisCommit(ObjectNode metadata, long snapshotId) {
    for (JsonNode id : metadata.path("__added-snapshot-ids")) {
      if (id.asLong() == snapshotId) {
        return true;
      }
    }
    return false;
  }

  private static void removeSnapshotRef(ObjectNode metadata, JsonNode update) {
    String name = required(update, "ref-name").asString();
    object(metadata, "refs").remove(name);
    if ("main".equals(name)) {
      metadata.put("current-snapshot-id", -1L);
    }
  }

  private static void setProperties(ObjectNode metadata, JsonNode update) {
    ObjectNode properties = object(metadata, "properties");
    JsonNode updates = update.path("updates");
    if (!updates.isObject()) {
      throw IcebergCatalogException.badRequest("Invalid set-properties update: updates is required.");
    }
    for (Map.Entry<String, JsonNode> property : updates.properties()) {
      properties.put(property.getKey(), property.getValue().asString());
    }
  }

  private static void removeProperties(ObjectNode metadata, JsonNode update) {
    ObjectNode properties = object(metadata, "properties");
    for (JsonNode name : update.path("removals")) {
      properties.remove(name.asString());
    }
  }

  private static void setStatistics(ObjectNode metadata, JsonNode update, String field) {
    JsonNode value = update.get(field);
    if (value == null || !value.isObject()) {
      throw IcebergCatalogException.badRequest("Invalid statistics update: " + field + " is required.");
    }
    ObjectNode statistics = (ObjectNode) value.deepCopy();
    if (!statistics.has("snapshot-id")) {
      // The older shape of the update carries the snapshot ID beside the statistics; the metadata only has it inside.
      copyIfPresent(update, statistics, "snapshot-id");
    }
    if ("statistics".equals(field)) {
      IcebergMetadataValidator.requireStatistics(statistics);
    } else {
      IcebergMetadataValidator.requirePartitionStatistics(statistics);
    }
    long snapshotId = statistics.path("snapshot-id").asLong();
    ArrayNode collected = array(metadata, field);
    for (int i = collected.size() - 1; i >= 0; i--) {
      if (collected.get(i).path("snapshot-id").asLong(-1) == snapshotId) {
        collected.remove(i);
      }
    }
    collected.add(statistics);
  }

  private static void removeStatistics(ObjectNode metadata, JsonNode update, String collection) {
    long snapshotId = required(update, "snapshot-id").asLong();
    ArrayNode collected = array(metadata, collection);
    for (int i = collected.size() - 1; i >= 0; i--) {
      if (collected.get(i).path("snapshot-id").asLong(-1) == snapshotId) {
        collected.remove(i);
      }
    }
  }

  /**
   * Remove the schemas or the partition specs of a set of IDs, refusing to remove the one that the table currently
   * uses: a table without its current schema can't be read.
   */
  private static void removeById(ObjectNode metadata, String collection, String idField, Set<Integer> ids,
                                 int inUse, String what) {
    if (ids.isEmpty()) {
      return;
    }
    if (ids.contains(inUse)) {
      throw IcebergCatalogException.badRequest("Cannot remove the " + what + ": " + inUse);
    }
    ArrayNode collected = array(metadata, collection);
    for (int i = collected.size() - 1; i >= 0; i--) {
      if (ids.contains(collected.get(i).path(idField).asInt(-1))) {
        collected.remove(i);
      }
    }
  }

  private static void enableRowLineage(ObjectNode metadata) {
    if (metadata.path("format-version").asInt(TableMetadataFactory.DEFAULT_FORMAT_VERSION) < 3) {
      throw IcebergCatalogException.badRequest("Cannot enable row lineage for a table below v3.");
    }
    metadata.put("row-lineage", true);
    if (!metadata.hasNonNull("next-row-id")) {
      metadata.put("next-row-id", 0L);
    }
  }

  private static void addEncryptionKey(ObjectNode metadata, JsonNode update) {
    ObjectNode key = objectField(update, "encryption-key");
    IcebergMetadataValidator.requireEncryptionKey(key);
    String keyId = key.path("key-id").asString("");
    ArrayNode keys = array(metadata, "encryption-keys");
    for (JsonNode existing : keys) {
      if (keyId.equals(existing.path("key-id").asString(""))) {
        return;
      }
    }
    keys.add(key);
  }

  private static void removeEncryptionKey(ObjectNode metadata, JsonNode update) {
    String keyId = required(update, "key-id").asString();
    ArrayNode keys = array(metadata, "encryption-keys");
    for (int i = keys.size() - 1; i >= 0; i--) {
      if (keyId.equals(keys.get(i).path("key-id").asString(""))) {
        keys.remove(i);
      }
    }
  }

  /*
   * View updates.
   */

  /**
   * Add a version to a view, which is what creating or replacing one does.
   *
   * <p>The version ID the client asks for is a proposal rather than a decision, the same way the schema ID of a table
   * is. A client builds the version it wants from the view it read, so two clients that replace the same view both ask
   * for the same next ID; the one that commits second must be given the ID after it instead, or its version would
   * overwrite the other's and the history of the view would lose a version. A version identical to one the view already
   * has is that version, and keeps its ID: replacing a view with what it already says changes nothing.
   *
   * <p>{@code schema-id} of {@code -1} means "the schema this commit added", like the {@code -1} of a table's
   * {@code set-current-schema}, and is resolved here: it can only be resolved while the updates of the commit are being
   * applied, and a version that kept it would leave the view unreadable.
   */
  private static void addViewVersion(ObjectNode metadata, JsonNode update) {
    ObjectNode version = objectField(update, "view-version");
    IcebergMetadataValidator.requireViewVersion(version);
    IcebergMetadataValidator.requireViewSchemaId(version);
    ArrayNode versions = array(metadata, "versions");
    if (version.path("schema-id").asInt(0) == -1) {
      version.put("schema-id", lastAdded(metadata, "__last-added-schema-id", "schema"));
    }
    int schemaId = version.path("schema-id").asInt(0);
    if (findById(array(metadata, "schemas"), "schema-id", schemaId) == null) {
      throw IcebergCatalogException.badRequest("Cannot add version with unknown schema: " + schemaId);
    }
    checkOneQueryPerDialect(version);

    Integer same = sameVersionId(versions, version);
    int versionId = same != null ? same : nextVersionId(versions, version.path("version-id").asInt(1));
    version.put("version-id", versionId);
    if (!version.hasNonNull("timestamp-ms")) {
      version.put("timestamp-ms", System.currentTimeMillis());
    }
    if (findById(versions, "version-id", versionId) == null) {
      versions.add(version);
      array(metadata, "__added-version-ids").add(versionId);
    }
    metadata.put("__last-added-version-id", versionId);
  }

  /**
   * The ID of the version of the view that says the same as this one, which is then the version being added.
   *
   * @return the ID; {@code null} if the view has no such version.
   */
  @Nullable
  private static Integer sameVersionId(ArrayNode versions, ObjectNode version) {
    for (JsonNode existing : versions) {
      if (sameVersion(existing, version)) {
        return existing.path("version-id").asInt();
      }
    }
    return null;
  }

  /**
   * Whether two versions of a view would behave the same: the same query in the same dialects, resolved against the
   * same schema, and the same catalog and namespace that an unqualified name in the query is read in. The ID and the
   * timestamp are not part of it, nor is the summary, which carries who made the change and when.
   */
  private static boolean sameVersion(JsonNode one, JsonNode two) {
    return one.path("schema-id").asInt(0) == two.path("schema-id").asInt(0)
        && one.path("default-catalog").asString("").equals(two.path("default-catalog").asString(""))
        && one.path("default-namespace").equals(two.path("default-namespace"))
        && one.path("representations").equals(two.path("representations"));
  }

  /**
   * The ID to give a new version of a view: the one the client asked for, moved past every version the view already
   * has, so that a commit that raced another doesn't overwrite what that one added.
   */
  private static int nextVersionId(ArrayNode versions, int requested) {
    int versionId = requested;
    for (JsonNode existing : versions) {
      int existingId = existing.path("version-id").asInt(0);
      if (existingId >= versionId) {
        versionId = existingId + 1;
      }
    }
    return versionId;
  }

  /**
   * Check that a version of a view holds at most one query per SQL dialect, which is what makes a dialect resolvable:
   * a view with two Trino queries has no answer to "what is this view in Trino".
   */
  static void checkOneQueryPerDialect(ObjectNode version) {
    Set<String> dialects = new HashSet<>();
    for (JsonNode representation : version.path("representations")) {
      if (!"sql".equals(representation.path("type").asString(""))) {
        continue;
      }
      String dialect = representation.path("dialect").asString("").toLowerCase(Locale.ROOT);
      if (!dialects.add(dialect)) {
        throw IcebergCatalogException.badRequest(
            "Invalid view version: Cannot add multiple queries for dialect " + dialect);
      }
    }
  }

  private static void setCurrentViewVersion(ObjectNode metadata, JsonNode update) {
    int requested = required(update, "view-version-id").asInt();
    int versionId = requested == -1 ? lastAdded(metadata, "__last-added-version-id", "view version") : requested;
    JsonNode version = findById(array(metadata, "versions"), "version-id", versionId);
    if (version == null) {
      throw IcebergCatalogException.badRequest("Cannot set current version to unknown version: " + versionId);
    }
    if (metadata.has("current-version-id") && metadata.path("current-version-id").asInt() == versionId) {
      return;
    }
    metadata.put("current-version-id", versionId);
    // Re-activating an older version happens now, not when that version was made: a lookup of the history by time
    // would otherwise find it current over a stretch in which another one was.
    boolean added = ids(metadata, "__added-version-ids").contains(versionId);
    ObjectNode entry = IcebergJson.newObject();
    entry.put("timestamp-ms", added ? version.path("timestamp-ms").asLong(System.currentTimeMillis())
        : System.currentTimeMillis());
    entry.put("version-id", versionId);
    metadata.set("__history-entry", entry);
  }

  private static void assignViewUuid(ObjectNode metadata, JsonNode update) {
    String uuid = required(update, "uuid").asString();
    String current = metadata.path("view-uuid").asString(null);
    if (current != null && !current.equals(uuid)) {
      throw IcebergCatalogException.badRequest("Cannot reassign uuid");
    }
    metadata.put("view-uuid", uuid);
  }

  /*
   * The tree helpers. The "__*" fields are LocalS3's own, and removed before the metadata is written, see
   * stripInternalFields(): a commit may say "the schema I just added" with -1, and whether a snapshot is new to the
   * table decides the time its publication is logged at, which are only known while the updates of that commit are
   * being applied.
   */

  /**
   * Remove the fields that only the updates of a commit use, so that they never reach a metadata file or a client.
   *
   * @param metadata the metadata, which this modifies.
   * @return the metadata.
   */
  static ObjectNode stripInternalFields(ObjectNode metadata) {
    List<String> internal = new ArrayList<>();
    for (Map.Entry<String, JsonNode> field : metadata.properties()) {
      if (field.getKey().startsWith("__")) {
        internal.add(field.getKey());
      }
    }
    internal.forEach(metadata::remove);
    return metadata;
  }

  private static int lastAdded(ObjectNode metadata, String field, String what) {
    JsonNode id = metadata.get(field);
    if (id == null || !id.isIntegralNumber()) {
      throw IcebergCatalogException.badRequest("Cannot set the last added " + what + ": none was added.");
    }
    return id.asInt();
  }

  private static JsonNode required(JsonNode update, String field) {
    JsonNode value = update.get(field);
    if (value == null || value.isNull()) {
      throw IcebergCatalogException.badRequest(
          "Invalid " + update.path("action").asString("update") + ": " + field + " is required.");
    }
    return value;
  }

  private static ObjectNode objectField(JsonNode update, String field) {
    JsonNode value = required(update, field);
    if (!value.isObject()) {
      throw IcebergCatalogException.badRequest(
          "Invalid " + update.path("action").asString("update") + ": " + field + " must be an object.");
    }
    return (ObjectNode) value.deepCopy();
  }

  private static Set<Integer> ids(JsonNode update, String field) {
    Set<Integer> ids = new HashSet<>();
    for (JsonNode id : update.path(field)) {
      ids.add(id.asInt());
    }
    return ids;
  }

  private static ArrayNode array(ObjectNode metadata, String field) {
    JsonNode node = metadata.get(field);
    if (node instanceof ArrayNode array) {
      return array;
    }
    return metadata.putArray(field);
  }

  private static ObjectNode object(ObjectNode metadata, String field) {
    JsonNode node = metadata.get(field);
    if (node instanceof ObjectNode object) {
      return object;
    }
    return metadata.putObject(field);
  }

  @Nullable
  private static JsonNode findById(ArrayNode collection, String idField, int id) {
    for (JsonNode element : collection) {
      if (element.path(idField).asInt(-1) == id) {
        return element;
      }
    }
    return null;
  }

  @Nullable
  private static JsonNode findSnapshot(ObjectNode metadata, long snapshotId) {
    for (JsonNode snapshot : metadata.path("snapshots")) {
      if (snapshot.path("snapshot-id").asLong(-1) == snapshotId) {
        return snapshot;
      }
    }
    return null;
  }

  @Nullable
  private static JsonNode findSame(ArrayNode collection, Predicate<JsonNode> same) {
    for (JsonNode element : collection) {
      if (same.test(element)) {
        return element;
      }
    }
    return null;
  }

  /** Like {@code Schema.sameSchema}: the same fields and the same identifier fields, whatever the schema ID. */
  private static boolean sameSchema(JsonNode existing, JsonNode schema) {
    return existing.path("fields").equals(schema.path("fields"))
        && ids(existing, "identifier-field-ids").equals(ids(schema, "identifier-field-ids"));
  }

  private static boolean samePartitionFields(JsonNode existing, JsonNode fields) {
    if (existing.size() != fields.size()) {
      return false;
    }
    for (int i = 0; i < fields.size(); i++) {
      JsonNode a = existing.get(i);
      JsonNode b = fields.get(i);
      if (!a.path("source-id").equals(b.path("source-id")) || !a.path("transform").equals(b.path("transform"))
          || !a.path("name").equals(b.path("name"))) {
        return false;
      }
    }
    return true;
  }

  private static int nextId(ArrayNode collection, String idField) {
    int max = -1;
    for (JsonNode element : collection) {
      max = Math.max(max, element.path(idField).asInt(-1));
    }
    return max + 1;
  }

  private static void copyIfPresent(JsonNode from, ObjectNode to, String field) {
    JsonNode value = from.get(field);
    if (value != null && !value.isNull()) {
      to.set(field, value.deepCopy());
    }
  }

}
