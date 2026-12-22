package com.robothy.s3.core.iceberg;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BooleanSupplier;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The Iceberg REST catalog of a LocalS3 service: the namespaces and the tables, and the commits that move a table from
 * one metadata file to the next.
 *
 * <p>A table is a {@code metadata.json} in the object store ({@linkplain IcebergMetadataFiles}) and a pointer to it in
 * {@linkplain IcebergCatalogStore}; a commit writes a new file and then moves the pointer with a compare-and-set, so of
 * two writers that started from the same file exactly one wins and the other's client retries.
 *
 * <p>Documents are JSON trees rather than classes of the Iceberg model, see {@linkplain IcebergJson}, which keeps LocalS3
 * free of a dependency on Iceberg and carries through the fields a newer client sends. The class is HTTP-free, so it can
 * be tested directly.
 */
public final class IcebergCatalogService {

  /**
   * The property that names where a namespace keeps its tables, which a table created in it inherits.
   */
  static final String LOCATION_PROPERTY = "location";

  /**
   * The property with which a table or a view keeps its metadata files somewhere else than under its own location.
   */
  private static final String METADATA_LOCATION_PROPERTY = "write.metadata.path";

  /**
   * The number of superseded metadata files that a table records when it doesn't configure
   * {@code write.metadata.previous-versions-max}, which is the default of Iceberg.
   */
  private static final int DEFAULT_PREVIOUS_VERSIONS_MAX = 100;

  private static final Logger log = LoggerFactory.getLogger(IcebergCatalogService.class);

  private final IcebergCatalogStore store;

  private final IcebergMetadataFiles files;

  /**
   * The warehouse location, without a trailing {@code /}, e.g. {@code s3://warehouse}.
   */
  private final String warehouse;

  /**
   * Whether the location of a table that is created without one of its own carries a random suffix.
   */
  private final boolean uniqueTableLocation;

  /**
   * Whether a purge leaves alone a table whose location is outside the warehouse.
   */
  private final boolean purgeOnlyUnderWarehouse;

  /**
   * Create the catalog with locations derived from the names of the tables.
   *
   * @param store the namespaces and the table pointers.
   * @param files the metadata files, which are objects of the service.
   * @param warehouse the warehouse location, e.g. {@code s3://warehouse/}.
   */
  public IcebergCatalogService(IcebergCatalogStore store, IcebergMetadataFiles files, String warehouse) {
    this(store, files, warehouse, false);
  }

  /**
   * Create the catalog.
   *
   * @param store the namespaces and the table pointers.
   * @param files the metadata files, which are objects of the service.
   * @param warehouse the warehouse location, e.g. {@code s3://warehouse/}.
   * @param uniqueTableLocation whether the location of a table that is created without one of its own ends in a random
   *     suffix, which is the {@code unique-table-location} of the Iceberg catalogs: it keeps a table that is created
   *     under the name of a dropped one from landing among the files of that one.
   */
  public IcebergCatalogService(IcebergCatalogStore store, IcebergMetadataFiles files, String warehouse,
                               boolean uniqueTableLocation) {
    this(store, files, warehouse, uniqueTableLocation, false);
  }

  /**
   * Create the catalog.
   *
   * @param store the namespaces and the table pointers.
   * @param files the metadata files, which are objects of the service.
   * @param warehouse the warehouse location, e.g. {@code s3://warehouse/}.
   * @param uniqueTableLocation whether the location of a table that is created without one of its own ends in a random
   *     suffix.
   * @param purgeOnlyUnderWarehouse whether a purge skips a table whose location is outside the warehouse, which a
   *     catalog that owns its warehouse but accepts any {@code location} needs, so that dropping a table can't delete
   *     what other buckets hold.
   */
  public IcebergCatalogService(IcebergCatalogStore store, IcebergMetadataFiles files, String warehouse,
                               boolean uniqueTableLocation, boolean purgeOnlyUnderWarehouse) {
    this.store = Objects.requireNonNull(store, "store");
    this.files = Objects.requireNonNull(files, "files");
    this.warehouse = IcebergJson.stripTrailingSlash(Objects.requireNonNull(warehouse, "warehouse"));
    this.uniqueTableLocation = uniqueTableLocation;
    this.purgeOnlyUnderWarehouse = purgeOnlyUnderWarehouse;
  }

  /**
   * The warehouse location of the catalog.
   *
   * @return the location, without a trailing {@code /}.
   */
  public String warehouse() {
    return warehouse;
  }

  /*
   * Namespaces.
   */

  /**
   * The namespaces directly under a parent.
   *
   * @param parent the levels of the parent; empty for the top-level namespaces.
   * @return a {@code ListNamespacesResponse}.
   * @throws IcebergCatalogException if the parent neither exists nor is the parent of a namespace.
   */
  public ObjectNode listNamespaces(List<String> parent) {
    List<List<String>> children = store.listNamespaces(parent);
    // A parent that was never created but holds a namespace is listed like InMemoryCatalog of Iceberg does, so that
    // what was created under it can be found, see {@code docs/data-tools.md#limits}.
    if (children.isEmpty()) {
      requireNamespace(parent);
    }
    ArrayNode namespaces = IcebergJson.newArray();
    for (List<String> child : children) {
      ArrayNode levels = IcebergJson.newArray();
      child.forEach(levels::add);
      namespaces.add(levels);
    }
    ObjectNode response = IcebergJson.newObject();
    response.set("namespaces", namespaces);
    return response;
  }

  /**
   * Create a namespace.
   *
   * @param request a {@code CreateNamespaceRequest}: its {@code namespace} and its {@code properties}.
   * @return a {@code CreateNamespaceResponse}.
   * @throws IcebergCatalogException if the namespace already exists.
   */
  public ObjectNode createNamespace(ObjectNode request) {
    List<String> levels = levels(request.get("namespace"));
    if (levels.isEmpty()) {
      throw IcebergCatalogException.badRequest("Cannot create the empty namespace.");
    }
    Map<String, String> properties = IcebergJson.toStringMap(request.get("properties"));
    if (!store.putNamespaceIfAbsent(new IcebergNamespaceRecord(levels, properties))) {
      throw IcebergCatalogException.namespaceExists(levels);
    }
    return namespaceResponse(new IcebergNamespaceRecord(levels, properties));
  }

  /**
   * Load a namespace.
   *
   * @param namespace the levels of the namespace.
   * @return a {@code GetNamespaceResponse}.
   * @throws IcebergCatalogException if the namespace doesn't exist.
   */
  public ObjectNode loadNamespace(List<String> namespace) {
    return namespaceResponse(requireNamespace(namespace));
  }

  /**
   * Whether a namespace exists.
   *
   * @param namespace the levels of the namespace.
   * @return {@code true} if it exists.
   */
  public boolean namespaceExists(List<String> namespace) {
    return !namespace.isEmpty() && store.getNamespace(IcebergIdentifier.namespaceKey(namespace)) != null;
  }

  /**
   * Close the catalog if it holds neither a namespace nor a table, after which nothing can be created in it; deleting
   * a table bucket does this to its catalog.
   *
   * @return {@code true} if it is closed; {@code false} if it isn't empty.
   */
  public boolean closeIfEmpty() {
    return store.closeIfEmpty();
  }

  /**
   * Drop a namespace, which must hold neither a table nor another namespace.
   *
   * @param namespace the levels of the namespace.
   * @throws IcebergCatalogException if it doesn't exist, or isn't empty.
   */
  public void dropNamespace(List<String> namespace) {
    requireNamespace(namespace);
    store.removeEmptyNamespace(namespace);
  }

  /**
   * Set and remove the properties of a namespace.
   *
   * @param namespace the levels of the namespace.
   * @param request an {@code UpdateNamespacePropertiesRequest}: its {@code removals} and its {@code updates}.
   * @return an {@code UpdateNamespacePropertiesResponse}, naming what was removed, updated and missing.
   * @throws IcebergCatalogException if the namespace doesn't exist, or a property is both removed and set.
   */
  public ObjectNode updateNamespaceProperties(List<String> namespace, ObjectNode request) {
    Set<String> conflicting = new TreeSet<>();
    Map<String, String> updates = IcebergJson.toStringMap(request.get("updates"));
    for (JsonNode removal : request.path("removals")) {
      if (updates.containsKey(removal.asString())) {
        conflicting.add(removal.asString());
      }
    }
    if (!conflicting.isEmpty()) {
      throw new IcebergCatalogException(422, "UnprocessableEntityException",
          "Invalid namespace update, cannot simultaneously set and remove keys: " + conflicting);
    }
    ArrayNode removed;
    ArrayNode missing;
    ArrayNode updated;
    while (true) {
      IcebergNamespaceRecord record = requireNamespace(namespace);
      Map<String, String> properties = new LinkedHashMap<>(record.properties());
      removed = IcebergJson.newArray();
      missing = IcebergJson.newArray();
      updated = IcebergJson.newArray();

      for (JsonNode removal : request.path("removals")) {
        String name = removal.asString();
        if (properties.remove(name) != null) {
          removed.add(name);
        } else {
          missing.add(name);
        }
      }
      for (Map.Entry<String, String> update : updates.entrySet()) {
        properties.put(update.getKey(), update.getValue());
        updated.add(update.getKey());
      }
      // Applied to the record read, so a concurrent update makes this one start over on top of it rather than lose it.
      if (store.replaceNamespace(record, record.withProperties(properties))) {
        break;
      }
    }

    ObjectNode response = IcebergJson.newObject();
    response.set("removed", removed);
    response.set("updated", updated);
    response.set("missing", missing);
    return response;
  }

  /*
   * Tables.
   */

  /**
   * The tables, or the views, of a namespace.
   *
   * @param namespace the levels of the namespace.
   * @param views whether to list the views rather than the tables.
   * @return a {@code ListTablesResponse}.
   * @throws IcebergCatalogException if the namespace doesn't exist.
   */
  public ObjectNode listTables(List<String> namespace, boolean views) {
    requireNamespace(namespace);
    ArrayNode identifiers = IcebergJson.newArray();
    for (IcebergTableRecord record : store.listTables(namespace, views)) {
      identifiers.add(identifierNode(record.identifier()));
    }
    ObjectNode response = IcebergJson.newObject();
    response.set("identifiers", identifiers);
    return response;
  }

  /**
   * Create a table.
   *
   * <p>A request with {@code stage-create} doesn't create anything: the table is built and answered, but neither its
   * metadata file nor its pointer is written, and the transaction of the client later commits it with an
   * {@code assert-create} requirement. That is how {@code CREATE TABLE ... AS SELECT} works — the table appears only
   * once the data has been written.
   *
   * @param namespace the levels of the namespace.
   * @param request a {@code CreateTableRequest}.
   * @return a {@code LoadTableResult}, whose {@code metadata-location} is absent for a staged create.
   * @throws IcebergCatalogException if the namespace doesn't exist, or the table does.
   */
  public ObjectNode createTable(List<String> namespace, ObjectNode request) {
    IcebergNamespaceRecord namespaceRecord = requireNamespace(namespace);
    String name = requireName(request);
    IcebergIdentifier identifier = IcebergIdentifier.of(namespace, name);
    requireNameFree(identifier, false);

    String location = requestedLocation(request);
    if (location == null || location.isBlank()) {
      location = TableMetadataFactory.defaultLocation(warehouse,
          namespaceRecord.properties().get(LOCATION_PROPERTY), namespace, name, uniqueTableLocation);
    }
    location = IcebergJson.stripTrailingSlash(location);
    ObjectNode metadata = TableMetadataFactory.createTableMetadata(location, request);

    if (request.path("stage-create").asBoolean(false)) {
      return loadTableResult(null, metadata);
    }

    String metadataLocation = writeMetadata(location, 0, metadata);
    IcebergTableRecord record = new IcebergTableRecord(namespace, name, false, metadataLocation, null, 0,
        location);
    if (!movedOrDiscarded(identifier, metadataLocation, () -> store.putTableIfAbsent(record))) {
      throw nameTaken(identifier, false);
    }
    return loadTableResult(metadataLocation, metadata);
  }

  /**
   * Register a table, or a view, that already has a metadata file, e.g. one written by another catalog or one left
   * behind by a table that was dropped without purging it.
   *
   * <p>{@code overwrite} applies only to a table: see {@code docs/data-tools.md#commits-and-conflicts}.
   *
   * @param namespace the levels of the namespace.
   * @param request a {@code RegisterTableRequest}: its {@code name}, its {@code metadata-location} and its
   *     {@code overwrite}.
   * @param views whether to register a view rather than a table.
   * @return a {@code LoadTableResult}, or a {@code LoadViewResult}.
   * @throws IcebergCatalogException if the namespace doesn't exist, the name is taken, or the metadata can't be read.
   */
  public ObjectNode registerTable(List<String> namespace, ObjectNode request, boolean views) {
    requireNamespace(namespace);
    String name = requireName(request);
    IcebergIdentifier identifier = IcebergIdentifier.of(namespace, name);
    boolean overwrite = !views && request.path("overwrite").asBoolean(false);
    if (!overwrite) {
      requireNameFree(identifier, views);
    }
    String metadataLocation = request.path("metadata-location").asString(null);
    if (metadataLocation == null || metadataLocation.isBlank()) {
      throw IcebergCatalogException.badRequest("Invalid register request: metadata-location is required.");
    }
    ObjectNode metadata = IcebergJson.read(files.read(metadataLocation));
    int version = versionOf(metadataLocation);
    while (true) {
      IcebergTableRecord existing = overwrite ? store.getTable(identifier) : null;
      if (existing == null) {
        if (store.putTableIfAbsent(new IcebergTableRecord(namespace, name, views, metadataLocation, null, version,
            locationOf(metadata)))) {
          break;
        }
        if (!overwrite) {
          throw nameTaken(identifier, views);
        }
      } else if (existing.view()) {
        throw nameTaken(identifier, false);
      } else if (store.replaceTable(existing, new IcebergTableRecord(namespace, name, false, metadataLocation,
          existing.metadataLocation(), version, locationOf(metadata)))) {
        break;
      }
      // Another request created, committed to or dropped the table in between: overwrite what is there now.
    }
    return views ? loadViewResult(metadataLocation, metadata) : loadTableResult(metadataLocation, metadata);
  }

  /**
   * Load a table, or a view.
   *
   * @param identifier the identifier.
   * @param views whether to load a view rather than a table.
   * @return a {@code LoadTableResult}, or a {@code LoadViewResult}.
   * @throws IcebergCatalogException if it doesn't exist.
   */
  public ObjectNode loadTable(IcebergIdentifier identifier, boolean views) {
    IcebergTableRecord record = requireTable(identifier, views);
    ObjectNode metadata = IcebergJson.read(files.read(record.metadataLocation()));
    return views ? loadViewResult(record.metadataLocation(), metadata)
        : loadTableResult(record.metadataLocation(), metadata);
  }

  /**
   * Whether a table, or a view, exists.
   *
   * @param identifier the identifier.
   * @param views whether to look for a view rather than a table.
   * @return {@code true} if it exists.
   */
  public boolean tableExists(IcebergIdentifier identifier, boolean views) {
    IcebergTableRecord record = store.getTable(identifier);
    return record != null && record.view() == views;
  }

  /**
   * The metadata file that a table currently is, which is the pointer the catalog keeps.
   *
   * <p>This is what {@code GetTableMetadataLocation} of the
   * {@link com.robothy.s3.core.s3tables.S3TablesService S3 Tables API} answers, and the other half of
   * {@linkplain #setMetadataLocation}: a client of that API refreshes a table by reading this location and parsing the
   * file itself, rather than by loading the table over the REST protocol.
   *
   * @param identifier the identifier.
   * @return the {@code s3://} location of the current metadata file.
   * @throws IcebergCatalogException if the table doesn't exist.
   */
  public String metadataLocationOf(IcebergIdentifier identifier) {
    return requireTable(identifier, false).metadataLocation();
  }

  /**
   * The location that a table keeps its files under, i.e. the {@code location} of its metadata.
   *
   * @param identifier the identifier.
   * @return the location, without a trailing {@code /}; {@code null} if the metadata names none.
   * @throws IcebergCatalogException if the table doesn't exist, or its metadata can't be read.
   */
  @Nullable
  public String locationOf(IcebergIdentifier identifier) {
    IcebergTableRecord record = requireTable(identifier, false);
    if (record.location() != null) {
      return record.location();
    }
    String location = locationOf(IcebergJson.read(files.read(record.metadataLocation())));
    return location == null ? null : IcebergJson.stripTrailingSlash(location);
  }

  @Nullable
  private static String locationOf(ObjectNode metadata) {
    String location = metadata.path("location").asString(null);
    return location == null || location.isBlank() ? null : location;
  }

  /**
   * Move the pointer of a table to a metadata file that the client wrote itself.
   *
   * <p>This is the commit of the {@link com.robothy.s3.core.s3tables.S3TablesService S3 Tables API}, whose client
   * builds the new metadata file and then asks the catalog to point at it, rather than sending the updates of the
   * commit and having the catalog build the file. The swap is the same compare-and-set that a REST commit ends in, so
   * the two protocols commit against one another safely: a client of either that lost the race is told so and refreshes.
   *
   * @param identifier the identifier.
   * @param expectedMetadataLocation the location the caller read the table at, which its new metadata file builds on.
   * @param metadataLocation the {@code s3://} location of the new metadata file, which must exist.
   * @throws IcebergCatalogException if the table doesn't exist, the file can't be read, or the table changed while the
   *     caller was preparing the commit.
   */
  public void setMetadataLocation(IcebergIdentifier identifier, String expectedMetadataLocation,
                                  String metadataLocation) {
    if (metadataLocation == null || metadataLocation.isBlank()) {
      throw IcebergCatalogException.badRequest("A metadata location is required.");
    }
    IcebergTableRecord record = requireTable(identifier, false);
    if (metadataLocation.equals(record.metadataLocation())) {
      return;
    }
    // The base is the pointer the caller read, not the one read here: a commit that landed in between would otherwise
    // pass the compare-and-set below and be overwritten by metadata built without it.
    if (!record.metadataLocation().equals(expectedMetadataLocation)) {
      throw IcebergCatalogException.commitFailed("Cannot commit to " + identifier
          + ": it changed while this commit was being prepared. Refresh the table and try again.");
    }
    // Reading it is what tells a client that wrote its metadata file somewhere LocalS3 doesn't serve, or didn't write
    // it at all, before the pointer of the table is moved to a file that no reader could then open.
    String location = locationOf(IcebergJson.read(files.read(metadataLocation)));
    if (!store.replaceTable(record, record.committed(metadataLocation, location))) {
      throw IcebergCatalogException.commitFailed("Cannot commit to " + identifier
          + ": it changed while this commit was being prepared. Refresh the table and try again.");
    }
  }

  /**
   * Commit to a table, or create one that a staged create prepared.
   *
   * <p>The requirements are checked, the updates applied, the new metadata file written, and only then is the pointer
   * of the table moved — with a compare-and-set against the record the commit started from. A commit that loses that
   * race is answered {@code 409 CommitFailedException}, which is what makes the client refresh and retry.
   *
   * @param identifier the identifier.
   * @param request a {@code CommitTableRequest}: its {@code requirements} and its {@code updates}.
   * @param views whether the target is a view.
   * @return a {@code LoadTableResult} of the table as the commit left it.
   * @throws IcebergCatalogException if a requirement doesn't hold, or the commit lost the race.
   */
  public ObjectNode updateTable(IcebergIdentifier identifier, ObjectNode request, boolean views) {
    Commit commit = prepareCommit(identifier, request, views);
    if (commit.base() == null) {
      if (!movedOrDiscarded(identifier, commit.metadataLocation(),
          () -> store.putTableIfAbsent(commit.record(views)))) {
        throw IcebergCatalogException.commitFailed(
            "Requirement failed: table already exists: " + identifier);
      }
    } else if (!movedOrDiscarded(identifier, commit.metadataLocation(),
        () -> store.replaceTable(commit.base(), commit.record(views)))) {
      throw IcebergCatalogException.commitFailed("Cannot commit to " + identifier
          + ": it changed while this commit was being prepared. Refresh the table and try again.");
    }
    return views ? loadViewResult(commit.metadataLocation(), commit.metadata())
        : loadTableResult(commit.metadataLocation(), commit.metadata());
  }

  /**
   * Commit to several tables at once, which is how an engine applies a multi-table transaction.
   *
   * <p>Every commit is prepared first, and the pointers are moved afterwards. If one of them loses its race, or anything
   * else fails, the pointers that were already moved are moved back and the whole transaction fails, so the tables end
   * up either all committed or all unchanged. The window in which another reader could see part of the transaction is the
   * time it takes to move the pointers, which is a few in-memory compare-and-sets: LocalS3 is a test double, and this is
   * as atomic as it gets without a transaction log of its own.
   *
   * <p>The moves are written to the disk by one commit of the store: MVStore closes itself when a write fails, e.g. on a
   * full disk, so a pointer that was written before that could no longer be moved back.
   *
   * @param request a {@code CommitTransactionRequest}: its {@code table-changes}.
   * @throws IcebergCatalogException if a requirement doesn't hold, or a commit lost its race.
   */
  public void commitTransaction(ObjectNode request) {
    JsonNode changes = request.get("table-changes");
    if (changes == null || !changes.isArray()) {
      throw IcebergCatalogException.badRequest("Invalid commit transaction request: table-changes is required.");
    }
    if (changes.isEmpty()) {
      throw IcebergCatalogException.badRequest("Invalid table changes: empty");
    }
    List<IcebergIdentifier> identifiers = new ArrayList<>();
    for (JsonNode change : changes) {
      if (!change.isObject()) {
        throw IcebergCatalogException.badRequest("Invalid table change: expected an object.");
      }
      IcebergIdentifier identifier = identifier(change.get("identifier"));
      // Both changes of a table would be prepared from the same base, so the second could only lose its
      // compare-and-set to the first, and a client retrying the 409 would lose it again every time.
      if (identifiers.contains(identifier)) {
        throw IcebergCatalogException.badRequest("Invalid table changes: " + identifier + " is changed more than once");
      }
      identifiers.add(identifier);
    }
    List<Commit> commits = new ArrayList<>();
    try {
      for (int i = 0; i < changes.size(); i++) {
        commits.add(prepareCommit(identifiers.get(i), (ObjectNode) changes.get(i), false));
      }
    } catch (RuntimeException e) {
      commits.forEach(commit -> files.delete(commit.metadataLocation()));
      throw e;
    }

    List<Commit> applied = new ArrayList<>();
    try {
      for (Commit commit : commits) {
        if (!store.moveTable(commit.base(), commit.record(false))) {
          throw IcebergCatalogException.commitFailed("Cannot commit the transaction: " + commit.identifier()
              + " changed while it was being prepared. Refresh the tables and try again.");
        }
        applied.add(commit);
      }
      store.commit();
    } catch (RuntimeException e) {
      abort(commits, applied);
      throw e;
    }
  }

  /**
   * Abort a failed transaction: move back the pointers it already moved, and delete the metadata files that no pointer
   * is left on.
   */
  private void abort(List<Commit> commits, List<Commit> applied) {
    List<Commit> stuck = rollback(applied);
    for (Commit commit : commits) {
      if (!stuck.contains(commit)) {
        files.delete(commit.metadataLocation());
      }
    }
  }

  /**
   * Move the pointers of the commits of a failed transaction back to where they were.
   *
   * @return the commits whose pointer couldn't be moved back, and so still point at their metadata file.
   */
  private List<Commit> rollback(List<Commit> applied) {
    List<Commit> stuck = new ArrayList<>();
    for (Commit commit : applied) {
      try {
        // Compare-and-set back, so that a commit that landed on the new pointer in the meantime is not overwritten.
        if (!store.moveTable(commit.record(false), commit.base())) {
          stuck.add(commit);
          log.warn("Cannot roll back {} of a failed transaction: it changed after the transaction moved it to {}, so"
              + " the transaction is left partially applied.", commit.identifier(), commit.metadataLocation());
        }
      } catch (RuntimeException e) {
        // The store is closed, so no pointer can be moved any more, but the moved ones are still read from its memory.
        stuck.add(commit);
        log.warn("Cannot roll back {} of a failed transaction, which stays at {} until the service is restarted: {}",
            commit.identifier(), commit.metadataLocation(), e.toString());
      }
    }
    if (stuck.size() < applied.size()) {
      try {
        // A concurrent change may have written the pointers between their moves.
        store.commit();
      } catch (RuntimeException e) {
        log.warn("Cannot write the rollback of a failed transaction: {}", e.toString());
      }
    }
    return stuck;
  }

  /**
   * Move a pointer to a metadata file that was just written, and delete the file if the move doesn't happen.
   *
   * @return whether the pointer was moved.
   */
  private boolean movedOrDiscarded(IcebergIdentifier identifier, String metadataLocation, BooleanSupplier move) {
    boolean moved = false;
    try {
      moved = move.getAsBoolean();
      return moved;
    } finally {
      // A move that fails to be written to the disk is still in the memory of the store, which then can't undo it.
      IcebergTableRecord current = moved ? null : store.getTable(identifier);
      if (!moved && (current == null || !metadataLocation.equals(current.metadataLocation()))) {
        // Nothing points at the file, and nothing will: the client retries with a file of its own.
        files.delete(metadataLocation);
      }
    }
  }

  /**
   * Check the requirements of a commit and write the metadata file it produces, without moving the pointer of the
   * table yet.
   */
  private Commit prepareCommit(IcebergIdentifier identifier, ObjectNode request, boolean views) {
    IcebergTableRecord record = store.getTable(identifier);
    if (record != null && record.view() != views) {
      // A commit that creates, which is how a transaction of the client creates a table, is told that the name is
      // taken by the other kind of thing; one that changes something is told that what it addressed isn't there.
      if (hasCreateRequirement(request)) {
        throw nameTaken(identifier, views);
      }
      throw views ? IcebergCatalogException.noSuchView(identifier)
          : IcebergCatalogException.noSuchTable(identifier);
    }
    ObjectNode base = record == null ? null : IcebergJson.read(files.read(record.metadataLocation()));
    IcebergMetadataUpdater.checkRequirements(base, request.get("requirements"), views);
    if (base == null && !hasCreateRequirement(request)) {
      throw views ? IcebergCatalogException.noSuchView(identifier)
          : IcebergCatalogException.noSuchTable(identifier);
    }
    if (base == null) {
      // Refused here rather than only when the pointer is stored, so no metadata file is written for it.
      requireNamespace(identifier.namespace());
    }

    ObjectNode starting = base != null ? base : emptyMetadata(views);
    ObjectNode metadata = views
        ? IcebergMetadataUpdater.applyToView(starting, request.get("updates"))
        : IcebergMetadataUpdater.applyToTable(starting, request.get("updates"));
    IcebergMetadataUpdater.stripInternalFields(metadata);
    if (base != null && !views) {
      recordPreviousMetadata(metadata, base, record.metadataLocation());
    }

    String location = metadata.path("location").asString(null);
    if (location == null || location.isBlank()) {
      location = TableMetadataFactory.defaultLocation(warehouse, null, identifier.namespace(), identifier.name(),
          uniqueTableLocation);
      metadata.put("location", location);
    }
    int version = record == null ? 0 : record.version() + 1;
    return new Commit(identifier, record, writeMetadata(IcebergJson.stripTrailingSlash(location), version, metadata),
        metadata);
  }

  /**
   * Drop a table, or a view. A purge deletes everything under the location of the table, and under its
   * {@code write.metadata.path} if that is elsewhere, unless another table or view
   * of the catalog lives there too, e.g. one created under the name of a dropped one: losing a live table is worse than
   * leaving a dropped one's files behind. See {@code docs/data-tools.md#limits}.
   *
   * @param identifier the identifier.
   * @param views whether to drop a view rather than a table.
   * @param purge whether to delete the data and the metadata files of the table as well; a drop without it only
   *     forgets the table, and its files stay in the bucket.
   * @throws IcebergCatalogException if it doesn't exist.
   */
  public void dropTable(IcebergIdentifier identifier, boolean views, boolean purge) {
    // Removed only if it is still the record the locations were read from: a commit landing in between may move the
    // table's files, and purging the old locations would then leave the new ones behind. A table dropped meanwhile
    // makes requireTable throw on the next round.
    IcebergTableRecord record;
    List<String> locations;
    do {
      record = requireTable(identifier, views);
      locations = purge ? purgeLocations(record) : List.of();
    } while (!store.removeTable(record));
    for (String location : locations) {
      if (purgeOnlyUnderWarehouse && !isUnderWarehouse(location)) {
        log.warn("Dropped {} without purging {}: it is outside the warehouse {}, so the files there aren't the"
            + " catalog's to delete.", identifier, location, warehouse);
      } else if (store.anyTableUnder(location, this::tableLocationOrNull)) {
        log.warn("Dropped {} without purging {}: another table of the catalog keeps its metadata or its data there,"
            + " and deleting the location would take that table's files with it.", identifier, location);
      } else {
        files.purge(location);
      }
    }
  }

  private List<String> purgeLocations(IcebergTableRecord record) {
    List<String> locations = new ArrayList<>();
    // Read where the table keeps its files before the pointer to them is gone.
    try {
      ObjectNode metadata = IcebergJson.read(files.read(record.metadataLocation()));
      String location = metadata.path("location").asString(null);
      if (location != null) {
        locations.add(IcebergJson.stripTrailingSlash(location));
      }
      String metadataPath = metadata.path("properties").path(METADATA_LOCATION_PROPERTY).asString(null);
      if (metadataPath != null && !metadataPath.isBlank()) {
        String directory = IcebergJson.stripTrailingSlash(metadataPath);
        if (location == null || !(directory + "/").startsWith(IcebergJson.stripTrailingSlash(location) + "/")) {
          locations.add(directory);
        }
      }
    } catch (IcebergCatalogException _) {
      locations.clear();
    }
    return locations;
  }

  @Nullable
  private String tableLocationOrNull(IcebergTableRecord record) {
    try {
      return locationOf(IcebergJson.read(files.read(record.metadataLocation())));
    } catch (IcebergCatalogException _) {
      // A table whose metadata file is gone can't be loaded either, so there is nothing of it left to protect.
      return null;
    }
  }

  private boolean isUnderWarehouse(String location) {
    return IcebergJson.stripTrailingSlash(location).startsWith(warehouse + "/");
  }

  /**
   * Rename a table, or a view, which moves its pointer and leaves its files where they are.
   *
   * @param request a {@code RenameTableRequest}: its {@code source} and its {@code destination}.
   * @param views whether the target is a view.
   * @throws IcebergCatalogException if the source doesn't exist, or the destination is taken.
   */
  public void renameTable(ObjectNode request, boolean views) {
    IcebergIdentifier source = identifier(request.get("source"));
    IcebergIdentifier destination = identifier(request.get("destination"));
    IcebergTableRecord record = requireTable(source, views);
    requireNamespace(destination.namespace());
    IcebergTableRecord taken = store.getTable(destination);
    if (taken != null) {
      throw IcebergCatalogException.renameTargetExists(source, destination, taken.view());
    }
    IcebergTableRecord renamed = record.renamedTo(destination);
    if (!store.putTableIfAbsent(renamed)) {
      IcebergTableRecord raced = store.getTable(destination);
      throw IcebergCatalogException.renameTargetExists(source, destination, raced != null ? raced.view() : views);
    }
    if (!store.removeTable(record)) {
      // The source moved after it was read: moving the record read before would lose the commit that landed on it,
      // or take the name of the table created under it, so the destination is given back.
      store.removeTable(renamed);
      throw IcebergCatalogException.commitFailed("Cannot rename " + source + " to " + destination + ": "
          + source + " changed while it was being renamed. Refresh it and try again.");
    }
  }

  /*
   * Views.
   */

  /**
   * Create a view.
   *
   * @param namespace the levels of the namespace.
   * @param request a {@code CreateViewRequest}.
   * @return a {@code LoadViewResult}.
   * @throws IcebergCatalogException if the namespace doesn't exist, or the view does.
   */
  public ObjectNode createView(List<String> namespace, ObjectNode request) {
    IcebergNamespaceRecord namespaceRecord = requireNamespace(namespace);
    String name = requireName(request);
    IcebergIdentifier identifier = IcebergIdentifier.of(namespace, name);
    requireNameFree(identifier, true);
    String location = requestedLocation(request);
    if (location == null || location.isBlank()) {
      location = TableMetadataFactory.defaultLocation(warehouse,
          namespaceRecord.properties().get(LOCATION_PROPERTY), namespace, name, uniqueTableLocation);
    }
    location = IcebergJson.stripTrailingSlash(location);
    ObjectNode metadata = TableMetadataFactory.createViewMetadata(location, request);
    String metadataLocation = writeMetadata(location, 0, metadata);
    IcebergTableRecord record = new IcebergTableRecord(namespace, name, true, metadataLocation, null, 0, location);
    if (!movedOrDiscarded(identifier, metadataLocation, () -> store.putTableIfAbsent(record))) {
      throw nameTaken(identifier, true);
    }
    return loadViewResult(metadataLocation, metadata);
  }

  /*
   * The documents of the protocol.
   */

  private ObjectNode namespaceResponse(IcebergNamespaceRecord record) {
    ObjectNode response = IcebergJson.newObject();
    ArrayNode levels = IcebergJson.newArray();
    record.levels().forEach(levels::add);
    response.set("namespace", levels);
    response.set("properties", IcebergJson.fromStringMap(record.properties()));
    return response;
  }

  /**
   * A {@code LoadTableResult}. The metadata is answered inline, so that a client that just loaded a table doesn't
   * have to read the file as well; {@code config} is left to the caller, which knows the endpoint of the service.
   *
   * @param metadataLocation the location of the metadata file; {@code null} for a staged create, which has none.
   */
  private ObjectNode loadTableResult(@Nullable String metadataLocation, ObjectNode metadata) {
    ObjectNode result = IcebergJson.newObject();
    if (metadataLocation != null) {
      result.put("metadata-location", metadataLocation);
    }
    result.set("metadata", metadata);
    return result;
  }

  private ObjectNode loadViewResult(String metadataLocation, ObjectNode metadata) {
    ObjectNode result = IcebergJson.newObject();
    result.put("metadata-location", metadataLocation);
    result.set("metadata", metadata);
    return result;
  }

  private static ObjectNode identifierNode(IcebergIdentifier identifier) {
    ObjectNode node = IcebergJson.newObject();
    ArrayNode levels = IcebergJson.newArray();
    identifier.namespace().forEach(levels::add);
    node.set("namespace", levels);
    node.put("name", identifier.name());
    return node;
  }

  /**
   * The metadata that a commit with an {@code assert-create} requirement starts from: an empty table, which the
   * updates of that commit build into the table being created.
   */
  private static ObjectNode emptyMetadata(boolean views) {
    ObjectNode metadata = IcebergJson.newObject();
    if (views) {
      metadata.put("format-version", 1);
      metadata.set("schemas", IcebergJson.newArray());
      metadata.set("versions", IcebergJson.newArray());
      metadata.set("version-log", IcebergJson.newArray());
      metadata.set("properties", IcebergJson.newObject());
      return metadata;
    }
    metadata.put("format-version", 1);
    metadata.put("last-sequence-number", 0);
    metadata.put("last-column-id", 0);
    metadata.set("schemas", IcebergJson.newArray());
    metadata.put("current-schema-id", -1);
    metadata.set("partition-specs", IcebergJson.newArray());
    metadata.put("default-spec-id", -1);
    metadata.put("last-partition-id", TableMetadataFactory.PARTITION_FIELD_ID_START - 1);
    metadata.set("sort-orders", IcebergJson.newArray());
    metadata.put("default-sort-order-id", -1);
    metadata.set("properties", IcebergJson.newObject());
    metadata.put("current-snapshot-id", -1L);
    metadata.set("refs", IcebergJson.newObject());
    metadata.set("snapshots", IcebergJson.newArray());
    metadata.set("statistics", IcebergJson.newArray());
    metadata.set("partition-statistics", IcebergJson.newArray());
    metadata.set("snapshot-log", IcebergJson.newArray());
    metadata.set("metadata-log", IcebergJson.newArray());
    return metadata;
  }

  /**
   * Write the metadata file of a version of a table or a view.
   *
   * <p>It goes under {@code metadata/} of the location, unless the table sets {@code write.metadata.path}, the property
   * with which Iceberg keeps the metadata of a table somewhere else than its data — another prefix, or another bucket.
   *
   * @return the location of the file that was written.
   */
  private String writeMetadata(String location, int version, ObjectNode metadata) {
    String configured = metadata.path("properties").path(METADATA_LOCATION_PROPERTY).asString(null);
    String directory = configured == null || configured.isBlank()
        ? location + "/metadata" : IcebergJson.stripTrailingSlash(configured);
    String metadataLocation = directory + "/" + TableMetadataFactory.metadataFileName(version);
    files.write(metadataLocation, IcebergJson.write(metadata));
    return metadataLocation;
  }

  /**
   * Record the metadata file that a commit supersedes in the metadata log of the new one, which is what lets a reader
   * walk back through the versions of a table, e.g. to travel to a time before the current snapshot.
   *
   * <p>The log is trimmed to {@code write.metadata.previous-versions-max} entries, the property that Iceberg trims it
   * by, so that a table committed to a thousand times doesn't carry a thousand entries in every metadata file.
   *
   * @param metadata the metadata being written, which this modifies.
   * @param base the metadata being superseded, whose timestamp the entry carries.
   * @param previousLocation the location of the file being superseded.
   */
  private static void recordPreviousMetadata(ObjectNode metadata, ObjectNode base, String previousLocation) {
    JsonNode existing = metadata.get("metadata-log");
    ArrayNode log = existing instanceof ArrayNode array ? array : metadata.putArray("metadata-log");
    ObjectNode entry = IcebergJson.newObject();
    entry.put("timestamp-ms", base.path("last-updated-ms").asLong(System.currentTimeMillis()));
    entry.put("metadata-file", previousLocation);
    log.add(entry);

    int max = DEFAULT_PREVIOUS_VERSIONS_MAX;
    JsonNode configured = metadata.path("properties").get("write.metadata.previous-versions-max");
    if (configured != null && !configured.isNull()) {
      try {
        max = Integer.parseInt(configured.asString().trim());
      } catch (NumberFormatException _) {
        max = DEFAULT_PREVIOUS_VERSIONS_MAX;
      }
    }
    max = Math.max(max, 1);
    while (log.size() > max) {
      log.remove(0);
    }
  }

  /**
   * The version that a metadata file name carries, e.g. {@code 7} for {@code 00007-....metadata.json}, so that a
   * registered table keeps counting where its previous catalog left off.
   *
   * @return the version; {@code 0} if the name doesn't carry one.
   */
  private static int versionOf(String metadataLocation) {
    int slash = metadataLocation.lastIndexOf('/');
    String name = slash < 0 ? metadataLocation : metadataLocation.substring(slash + 1);
    int dash = name.indexOf('-');
    if (dash <= 0) {
      return 0;
    }
    try {
      return Integer.parseInt(name.substring(0, dash));
    } catch (NumberFormatException _) {
      return 0;
    }
  }

  private static boolean hasCreateRequirement(ObjectNode request) {
    for (JsonNode requirement : request.path("requirements")) {
      if ("assert-create".equals(requirement.path("type").asString(""))) {
        return true;
      }
    }
    return false;
  }

  private IcebergNamespaceRecord requireNamespace(List<String> namespace) {
    if (namespace.isEmpty()) {
      // The root namespace isn't a namespace of its own: it holds the top-level ones and nothing else.
      return new IcebergNamespaceRecord(List.of(), Map.of());
    }
    IcebergNamespaceRecord record = store.getNamespace(IcebergIdentifier.namespaceKey(namespace));
    if (record == null) {
      throw IcebergCatalogException.noSuchNamespace(namespace);
    }
    return record;
  }

  /**
   * Check that a name holds neither a table nor a view before one is created under it.
   *
   * @param identifier the name.
   * @param views whether what is being created is a view.
   * @throws IcebergCatalogException if the name is taken.
   */
  private void requireNameFree(IcebergIdentifier identifier, boolean views) {
    if (store.getTable(identifier) != null) {
      throw nameTaken(identifier, views);
    }
  }

  /**
   * The failure of creating a table, or a view, under a name that is taken: one message when the same kind of thing
   * holds it, and another that names the other kind, which is what a client needs to tell the two apart.
   *
   * @param identifier the name that is taken.
   * @param views whether what was being created is a view.
   * @return the exception to raise.
   */
  private IcebergCatalogException nameTaken(IcebergIdentifier identifier, boolean views) {
    IcebergTableRecord existing = store.getTable(identifier);
    // Gone again already: another request dropped it between the failure and this lookup, and there is nothing left to
    // tell apart, so the name is reported as taken by the kind that was being created.
    boolean existingIsView = existing != null ? existing.view() : views;
    if (existingIsView == views) {
      return views ? IcebergCatalogException.viewExists(identifier)
          : IcebergCatalogException.tableExists(identifier);
    }
    return existingIsView ? IcebergCatalogException.viewWithSameNameExists(identifier)
        : IcebergCatalogException.tableWithSameNameExists(identifier);
  }

  private IcebergTableRecord requireTable(IcebergIdentifier identifier, boolean views) {
    IcebergTableRecord record = store.getTable(identifier);
    if (record == null || record.view() != views) {
      throw views ? IcebergCatalogException.noSuchView(identifier)
          : IcebergCatalogException.noSuchTable(identifier);
    }
    return record;
  }

  /**
   * The location that a create names, {@code null} if it names none. One that isn't a string fails to be read, rather
   * than being taken for none, which would put the table somewhere else than the client asked for.
   */
  @Nullable
  private static String requestedLocation(ObjectNode request) {
    return request.hasNonNull("location") ? request.path("location").asString() : null;
  }

  private static String requireName(ObjectNode request) {
    String name = request.path("name").asString(null);
    if (name == null || name.isBlank()) {
      throw IcebergCatalogException.badRequest("Invalid request: name is required.");
    }
    return name;
  }

  private static IcebergIdentifier identifier(@Nullable JsonNode node) {
    if (node == null || !node.isObject()) {
      throw IcebergCatalogException.badRequest("Invalid table identifier: expected an object.");
    }
    String name = node.path("name").asString(null);
    if (name == null || name.isBlank()) {
      throw IcebergCatalogException.badRequest("Invalid table identifier: name is required.");
    }
    return IcebergIdentifier.of(levels(node.get("namespace")), name);
  }

  private static List<String> levels(@Nullable JsonNode node) {
    if (node == null || !node.isArray()) {
      return List.of();
    }
    List<String> levels = new ArrayList<>();
    for (JsonNode level : node) {
      levels.add(level.asString());
    }
    return List.copyOf(levels);
  }

  /**
   * A commit that is prepared: its metadata file is written, and only its pointer is left to move.
   *
   * @param identifier the table it commits to.
   * @param base the record the commit started from; {@code null} if it creates the table.
   * @param metadataLocation the location of the metadata file that was written.
   * @param metadata the metadata that was written.
   */
  private record Commit(IcebergIdentifier identifier, @Nullable IcebergTableRecord base, String metadataLocation,
                        ObjectNode metadata) {

    /**
     * The record that the commit leaves.
     */
    IcebergTableRecord record(boolean view) {
      String location = locationOf(metadata);
      return base == null
          ? new IcebergTableRecord(identifier.namespace(), identifier.name(), view, metadataLocation, null, 0, location)
          : base.committed(metadataLocation, location);
    }
  }

}
