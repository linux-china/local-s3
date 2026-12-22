package com.robothy.s3.core.s3tables;

import com.robothy.s3.core.exception.BucketAlreadyExistsException;
import com.robothy.s3.core.exception.LocalS3Exception;
import com.robothy.s3.core.iceberg.IcebergCatalogService;
import com.robothy.s3.core.iceberg.IcebergMetadataFiles;
import com.robothy.s3.core.iceberg.IcebergIdentifier;
import com.robothy.s3.core.iceberg.IcebergJson;
import com.robothy.s3.core.service.BucketService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The <a href="https://docs.aws.amazon.com/AmazonS3/latest/API/API_Operations_Amazon_S3_Tables.html">Amazon S3
 * Tables</a> API of a LocalS3 service. What it answers, where it keeps the files and its limits are described in
 * {@code docs/data-tools.md#amazon-s3-tables}.
 *
 * <p>Every table bucket is backed by an {@linkplain IcebergCatalogService Iceberg catalog} of its own, which is the one
 * truth about what it holds, so this API and the Iceberg REST endpoint of the table bucket are two views of one catalog
 * rather than two copies to keep in sync. The bookkeeping that bridges them is in {@linkplain #tableOf} (a table created
 * over REST gets the fields of this API when first asked about) and {@linkplain #atCurrentMetadata} (a commit over REST
 * draws a new version token, so a stale token is refused).
 *
 * <p>The class takes and answers JSON trees rather than requests, so the API can be tested without a socket, and rather
 * than classes, for the reason {@linkplain IcebergJson} gives: a field a newer client sent is carried through unread
 * instead of dropped.
 */
public final class S3TablesService {

  private static final Logger log = LoggerFactory.getLogger(S3TablesService.class);

  /**
   * The suffix of the S3 bucket that holds the tables of a table bucket. Amazon names the underlying bucket of a table
   * bucket the same way, e.g. {@code amzn-s3-demo-bucket--table-s3}, so a client that parses a warehouse location sees
   * the shape it expects.
   */
  public static final String WAREHOUSE_BUCKET_SUFFIX = "--table-s3";

  private static final int MAX_BUCKET_NAME_LENGTH = 63;
  private static final int WAREHOUSE_TAG_LENGTH = 8;

  /**
   * The only open table format that this API serves.
   */
  private static final String FORMAT_ICEBERG = "ICEBERG";

  /**
   * The rules are Amazon's, see {@code docs/data-tools.md#naming-rules}: a name that LocalS3 took and Amazon refused
   * would let a test pass on a name that fails in production.
   */
  private static final Pattern TABLE_BUCKET_NAME = Pattern.compile("[0-9a-z][0-9a-z-]{1,61}[0-9a-z]");
  private static final List<String> TABLE_BUCKET_RESERVED_PREFIXES = List.of("xn--", "sthree-", "amzn-s3-demo-",
      "aws");
  private static final List<String> TABLE_BUCKET_RESERVED_SUFFIXES = List.of("-s3alias", "--ol-s3", "--x-s3",
      "--table-s3");
  /**
   * The names of a namespace and of a table. Amazon asks only the first character to be a letter or a digit.
   */
  private static final Pattern TABLE_NAME = Pattern.compile("[0-9a-z][0-9a-z_]{0,254}");

  /**
   * The largest page that a list operation answers, and the page it answers when the request asks for none.
   */
  private static final int MAX_PAGE_SIZE = 1000;

  /**
   * The one type of maintenance that a table bucket has.
   */
  private static final String BUCKET_MAINTENANCE_TYPE = "icebergUnreferencedFileRemoval";

  /**
   * The types of maintenance that a table has.
   */
  private static final List<String> TABLE_MAINTENANCE_TYPES = List.of("icebergCompaction", "icebergSnapshotManagement");

  private final S3TablesStore store;

  private final BucketService bucketService;

  private final IcebergMetadataFiles files;

  private final S3TablesCatalogFactory catalogFactory;

  /**
   * The catalogs of the table buckets, opened once each. A catalog holds two maps of the store of the service, so
   * opening one per request would open the same maps again and again. Each is kept with the ID of the table bucket it
   * was opened for, so that one of a table bucket that was deleted, and closed, isn't handed to its successor.
   */
  private final Map<String, OpenedCatalog> catalogs = new ConcurrentHashMap<>();

  private record OpenedCatalog(String tableBucketId, IcebergCatalogService catalog) {
  }

  private final String region;

  private final String accountId;

  /**
   * Create the service.
   *
   * @param store the table buckets of the service.
   * @param bucketService the buckets of the service, which the bucket behind a table bucket is created and deleted
   *     through.
   * @param files the objects of the service, which the bucket behind a deleted table bucket is emptied through.
   * @param catalogFactory opens the Iceberg catalog of a table bucket.
   * @param region the region that the ARNs of this service name.
   * @param accountId the account that the ARNs of this service name.
   */
  public S3TablesService(S3TablesStore store, BucketService bucketService, IcebergMetadataFiles files,
                         S3TablesCatalogFactory catalogFactory, String region, String accountId) {
    this.store = Objects.requireNonNull(store, "store");
    this.bucketService = Objects.requireNonNull(bucketService, "bucketService");
    this.files = Objects.requireNonNull(files, "files");
    this.catalogFactory = Objects.requireNonNull(catalogFactory, "catalogFactory");
    this.region = Objects.requireNonNull(region, "region");
    this.accountId = Objects.requireNonNull(accountId, "accountId");
  }

  /*
   * Table buckets.
   */

  /**
   * Create a table bucket, and the bucket of the service that its tables are written to.
   *
   * @param request a {@code CreateTableBucketRequest}: its {@code name}, and optionally its
   *     {@code encryptionConfiguration}, {@code storageClassConfiguration} and {@code tags}.
   * @return a {@code CreateTableBucketResponse}: the ARN of the table bucket.
   * @throws S3TablesException if the name is invalid, or a table bucket of that name exists.
   */
  public ObjectNode createTableBucket(ObjectNode request) {
    String name = requireName(request, "name");
    requireTableBucketName(name);
    Map<String, String> configuration = new LinkedHashMap<>();
    put(configuration, TableBucketRecord.ENCRYPTION, request.get("encryptionConfiguration"));
    put(configuration, TableBucketRecord.STORAGE_CLASS, request.get("storageClassConfiguration"));
    // Read before anything is stored, so that tags that can't be read leave no table bucket behind.
    Map<String, String> tags = IcebergJson.toStringMap(request.get("tags"));

    if (store.getBucket(name) != null) {
      throw S3TablesException.conflict("A table bucket named '" + name + "' already exists.");
    }
    // The warehouse is settled before the record is stored: a request that finds the record must open its catalog on
    // the bucket it keeps, not on the default name that may belong to another table bucket.
    String warehouse = createWarehouseBucket(name);
    TableBucketRecord record = TableBucketRecord.created(name, UUID.randomUUID().toString(), accountId,
        "s3://" + warehouse, configuration);
    if (!store.putBucketIfAbsent(record)) {
      deleteWarehouseBucket(record);
      throw S3TablesException.conflict("A table bucket named '" + name + "' already exists.");
    }
    // Only a catalog of the table bucket this one replaces is dropped: a request that found the new record already may
    // have opened the catalog of it.
    catalogs.computeIfPresent(name, (n, opened) ->
        Objects.equals(opened.tableBucketId(), record.tableBucketId()) ? opened : null);
    if (!tags.isEmpty()) {
      store.putTags(bucketArn(name), tags);
    }

    ObjectNode response = IcebergJson.newObject();
    response.put("arn", bucketArn(name));
    return response;
  }

  /**
   * The table buckets of the service.
   *
   * @param prefix the prefix of the names to answer; {@code null} for all of them.
   * @param continuationToken the token of the previous page; {@code null} for the first page.
   * @param maxBuckets the largest page to answer; {@code null} for the default.
   * @param type {@code customer} or {@code aws}; {@code null} for both. Every table bucket of LocalS3 is a
   *     {@code customer} one.
   * @return a {@code ListTableBucketsResponse}.
   * @throws S3TablesException if the page size is out of range.
   */
  public ObjectNode listTableBuckets(@Nullable String prefix, @Nullable String continuationToken,
                                     @Nullable Integer maxBuckets, @Nullable String type) {
    int limit = pageSize("maxBuckets", maxBuckets);
    List<TableBucketRecord> all = new ArrayList<>(store.listBuckets());
    all.sort(Comparator.comparing(TableBucketRecord::name));
    List<TableBucketRecord> matching = new ArrayList<>();
    for (TableBucketRecord record : all) {
      if (prefix != null && !record.name().startsWith(prefix)) {
        continue;
      }
      if (type != null && !type.equals(record.type())) {
        continue;
      }
      if (continuationToken != null && record.name().compareTo(continuationToken) <= 0) {
        continue;
      }
      matching.add(record);
    }

    ArrayNode buckets = IcebergJson.newArray();
    for (int i = 0; i < Math.min(limit, matching.size()); i++) {
      TableBucketRecord record = matching.get(i);
      ObjectNode summary = IcebergJson.newObject();
      summary.put("arn", bucketArn(record.name()));
      summary.put("name", record.name());
      summary.put("ownerAccountId", record.ownerAccountId());
      summary.put("createdAt", timestamp(record.createdAt()));
      summary.put("tableBucketId", record.tableBucketId());
      summary.put("type", record.type());
      buckets.add(summary);
    }
    ObjectNode response = IcebergJson.newObject();
    response.set("tableBuckets", buckets);
    if (matching.size() > limit) {
      response.put("continuationToken", matching.get(limit - 1).name());
    }
    return response;
  }

  /**
   * A table bucket.
   *
   * @param tableBucketArn the ARN of the table bucket.
   * @return a {@code GetTableBucketResponse}.
   * @throws S3TablesException if it doesn't exist.
   */
  public ObjectNode getTableBucket(String tableBucketArn) {
    TableBucketRecord record = requireBucket(tableBucketArn);
    ObjectNode response = IcebergJson.newObject();
    response.put("arn", bucketArn(record.name()));
    response.put("name", record.name());
    response.put("ownerAccountId", record.ownerAccountId());
    response.put("createdAt", timestamp(record.createdAt()));
    response.put("tableBucketId", record.tableBucketId());
    response.put("type", record.type());
    return response;
  }

  /**
   * Delete a table bucket, which must hold no namespace, and the bucket of the service behind it.
   *
   * @param tableBucketArn the ARN of the table bucket.
   * @throws S3TablesException if it doesn't exist, or still holds a namespace.
   */
  public void deleteTableBucket(String tableBucketArn) {
    TableBucketRecord record = requireBucket(tableBucketArn);
    // Closing the catalog, rather than only finding it empty, is what refuses a namespace that a request which found
    // the table bucket just before creates now. The closed catalog stays in `catalogs` until the record is gone, so
    // that such a request gets it rather than a new one; after that catalog() refuses the stale record on its own.
    IcebergCatalogService catalog = catalog(record);
    if (!catalog.closeIfEmpty()) {
      throw S3TablesException.conflict("The table bucket '" + record.name()
          + "' is not empty: delete its namespaces first.");
    }
    List<TableAttributes> leftovers;
    boolean removed;
    try {
      leftovers = store.listTables(record.name(), null);
      removed = store.removeBucket(record);
    } catch (RuntimeException e) {
      // The record survives, so its catalog must not stay closed: `closed` lives only in memory, and would refuse
      // every namespace of the table bucket until a restart. Dropping it lets the next request open a fresh one.
      catalogs.computeIfPresent(record.name(), (name, opened) -> opened.catalog() == catalog ? null : opened);
      throw e;
    }
    if (!removed) {
      // Another delete of the same table bucket won; what is under the name now, if anything, is a table bucket
      // created again, whose tags and warehouse are not this one's to delete.
      throw S3TablesException.notFound("No table bucket named '" + record.name() + "'.");
    }
    store.removeTags(bucketArn(record.name()));
    leftovers.forEach(table -> store.removeTags(tableArn(record.name(), table.tableId())));
    deleteWarehouseBucket(record);
    forgetCatalog(record.name(), catalog);
  }

  /**
   * Drop the closed catalog of a deleted table bucket, and the maps it was kept in.
   *
   * <p>Done under the lock of {@code catalogs} on the name, which catalog() opens a catalog under: a table bucket
   * created again under the name shares the names of the maps, so they are removed only while no catalog of it is
   * open, and one opened later opens them afresh. A request still holding the closed catalog reads empty maps or is
   * refused by it, as before.
   */
  private void forgetCatalog(String name, IcebergCatalogService closed) {
    catalogs.compute(name, (n, current) -> {
      if (current != null && current.catalog() != closed) {
        // The catalog of a table bucket created again under the name, whose maps these now are.
        return current;
      }
      store.removeCatalogMaps(n);
      return null;
    });
  }

  /*
   * Namespaces.
   */

  /**
   * Create a namespace in a table bucket.
   *
   * @param tableBucketArn the ARN of the table bucket.
   * @param request a {@code CreateNamespaceRequest}: its {@code namespace}, a list of one name.
   * @return a {@code CreateNamespaceResponse}.
   * @throws S3TablesException if the table bucket doesn't exist, or the namespace does.
   */
  public ObjectNode createNamespace(String tableBucketArn, ObjectNode request) {
    TableBucketRecord bucket = requireBucket(tableBucketArn);
    String namespace = requireNamespaceOf(request);
    IcebergCatalogService catalog = catalog(bucket);
    if (catalog.namespaceExists(List.of(namespace))) {
      throw S3TablesException.conflict("A namespace named '" + namespace + "' already exists in the table bucket '"
          + bucket.name() + "'.");
    }
    ObjectNode create = IcebergJson.newObject();
    create.set("namespace", IcebergJson.newArray().add(namespace));
    catalog.createNamespace(create);
    store.putNamespace(bucket.name(), namespace,
        new NamespaceAttributes(UUID.randomUUID().toString(), System.currentTimeMillis(), accountId));

    ObjectNode response = IcebergJson.newObject();
    response.put("tableBucketARN", bucketArn(bucket.name()));
    response.set("namespace", IcebergJson.newArray().add(namespace));
    return response;
  }

  /**
   * The namespaces of a table bucket.
   *
   * @param tableBucketArn the ARN of the table bucket.
   * @param prefix the prefix of the names to answer; {@code null} for all of them.
   * @param continuationToken the token of the previous page; {@code null} for the first page.
   * @param maxNamespaces the largest page to answer; {@code null} for the default.
   * @return a {@code ListNamespacesResponse}.
   * @throws S3TablesException if the page size is out of range, or the table bucket doesn't exist.
   */
  public ObjectNode listNamespaces(String tableBucketArn, @Nullable String prefix,
                                   @Nullable String continuationToken, @Nullable Integer maxNamespaces) {
    int limit = pageSize("maxNamespaces", maxNamespaces);
    TableBucketRecord bucket = requireBucket(tableBucketArn);
    List<String> matching = new ArrayList<>();
    for (String name : namespaceNames(bucket)) {
      if (prefix != null && !name.startsWith(prefix)) {
        continue;
      }
      if (continuationToken != null && name.compareTo(continuationToken) <= 0) {
        continue;
      }
      matching.add(name);
    }

    ArrayNode namespaces = IcebergJson.newArray();
    for (int i = 0; i < Math.min(limit, matching.size()); i++) {
      namespaces.add(namespaceSummary(bucket, matching.get(i)));
    }
    ObjectNode response = IcebergJson.newObject();
    response.set("namespaces", namespaces);
    if (matching.size() > limit) {
      response.put("continuationToken", matching.get(limit - 1));
    }
    return response;
  }

  /**
   * A namespace.
   *
   * @param tableBucketArn the ARN of the table bucket.
   * @param namespace the name of the namespace.
   * @return a {@code GetNamespaceResponse}.
   * @throws S3TablesException if the table bucket or the namespace doesn't exist.
   */
  public ObjectNode getNamespace(String tableBucketArn, String namespace) {
    TableBucketRecord bucket = requireBucket(tableBucketArn);
    requireNamespace(bucket, namespace);
    return namespaceSummary(bucket, namespace);
  }

  /**
   * Delete a namespace, which must hold no table.
   *
   * @param tableBucketArn the ARN of the table bucket.
   * @param namespace the name of the namespace.
   * @throws S3TablesException if it doesn't exist, or still holds a table.
   */
  public void deleteNamespace(String tableBucketArn, String namespace) {
    TableBucketRecord bucket = requireBucket(tableBucketArn);
    requireNamespace(bucket, namespace);
    IcebergCatalogService catalog = catalog(bucket);
    if (!tableNames(bucket, namespace).isEmpty()) {
      throw S3TablesException.conflict("The namespace '" + namespace + "' is not empty: delete its tables first.");
    }
    catalog.dropNamespace(List.of(namespace));
    store.removeNamespace(bucket.name(), namespace);
  }

  /*
   * Tables.
   */

  /**
   * Create a table in a namespace.
   *
   * <p>The metadata of the request is optional, and both ways through are served. A request that carries a schema
   * gets a table whose first metadata file holds it, which is what an engine that creates a table in one step sends.
   * A request that carries none gets a table with an empty schema, which is what the {@code s3-tables-catalog}
   * library sends before it writes the real metadata itself and commits it with
   * {@linkplain #updateTableMetadataLocation}.
   *
   * @param tableBucketArn the ARN of the table bucket.
   * @param namespace the name of the namespace.
   * @param request a {@code CreateTableRequest}: its {@code name}, its {@code format}, and optionally its
   *     {@code metadata}, {@code encryptionConfiguration}, {@code storageClassConfiguration} and {@code tags}.
   * @return a {@code CreateTableResponse}: the ARN of the table and its first version token.
   * @throws S3TablesException if the namespace doesn't exist, the name is taken, or the format isn't
   *     {@code ICEBERG}.
   */
  public ObjectNode createTable(String tableBucketArn, String namespace, ObjectNode request) {
    TableBucketRecord bucket = requireBucket(tableBucketArn);
    requireNamespace(bucket, namespace);
    String name = requireName(request, "name");
    requireTableName("table", name);
    requireIcebergFormat(request.path("format").asString(FORMAT_ICEBERG));
    // Read before anything is stored, like the tags of a table bucket.
    Map<String, String> tags = IcebergJson.toStringMap(request.get("tags"));
    if (tableOf(bucket, namespace, name) != null) {
      throw S3TablesException.conflict("A table named '" + name + "' already exists in the namespace '"
          + namespace + "'.");
    }

    ObjectNode create = icebergCreateTableRequest(name, request.path("metadata").path("iceberg"));
    ObjectNode created = catalog(bucket).createTable(List.of(namespace), create);
    String location = created.path("metadata").path("location").asString(bucket.warehouse());
    String metadataLocation = created.path("metadata-location").asString(null);

    Map<String, String> configuration = new LinkedHashMap<>();
    put(configuration, TableAttributes.ENCRYPTION, request.get("encryptionConfiguration"));
    put(configuration, TableAttributes.STORAGE_CLASS, request.get("storageClassConfiguration"));
    TableAttributes attributes = TableAttributes.created(UUID.randomUUID().toString(), namespace, name, accountId,
        location, metadataLocation, configuration);
    store.putTable(bucket.name(), attributes);
    if (!tags.isEmpty()) {
      store.putTags(tableArn(bucket.name(), attributes.tableId()), tags);
    }

    ObjectNode response = IcebergJson.newObject();
    response.put("tableARN", tableArn(bucket.name(), attributes.tableId()));
    response.put("versionToken", attributes.versionToken());
    return response;
  }

  /**
   * The tables of a table bucket, or of one of its namespaces.
   *
   * @param tableBucketArn the ARN of the table bucket.
   * @param namespace the name of the namespace; {@code null} for every namespace of the table bucket.
   * @param prefix the prefix of the names to answer; {@code null} for all of them.
   * @param continuationToken the token of the previous page; {@code null} for the first page.
   * @param maxTables the largest page to answer; {@code null} for the default.
   * @return a {@code ListTablesResponse}.
   * @throws S3TablesException if the page size is out of range, or the table bucket, or the namespace, doesn't exist.
   */
  public ObjectNode listTables(String tableBucketArn, @Nullable String namespace, @Nullable String prefix,
                               @Nullable String continuationToken, @Nullable Integer maxTables) {
    int limit = pageSize("maxTables", maxTables);
    TableBucketRecord bucket = requireBucket(tableBucketArn);
    if (namespace != null) {
      requireNamespace(bucket, namespace);
    }
    List<TableAttributes> all = new ArrayList<>();
    for (String level : namespace != null ? List.of(namespace) : namespaceNames(bucket)) {
      for (String name : tableNames(bucket, level)) {
        TableAttributes attributes = tableOf(bucket, level, name);
        if (attributes != null) {
          all.add(attributes);
        }
      }
    }
    all.sort(Comparator.comparing(TableAttributes::namespace).thenComparing(TableAttributes::name));

    List<TableAttributes> matching = new ArrayList<>();
    for (TableAttributes table : all) {
      if (prefix != null && !table.name().startsWith(prefix)) {
        continue;
      }
      if (continuationToken != null && listKey(table).compareTo(continuationToken) <= 0) {
        continue;
      }
      matching.add(table);
    }

    ArrayNode tables = IcebergJson.newArray();
    for (int i = 0; i < Math.min(limit, matching.size()); i++) {
      TableAttributes table = matching.get(i);
      ObjectNode summary = IcebergJson.newObject();
      summary.set("namespace", IcebergJson.newArray().add(table.namespace()));
      summary.put("name", table.name());
      summary.put("type", table.type());
      summary.put("tableARN", tableArn(bucket.name(), table.tableId()));
      summary.put("createdAt", timestamp(table.createdAt()));
      summary.put("modifiedAt", timestamp(table.modifiedAt()));
      summary.put("namespaceId", namespaceId(bucket, table.namespace()));
      summary.put("tableBucketId", bucket.tableBucketId());
      tables.add(summary);
    }
    ObjectNode response = IcebergJson.newObject();
    response.set("tables", tables);
    if (matching.size() > limit) {
      response.put("continuationToken", listKey(matching.get(limit - 1)));
    }
    return response;
  }

  /**
   * A table, addressed either by its table bucket, namespace and name, or by its ARN.
   *
   * @param tableBucketArn the ARN of the table bucket; {@code null} if {@code tableArn} is given.
   * @param namespace the name of the namespace; {@code null} if {@code tableArn} is given.
   * @param name the name of the table; {@code null} if {@code tableArn} is given.
   * @param tableArn the ARN of the table; {@code null} if the other three are given.
   * @return a {@code GetTableResponse}.
   * @throws S3TablesException if it doesn't exist, or the request names neither form.
   */
  public ObjectNode getTable(@Nullable String tableBucketArn, @Nullable String namespace, @Nullable String name,
                             @Nullable String tableArn) {
    Located located = locate(tableBucketArn, namespace, name, tableArn);
    TableBucketRecord bucket = located.bucket();
    TableAttributes table = located.table();

    ObjectNode response = IcebergJson.newObject();
    response.put("name", table.name());
    response.put("type", table.type());
    response.put("tableARN", tableArn(bucket.name(), table.tableId()));
    response.set("namespace", IcebergJson.newArray().add(table.namespace()));
    response.put("namespaceId", namespaceId(bucket, table.namespace()));
    response.put("versionToken", table.versionToken());
    if (table.metadataLocation() != null) {
      response.put("metadataLocation", table.metadataLocation());
    }
    response.put("warehouseLocation", table.warehouseLocation());
    response.put("createdAt", timestamp(table.createdAt()));
    response.put("createdBy", table.createdBy());
    response.put("modifiedAt", timestamp(table.modifiedAt()));
    response.put("modifiedBy", table.modifiedBy());
    response.put("ownerAccountId", bucket.ownerAccountId());
    response.put("format", table.format());
    response.put("tableBucketId", bucket.tableBucketId());
    return response;
  }

  /**
   * The metadata file that a table currently is, which is how a client of this API refreshes a table: it reads the
   * location and parses the file itself.
   *
   * @param tableBucketArn the ARN of the table bucket.
   * @param namespace the name of the namespace.
   * @param name the name of the table.
   * @return a {@code GetTableMetadataLocationResponse}.
   * @throws S3TablesException if the table doesn't exist.
   */
  public ObjectNode getTableMetadataLocation(String tableBucketArn, String namespace, String name) {
    Located located = locate(tableBucketArn, namespace, name, null);
    ObjectNode response = IcebergJson.newObject();
    response.put("versionToken", located.table().versionToken());
    if (located.table().metadataLocation() != null) {
      response.put("metadataLocation", located.table().metadataLocation());
    }
    response.put("warehouseLocation", located.table().warehouseLocation());
    return response;
  }

  /**
   * Move a table to a metadata file that the client wrote, which is the commit of this API.
   *
   * <p>The {@code versionToken} of the request is the optimistic lock: it must be the one the client read the table
   * at, or the commit is refused with {@code ConflictException} and the client refreshes and retries. Both locks are
   * taken — the token here, which is claimed first, and the compare-and-set of the catalog under it — so a commit made
   * over the Iceberg REST endpoint of the same table bucket races safely against one made here.
   *
   * @param tableBucketArn the ARN of the table bucket.
   * @param namespace the name of the namespace.
   * @param name the name of the table.
   * @param request an {@code UpdateTableMetadataLocationRequest}: its {@code versionToken} and its
   *     {@code metadataLocation}.
   * @return an {@code UpdateTableMetadataLocationResponse}, at the new version token.
   * @throws S3TablesException if the table doesn't exist, or the token is stale.
   */
  public ObjectNode updateTableMetadataLocation(String tableBucketArn, String namespace, String name,
                                                ObjectNode request) {
    Located located = locate(tableBucketArn, namespace, name, null);
    TableBucketRecord bucket = located.bucket();
    TableAttributes table = located.table();
    String versionToken = requireName(request, "versionToken");
    String metadataLocation = requireName(request, "metadataLocation");
    requireCurrentVersion(table, versionToken);

    // The token is claimed first, so that a second commit that read the same token loses here rather than reaching the
    // catalog; the catalog's own compare-and-set, against the pointer this token was read at, then guards against a
    // commit made over the REST endpoint, which doesn't move the token until the table is next read.
    Claim claim = replaceAtVersion(bucket, table, current -> current.committed(metadataLocation));
    if (claim == null) {
      throw S3TablesException.conflict("The table '" + name + "' changed while this commit was being prepared."
          + " Read it again and retry.");
    }
    TableAttributes updated = claim.after();
    try {
      catalog(bucket).setMetadataLocation(IcebergIdentifier.of(List.of(namespace), name),
          table.metadataLocation(), metadataLocation);
    } catch (RuntimeException e) {
      // The commit didn't land, so the token it claimed is given back rather than left advanced.
      store.replaceTable(bucket.name(), updated, claim.before());
      throw e;
    }

    ObjectNode response = IcebergJson.newObject();
    response.put("name", updated.name());
    response.put("tableARN", tableArn(bucket.name(), updated.tableId()));
    response.set("namespace", IcebergJson.newArray().add(updated.namespace()));
    response.put("versionToken", updated.versionToken());
    response.put("metadataLocation", metadataLocation);
    return response;
  }

  /**
   * Rename a table, or move it to another namespace.
   *
   * @param tableBucketArn the ARN of the table bucket.
   * @param namespace the name of the namespace it is in.
   * @param name the name it has.
   * @param request a {@code RenameTableRequest}: its {@code newNamespaceName}, its {@code newName} and optionally its
   *     {@code versionToken}.
   * @throws S3TablesException if the table doesn't exist, the destination is taken, or the token is stale.
   */
  public void renameTable(String tableBucketArn, String namespace, String name, ObjectNode request) {
    Located located = locate(tableBucketArn, namespace, name, null);
    TableBucketRecord bucket = located.bucket();
    TableAttributes table = located.table();
    // A token of another type fails to be read: ignoring it would skip the check that the client asked for.
    String versionToken = request.hasNonNull("versionToken") ? request.path("versionToken").asString() : null;
    String newNamespace = stringOr(request, "newNamespaceName", namespace);
    String newName = request.hasNonNull("newName") ? requireName(request, "newName") : name;
    requireTableName("table", newName);
    if (newNamespace.equals(namespace) && newName.equals(name)) {
      throw S3TablesException.badRequest("The rename names neither a new namespace nor a new name.");
    }
    requireCurrentVersion(table, versionToken);
    requireNamespace(bucket, newNamespace);
    if (tableOf(bucket, newNamespace, newName) != null) {
      throw S3TablesException.conflict("A table named '" + newName + "' already exists in the namespace '"
          + newNamespace + "'.");
    }
    Claim claim = claimVersion(bucket, table, versionToken);
    TableAttributes claimed = claim.after();

    ObjectNode rename = IcebergJson.newObject();
    rename.set("source", identifierNode(namespace, name));
    rename.set("destination", identifierNode(newNamespace, newName));
    // The catalog's rename is what decides: it refuses a source that moved after it was read. The attributes follow
    // it, the new ones first so that the ID never resolves to nothing, and they replace any that a reader gave the
    // destination meanwhile, so that the table keeps its ARN.
    try {
      catalog(bucket).renameTable(rename, false);
    } catch (RuntimeException e) {
      releaseVersion(bucket, claim);
      throw e;
    }
    store.putTable(bucket.name(), claimed.renamedTo(newNamespace, newName));
    store.removeTableIfSame(bucket.name(), claimed);
  }

  /**
   * Delete a table, and the files it wrote.
   *
   * @param tableBucketArn the ARN of the table bucket.
   * @param namespace the name of the namespace.
   * @param name the name of the table.
   * @param versionToken the token the client read the table at; {@code null} to delete it whatever it is at.
   * @throws S3TablesException if it doesn't exist, or the token is stale.
   */
  public void deleteTable(String tableBucketArn, String namespace, String name, @Nullable String versionToken) {
    Located located = locate(tableBucketArn, namespace, name, null);
    TableBucketRecord bucket = located.bucket();
    TableAttributes table = located.table();
    requireCurrentVersion(table, versionToken);
    Claim claim = claimVersion(bucket, table, versionToken);
    TableAttributes claimed = claim.after();
    // Purged: a table bucket owns the files of its tables, so a deleted table takes its data with it, which is what
    // Amazon does and what keeps a test's storage from filling up with the tables it dropped.
    try {
      catalog(bucket).dropTable(IcebergIdentifier.of(List.of(namespace), name), false, true);
    } catch (RuntimeException e) {
      releaseVersion(bucket, claim);
      throw e;
    }
    store.removeTable(bucket.name(), claimed);
    store.removeTags(tableArn(bucket.name(), table.tableId()));
  }

  /*
   * Tags.
   */

  /**
   * The tags of a table bucket or a table.
   *
   * @param resourceArn the ARN of the resource.
   * @return a {@code ListTagsForResourceResponse}.
   * @throws S3TablesException if the resource doesn't exist.
   */
  public ObjectNode listTagsForResource(String resourceArn) {
    requireResource(resourceArn);
    ObjectNode response = IcebergJson.newObject();
    response.set("tags", IcebergJson.fromStringMap(store.getTags(resourceArn)));
    return response;
  }

  /**
   * Add tags to a table bucket or a table, replacing the values of the keys that are already tagged.
   *
   * @param resourceArn the ARN of the resource.
   * @param request a {@code TagResourceRequest}: its {@code tags}.
   * @throws S3TablesException if the resource doesn't exist.
   */
  public void tagResource(String resourceArn, ObjectNode request) {
    Map<String, String> added = IcebergJson.toStringMap(request.get("tags"));
    updateTags(resourceArn, tags -> tags.putAll(added));
  }

  /**
   * Remove tags from a table bucket or a table.
   *
   * @param resourceArn the ARN of the resource.
   * @param tagKeys the keys to remove.
   * @throws S3TablesException if the resource doesn't exist.
   */
  public void untagResource(String resourceArn, List<String> tagKeys) {
    updateTags(resourceArn, tags -> tagKeys.forEach(tags::remove));
  }

  /**
   * Read, change and write back the tags of a resource, again from the start when a concurrent change got there first,
   * so that neither change is lost.
   */
  private void updateTags(String resourceArn, Consumer<Map<String, String>> change) {
    while (true) {
      requireResource(resourceArn);
      Map<String, String> current = store.getTags(resourceArn);
      Map<String, String> updated = new LinkedHashMap<>(current);
      change.accept(updated);
      if (store.replaceTags(resourceArn, current, updated)) {
        return;
      }
    }
  }

  /*
   * The Iceberg REST endpoint of a table bucket.
   */

  /**
   * The Iceberg catalog of a table bucket, which its
   * <a href="https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-tables-integrating-open-source.html">Iceberg
   * REST endpoint</a> serves: an engine configured with the ARN of a table bucket as its warehouse reaches the tables
   * of that table bucket, the same ones this API creates.
   *
   * @param warehouse the warehouse the client named: the ARN of a table bucket, or its name.
   * @return the catalog; {@code null} if no table bucket of that name or ARN exists, which leaves the request to the
   *     catalog that the service serves by default.
   */
  @Nullable
  public IcebergCatalogService catalogOfWarehouse(@Nullable String warehouse) {
    String name = tableBucketNameOf(warehouse);
    if (name == null) {
      return null;
    }
    TableBucketRecord record = store.getBucket(name);
    return record == null ? null : catalog(record);
  }

  /**
   * The name of the table bucket that a warehouse names, whether it named it by ARN or by name.
   *
   * @param warehouse the warehouse; {@code null} for none.
   * @return the name of the table bucket; {@code null} if the warehouse names none that exists, e.g. because it is an
   *     {@code s3://} location, or the ARN of a table bucket this service doesn't have.
   */
  @Nullable
  public String tableBucketNameOf(@Nullable String warehouse) {
    if (warehouse == null || warehouse.isBlank()) {
      return null;
    }
    String name;
    if (S3TablesArn.isArn(warehouse)) {
      try {
        name = S3TablesArn.parseBucket(warehouse).bucket();
      } catch (S3TablesException _) {
        return null;
      }
    } else {
      name = warehouse;
    }
    return store.getBucket(name) != null ? name : null;
  }

  /**
   * The ARN of a table bucket of this service.
   *
   * @param name the name of the table bucket.
   * @return the ARN.
   */
  public String bucketArn(String name) {
    return S3TablesArn.ofBucket(region, accountId, name).toString();
  }

  /**
   * Forget the catalogs that were opened, which a reset of an {@code IN_MEMORY} service does: the maps they hold were
   * cleared, and a catalog opened again reads the maps as the reset left them.
   */
  public void forgetCatalogs() {
    catalogs.clear();
  }

  /*
   * Encryption, storage class, policies, maintenance, metrics, replication and record expiration.
   *
   * LocalS3 runs none of this: there is nothing to encrypt against, no tier to move to, no policy to enforce and no
   * compaction to schedule in a service that exists so that a test doesn't have to reach a real one. What matters is
   * that a client that configures these gets its configuration back rather than an error, so that the code path under
   * test — which usually sets a configuration on the way to doing something else — runs through.
   */

  /**
   * Store the encryption configuration of a table bucket.
   *
   * @param tableBucketArn the ARN of the table bucket.
   * @param request a {@code PutTableBucketEncryptionRequest}.
   * @throws S3TablesException if the table bucket doesn't exist.
   */
  public void putTableBucketEncryption(String tableBucketArn, ObjectNode request) {
    String configuration = requireObject(request, "encryptionConfiguration");
    updateBucket(tableBucketArn, bucket -> bucket.with(TableBucketRecord.ENCRYPTION, configuration));
  }

  /**
   * The encryption configuration of a table bucket.
   *
   * @param tableBucketArn the ARN of the table bucket.
   * @return a {@code GetTableBucketEncryptionResponse}.
   * @throws S3TablesException if the table bucket doesn't exist.
   */
  public ObjectNode getTableBucketEncryption(String tableBucketArn) {
    TableBucketRecord bucket = requireBucket(tableBucketArn);
    ObjectNode response = IcebergJson.newObject();
    response.set("encryptionConfiguration", document(bucket.get(TableBucketRecord.ENCRYPTION), defaultEncryption()));
    return response;
  }

  /**
   * Remove the encryption configuration of a table bucket, which leaves it at the default.
   *
   * @param tableBucketArn the ARN of the table bucket.
   * @throws S3TablesException if the table bucket doesn't exist.
   */
  public void deleteTableBucketEncryption(String tableBucketArn) {
    updateBucket(tableBucketArn, bucket -> bucket.with(TableBucketRecord.ENCRYPTION, null));
  }

  /**
   * The encryption configuration of a table: its own, or the one of its table bucket.
   *
   * @param tableBucketArn the ARN of the table bucket.
   * @param namespace the name of the namespace.
   * @param name the name of the table.
   * @return a {@code GetTableEncryptionResponse}.
   * @throws S3TablesException if the table doesn't exist.
   */
  public ObjectNode getTableEncryption(String tableBucketArn, String namespace, String name) {
    Located located = locate(tableBucketArn, namespace, name, null);
    String configuration = located.table().get(TableAttributes.ENCRYPTION) != null
        ? located.table().get(TableAttributes.ENCRYPTION) : located.bucket().get(TableBucketRecord.ENCRYPTION);
    ObjectNode response = IcebergJson.newObject();
    response.set("encryptionConfiguration", document(configuration, defaultEncryption()));
    return response;
  }

  /**
   * Store the storage class configuration of a table bucket.
   *
   * @param tableBucketArn the ARN of the table bucket.
   * @param request a {@code PutTableBucketStorageClassRequest}.
   * @throws S3TablesException if the table bucket doesn't exist.
   */
  public void putTableBucketStorageClass(String tableBucketArn, ObjectNode request) {
    String configuration = requireObject(request, "storageClassConfiguration");
    updateBucket(tableBucketArn, bucket -> bucket.with(TableBucketRecord.STORAGE_CLASS, configuration));
  }

  /**
   * The storage class configuration of a table bucket.
   *
   * @param tableBucketArn the ARN of the table bucket.
   * @return a {@code GetTableBucketStorageClassResponse}.
   * @throws S3TablesException if the table bucket doesn't exist.
   */
  public ObjectNode getTableBucketStorageClass(String tableBucketArn) {
    TableBucketRecord bucket = requireBucket(tableBucketArn);
    ObjectNode response = IcebergJson.newObject();
    response.set("storageClassConfiguration",
        document(bucket.get(TableBucketRecord.STORAGE_CLASS), defaultStorageClass()));
    return response;
  }

  /**
   * The storage class configuration of a table: its own, or the one of its table bucket.
   *
   * @param tableBucketArn the ARN of the table bucket.
   * @param namespace the name of the namespace.
   * @param name the name of the table.
   * @return a {@code GetTableStorageClassResponse}.
   * @throws S3TablesException if the table doesn't exist.
   */
  public ObjectNode getTableStorageClass(String tableBucketArn, String namespace, String name) {
    Located located = locate(tableBucketArn, namespace, name, null);
    String configuration = located.table().get(TableAttributes.STORAGE_CLASS) != null
        ? located.table().get(TableAttributes.STORAGE_CLASS) : located.bucket().get(TableBucketRecord.STORAGE_CLASS);
    ObjectNode response = IcebergJson.newObject();
    response.set("storageClassConfiguration", document(configuration, defaultStorageClass()));
    return response;
  }

  /**
   * Store the resource policy of a table bucket.
   *
   * @param tableBucketArn the ARN of the table bucket.
   * @param request a {@code PutTableBucketPolicyRequest}: its {@code resourcePolicy}.
   * @throws S3TablesException if the table bucket doesn't exist.
   */
  public void putTableBucketPolicy(String tableBucketArn, ObjectNode request) {
    String policy = requireName(request, "resourcePolicy");
    updateBucket(tableBucketArn, bucket -> bucket.with(TableBucketRecord.POLICY, policy));
  }

  /**
   * The resource policy of a table bucket.
   *
   * @param tableBucketArn the ARN of the table bucket.
   * @return a {@code GetTableBucketPolicyResponse}.
   * @throws S3TablesException if the table bucket doesn't exist, or holds no policy.
   */
  public ObjectNode getTableBucketPolicy(String tableBucketArn) {
    TableBucketRecord bucket = requireBucket(tableBucketArn);
    String policy = bucket.get(TableBucketRecord.POLICY);
    if (policy == null) {
      throw S3TablesException.notFound("The table bucket '" + bucket.name() + "' has no resource policy.");
    }
    ObjectNode response = IcebergJson.newObject();
    response.put("resourcePolicy", policy);
    return response;
  }

  /**
   * Remove the resource policy of a table bucket.
   *
   * @param tableBucketArn the ARN of the table bucket.
   * @throws S3TablesException if the table bucket doesn't exist.
   */
  public void deleteTableBucketPolicy(String tableBucketArn) {
    updateBucket(tableBucketArn, bucket -> bucket.with(TableBucketRecord.POLICY, null));
  }

  /**
   * Store the resource policy of a table.
   *
   * @param tableBucketArn the ARN of the table bucket.
   * @param namespace the name of the namespace.
   * @param name the name of the table.
   * @param request a {@code PutTablePolicyRequest}: its {@code resourcePolicy}.
   * @throws S3TablesException if the table doesn't exist.
   */
  public void putTablePolicy(String tableBucketArn, String namespace, String name, ObjectNode request) {
    String policy = requireName(request, "resourcePolicy");
    updateTable(() -> locate(tableBucketArn, namespace, name, null),
        table -> table.with(TableAttributes.POLICY, policy));
  }

  /**
   * The resource policy of a table.
   *
   * @param tableBucketArn the ARN of the table bucket.
   * @param namespace the name of the namespace.
   * @param name the name of the table.
   * @return a {@code GetTablePolicyResponse}.
   * @throws S3TablesException if the table doesn't exist, or holds no policy.
   */
  public ObjectNode getTablePolicy(String tableBucketArn, String namespace, String name) {
    Located located = locate(tableBucketArn, namespace, name, null);
    String policy = located.table().get(TableAttributes.POLICY);
    if (policy == null) {
      throw S3TablesException.notFound("The table '" + name + "' has no resource policy.");
    }
    ObjectNode response = IcebergJson.newObject();
    response.put("resourcePolicy", policy);
    return response;
  }

  /**
   * Remove the resource policy of a table.
   *
   * @param tableBucketArn the ARN of the table bucket.
   * @param namespace the name of the namespace.
   * @param name the name of the table.
   * @throws S3TablesException if the table doesn't exist.
   */
  public void deleteTablePolicy(String tableBucketArn, String namespace, String name) {
    updateTable(() -> locate(tableBucketArn, namespace, name, null), table -> table.with(TableAttributes.POLICY, null));
  }

  /**
   * Store one maintenance configuration of a table bucket.
   *
   * @param tableBucketArn the ARN of the table bucket.
   * @param type the type of maintenance, which is {@code icebergUnreferencedFileRemoval}.
   * @param request a {@code PutTableBucketMaintenanceConfigurationRequest}: its {@code value}.
   * @throws S3TablesException if the table bucket doesn't exist, or the type isn't one of the API.
   */
  public void putTableBucketMaintenanceConfiguration(String tableBucketArn, String type, ObjectNode request) {
    requireBucket(tableBucketArn);
    if (!BUCKET_MAINTENANCE_TYPE.equals(type)) {
      throw S3TablesException.invalidValue("type", type, List.of(BUCKET_MAINTENANCE_TYPE));
    }
    String value = requireObject(request, "value");
    updateBucket(tableBucketArn, bucket -> bucket.with(TableBucketRecord.maintenance(type), value));
  }

  /**
   * The maintenance configuration of a table bucket.
   *
   * <p>LocalS3 removes no files: what is answered is what was stored, or the defaults of a table bucket that never had
   * a configuration stored on it.
   *
   * @param tableBucketArn the ARN of the table bucket.
   * @return a {@code GetTableBucketMaintenanceConfigurationResponse}.
   * @throws S3TablesException if the table bucket doesn't exist.
   */
  public ObjectNode getTableBucketMaintenanceConfiguration(String tableBucketArn) {
    TableBucketRecord bucket = requireBucket(tableBucketArn);
    ObjectNode configuration = IcebergJson.newObject();
    configuration.set(BUCKET_MAINTENANCE_TYPE,
        document(bucket.get(TableBucketRecord.maintenance(BUCKET_MAINTENANCE_TYPE)),
            maintenanceValue(BUCKET_MAINTENANCE_TYPE, "unreferencedDays", 3, "nonCurrentDays", 10)));
    ObjectNode response = IcebergJson.newObject();
    response.put("tableBucketARN", bucketArn(bucket.name()));
    response.set("configuration", configuration);
    return response;
  }

  /**
   * Store one maintenance configuration of a table.
   *
   * @param tableBucketArn the ARN of the table bucket.
   * @param namespace the name of the namespace.
   * @param name the name of the table.
   * @param type the type of maintenance: {@code icebergCompaction} or {@code icebergSnapshotManagement}.
   * @param request a {@code PutTableMaintenanceConfigurationRequest}: its {@code value}.
   * @throws S3TablesException if the table doesn't exist, or the type isn't one of the API.
   */
  public void putTableMaintenanceConfiguration(String tableBucketArn, String namespace, String name, String type,
                                               ObjectNode request) {
    locate(tableBucketArn, namespace, name, null);
    if (!TABLE_MAINTENANCE_TYPES.contains(type)) {
      throw S3TablesException.invalidValue("type", type, TABLE_MAINTENANCE_TYPES);
    }
    String value = requireObject(request, "value");
    updateTable(() -> locate(tableBucketArn, namespace, name, null),
        table -> table.with(TableAttributes.maintenance(type), value));
  }

  /**
   * The maintenance configuration of a table.
   *
   * @param tableBucketArn the ARN of the table bucket.
   * @param namespace the name of the namespace.
   * @param name the name of the table.
   * @return a {@code GetTableMaintenanceConfigurationResponse}.
   * @throws S3TablesException if the table doesn't exist.
   */
  public ObjectNode getTableMaintenanceConfiguration(String tableBucketArn, String namespace, String name) {
    Located located = locate(tableBucketArn, namespace, name, null);
    TableAttributes table = located.table();
    ObjectNode configuration = IcebergJson.newObject();
    configuration.set("icebergCompaction",
        document(table.get(TableAttributes.maintenance("icebergCompaction")),
            maintenanceValue("icebergCompaction", "targetFileSizeMB", 512, null, 0)));
    configuration.set("icebergSnapshotManagement",
        document(table.get(TableAttributes.maintenance("icebergSnapshotManagement")),
            maintenanceValue("icebergSnapshotManagement", "minSnapshotsToKeep", 1, "maxSnapshotAgeHours", 120)));
    ObjectNode response = IcebergJson.newObject();
    response.put("tableARN", tableArn(located.bucket().name(), table.tableId()));
    response.set("configuration", configuration);
    return response;
  }

  /**
   * The status of the maintenance jobs of a table, which LocalS3 never runs: every job is answered as not yet run, so
   * that a client that polls for one gets a well-formed answer rather than an error.
   *
   * @param tableBucketArn the ARN of the table bucket.
   * @param namespace the name of the namespace.
   * @param name the name of the table.
   * @return a {@code GetTableMaintenanceJobStatusResponse}.
   * @throws S3TablesException if the table doesn't exist.
   */
  public ObjectNode getTableMaintenanceJobStatus(String tableBucketArn, String namespace, String name) {
    Located located = locate(tableBucketArn, namespace, name, null);
    ObjectNode status = IcebergJson.newObject();
    for (String job : List.of("icebergCompaction", "icebergSnapshotManagement", BUCKET_MAINTENANCE_TYPE)) {
      ObjectNode value = IcebergJson.newObject();
      value.put("status", "Not_Yet_Run");
      status.set(job, value);
    }
    ObjectNode response = IcebergJson.newObject();
    response.put("tableARN", tableArn(located.bucket().name(), located.table().tableId()));
    response.set("status", status);
    return response;
  }

  /**
   * Store the metrics configuration of a table bucket, which is an ID and nothing else.
   *
   * @param tableBucketArn the ARN of the table bucket.
   * @throws S3TablesException if the table bucket doesn't exist.
   */
  public void putTableBucketMetricsConfiguration(String tableBucketArn) {
    String metricsId = UUID.randomUUID().toString();
    updateBucket(tableBucketArn, bucket -> bucket.with(TableBucketRecord.METRICS_ID, metricsId));
  }

  /**
   * The metrics configuration of a table bucket.
   *
   * @param tableBucketArn the ARN of the table bucket.
   * @return a {@code GetTableBucketMetricsConfigurationResponse}.
   * @throws S3TablesException if the table bucket doesn't exist.
   */
  public ObjectNode getTableBucketMetricsConfiguration(String tableBucketArn) {
    TableBucketRecord bucket = requireBucket(tableBucketArn);
    ObjectNode response = IcebergJson.newObject();
    response.put("tableBucketARN", bucketArn(bucket.name()));
    if (bucket.get(TableBucketRecord.METRICS_ID) != null) {
      response.put("id", bucket.get(TableBucketRecord.METRICS_ID));
    }
    return response;
  }

  /**
   * Remove the metrics configuration of a table bucket.
   *
   * @param tableBucketArn the ARN of the table bucket.
   * @throws S3TablesException if the table bucket doesn't exist.
   */
  public void deleteTableBucketMetricsConfiguration(String tableBucketArn) {
    updateBucket(tableBucketArn, bucket -> bucket.with(TableBucketRecord.METRICS_ID, null));
  }

  /**
   * Store the record expiration configuration of a table.
   *
   * @param tableArn the ARN of the table.
   * @param request a {@code PutTableRecordExpirationConfigurationRequest}: its {@code value}.
   * @throws S3TablesException if the table doesn't exist.
   */
  public void putTableRecordExpirationConfiguration(String tableArn, ObjectNode request) {
    String value = requireObject(request, "value");
    updateTable(() -> locate(null, null, null, tableArn),
        table -> table.with(TableAttributes.RECORD_EXPIRATION, value));
  }

  /**
   * The record expiration configuration of a table.
   *
   * @param tableArn the ARN of the table.
   * @return a {@code GetTableRecordExpirationConfigurationResponse}.
   * @throws S3TablesException if the table doesn't exist.
   */
  public ObjectNode getTableRecordExpirationConfiguration(String tableArn) {
    Located located = locate(null, null, null, tableArn);
    ObjectNode disabled = IcebergJson.newObject();
    disabled.put("status", "disabled");
    ObjectNode response = IcebergJson.newObject();
    response.set("configuration", document(located.table().get(TableAttributes.RECORD_EXPIRATION), disabled));
    return response;
  }

  /**
   * The status of the record expiration job of a table, which LocalS3 never runs.
   *
   * @param tableArn the ARN of the table.
   * @return a {@code GetTableRecordExpirationJobStatusResponse}.
   * @throws S3TablesException if the table doesn't exist.
   */
  public ObjectNode getTableRecordExpirationJobStatus(String tableArn) {
    locate(null, null, null, tableArn);
    ObjectNode response = IcebergJson.newObject();
    response.put("status", "NotYetRun");
    return response;
  }

  /**
   * Store the replication configuration of a table bucket, which LocalS3 replicates nothing by.
   *
   * @param tableBucketArn the ARN of the table bucket.
   * @param versionToken the token the client read the configuration at; {@code null} for the first one.
   * @param request a {@code PutTableBucketReplicationRequest}: its {@code configuration}.
   * @return a {@code PutTableBucketReplicationResponse}.
   * @throws S3TablesException if the table bucket doesn't exist, or the token is stale.
   */
  public ObjectNode putTableBucketReplication(String tableBucketArn, @Nullable String versionToken,
                                              ObjectNode request) {
    String configuration = requireObject(request, "configuration");
    String token = S3TablesVersionTokens.next();
    // The token is checked against each read of the retry, so a change that lands meanwhile makes this one lose.
    updateBucket(tableBucketArn, bucket -> {
      String current = bucket.get(TableBucketRecord.REPLICATION_VERSION);
      if (versionToken != null && !versionToken.isBlank() && !versionToken.equals(current)) {
        throw S3TablesException.conflict("The version token of the request is not the current one of the replication"
            + " configuration of the table bucket '" + bucket.name() + "'.");
      }
      return bucket.with(TableBucketRecord.REPLICATION, configuration)
          .with(TableBucketRecord.REPLICATION_VERSION, token);
    });
    ObjectNode response = IcebergJson.newObject();
    response.put("versionToken", token);
    response.put("status", "enabled");
    return response;
  }

  /**
   * The replication configuration of a table bucket.
   *
   * @param tableBucketArn the ARN of the table bucket.
   * @return a {@code GetTableBucketReplicationResponse}.
   * @throws S3TablesException if the table bucket doesn't exist, or holds no configuration.
   */
  public ObjectNode getTableBucketReplication(String tableBucketArn) {
    TableBucketRecord bucket = requireBucket(tableBucketArn);
    String configuration = bucket.get(TableBucketRecord.REPLICATION);
    if (configuration == null) {
      throw S3TablesException.notFound("The table bucket '" + bucket.name() + "' has no replication configuration.");
    }
    ObjectNode response = IcebergJson.newObject();
    response.put("versionToken", bucket.get(TableBucketRecord.REPLICATION_VERSION));
    response.set("configuration", IcebergJson.read(configuration));
    return response;
  }

  /**
   * Remove the replication configuration of a table bucket.
   *
   * @param tableBucketArn the ARN of the table bucket.
   * @throws S3TablesException if the table bucket doesn't exist.
   */
  public void deleteTableBucketReplication(String tableBucketArn) {
    updateBucket(tableBucketArn, bucket -> bucket.with(TableBucketRecord.REPLICATION, null)
        .with(TableBucketRecord.REPLICATION_VERSION, null));
  }

  /**
   * Store the replication configuration of a table, which LocalS3 replicates nothing by.
   *
   * @param tableArn the ARN of the table.
   * @param versionToken the token the client read the table at; {@code null} to store it whatever it is at.
   * @param request a {@code PutTableReplicationRequest}: its {@code configuration}.
   * @return a {@code PutTableReplicationResponse}.
   * @throws S3TablesException if the table doesn't exist, or the token is stale.
   */
  public ObjectNode putTableReplication(String tableArn, @Nullable String versionToken, ObjectNode request) {
    String configuration = requireObject(request, "configuration");
    TableAttributes updated = updateTable(() -> locate(null, null, null, tableArn), table -> {
      requireCurrentVersion(table, versionToken);
      return table.withReplication(configuration);
    });
    ObjectNode response = IcebergJson.newObject();
    response.put("versionToken", updated.versionToken());
    response.put("status", "enabled");
    return response;
  }

  /**
   * The replication configuration of a table.
   *
   * @param tableArn the ARN of the table.
   * @return a {@code GetTableReplicationResponse}.
   * @throws S3TablesException if the table doesn't exist, or holds no configuration.
   */
  public ObjectNode getTableReplication(String tableArn) {
    Located located = locate(null, null, null, tableArn);
    String configuration = located.table().get(TableAttributes.REPLICATION);
    if (configuration == null) {
      throw S3TablesException.notFound("The table '" + located.table().name()
          + "' has no replication configuration.");
    }
    ObjectNode response = IcebergJson.newObject();
    response.put("versionToken", located.table().versionToken());
    response.set("configuration", IcebergJson.read(configuration));
    return response;
  }

  /**
   * Remove the replication configuration of a table.
   *
   * @param tableArn the ARN of the table.
   * @param versionToken the token the client read the table at; {@code null} to remove it whatever it is at.
   * @throws S3TablesException if the table doesn't exist, or the token is stale.
   */
  public void deleteTableReplication(String tableArn, @Nullable String versionToken) {
    updateTable(() -> locate(null, null, null, tableArn), table -> {
      requireCurrentVersion(table, versionToken);
      return table.withReplication(null);
    });
  }

  /**
   * The replication status of a table, which is empty: LocalS3 replicates nothing, so no destination has a status.
   *
   * @param tableArn the ARN of the table.
   * @return a {@code GetTableReplicationStatusResponse}.
   * @throws S3TablesException if the table doesn't exist.
   */
  public ObjectNode getTableReplicationStatus(String tableArn) {
    Located located = locate(null, null, null, tableArn);
    ObjectNode response = IcebergJson.newObject();
    response.put("sourceTableArn", tableArn(located.bucket().name(), located.table().tableId()));
    response.set("destinations", IcebergJson.newArray());
    return response;
  }

  /*
   * The pieces the operations are built from.
   */

  /**
   * Build the {@code CreateTableRequest} of the Iceberg REST protocol from the {@code IcebergMetadata} of an S3 Tables
   * {@code CreateTable}, which is the same table described in another shape: {@code sourceId} for {@code source-id},
   * {@code writeOrder} for {@code write-order}, and so on.
   *
   * <p>A request that carries no metadata gets an empty schema. That is not a degenerate table: it is exactly what the
   * {@code s3-tables-catalog} library creates before it writes the real metadata itself and commits it with
   * {@code UpdateTableMetadataLocation}, and a table that always has a metadata file is a table the Iceberg REST
   * endpoint of the same table bucket can load at any point.
   */
  private static ObjectNode icebergCreateTableRequest(String name, JsonNode metadata) {
    ObjectNode request = IcebergJson.newObject();
    request.put("name", name);
    request.set("schema", icebergSchema(metadata));
    JsonNode partitionSpec = metadata.path("partitionSpec");
    if (!isLeftOut(partitionSpec)) {
      request.set("partition-spec", icebergPartitionSpec(partitionSpec));
    }
    JsonNode writeOrder = metadata.path("writeOrder");
    if (!isLeftOut(writeOrder)) {
      request.set("write-order", icebergSortOrder(writeOrder));
    }
    if (metadata.hasNonNull("properties")) {
      request.set("properties", metadata.path("properties").deepCopy());
    }
    return request;
  }

  /**
   * The Iceberg schema of the {@code schema} or the {@code schemaV2} of an {@code IcebergMetadata}. The fields of a
   * {@code schema} carry their type as a string and may leave their ID out; the fields of a {@code schemaV2} carry a
   * type that may itself be a struct, a list or a map, and are passed through as they came. The IDs are re-assigned
   * by the catalog either way, see {@code com.robothy.s3.core.iceberg.FreshSchemaIds}.
   *
   * <p>A field without an ID is given its position, unless another field of the schema already holds that ID, in
   * which case it gets the next one that none does: a partition or a sort field names its column by ID, and an ID
   * that two fields shared would point it at the wrong one. See {@code docs/data-tools.md#limits-1}.
   */
  private static ObjectNode icebergSchema(JsonNode metadata) {
    ObjectNode schema = IcebergJson.newObject();
    schema.put("type", "struct");
    ArrayNode fields = IcebergJson.newArray();
    JsonNode source = metadata.get(metadata.hasNonNull("schemaV2") ? "schemaV2" : "schema");
    int position = 1;
    if (source != null && !source.isNull()) {
      requireFields(source, "schema");
      Set<Integer> taken = new HashSet<>();
      for (JsonNode field : source.path("fields")) {
        JsonNode id = field.get("id");
        if (id != null && !id.isNull()) {
          taken.add(id.asInt());
        }
      }
      for (JsonNode field : source.path("fields")) {
        ObjectNode converted = IcebergJson.newObject();
        JsonNode id = field.get("id");
        if (id != null && !id.isNull()) {
          converted.put("id", id.asInt());
        } else {
          int assigned = position;
          while (!taken.add(assigned)) {
            assigned++;
          }
          converted.put("id", assigned);
        }
        converted.put("name", requireFieldName(field));
        converted.set("type", requireFieldType(field));
        converted.put("required", field.hasNonNull("required") && field.path("required").asBoolean());
        if (field.hasNonNull("doc")) {
          converted.put("doc", field.path("doc").asString());
        }
        fields.add(converted);
        position++;
      }
      if (source.hasNonNull("identifierFieldIds")) {
        schema.set("identifier-field-ids", source.path("identifierFieldIds").deepCopy());
      }
    }
    schema.set("fields", fields);
    return schema;
  }

  /**
   * Whether a request has no partition spec or no write order. One without {@code fields} is the same as none, like in a
   * request of the Iceberg REST protocol.
   */
  private static boolean isLeftOut(JsonNode node) {
    return node.isMissingNode() || node.isNull() || node.isObject() && !node.hasNonNull("fields");
  }

  /**
   * Check that the {@code fields} of a schema, a partition spec or a write order are a list of objects. What each of
   * them holds is checked by the catalog, once it is converted.
   */
  private static void requireFields(JsonNode node, String what) {
    JsonNode fields = node.path("fields");
    boolean valid = fields.isArray();
    for (JsonNode field : fields) {
      valid &= field.isObject();
    }
    if (!valid) {
      throw S3TablesException.badRequest("The " + what + " must have fields, which is a list of objects.");
    }
  }

  /**
   * A string that has a default, which stands for one that is left out, but not for a value of another type: that fails
   * to be read, rather than being replaced without a sign of it.
   */
  private static String stringOr(JsonNode node, String field, String fallback) {
    return node.hasNonNull(field) ? node.path(field).asString() : fallback;
  }

  private static String requireFieldName(JsonNode field) {
    String name = field.path("name").asString(null);
    if (name == null || name.isBlank()) {
      throw S3TablesException.badRequest("Every field of the schema must have a name.");
    }
    return name;
  }

  private static JsonNode requireFieldType(JsonNode field) {
    JsonNode type = field.get("type");
    if (type == null || type.isNull()) {
      throw S3TablesException.badRequest("Every field of the schema must have a type.");
    }
    return type.deepCopy();
  }

  private static ObjectNode icebergPartitionSpec(JsonNode spec) {
    requireFields(spec, "partitionSpec");
    ObjectNode converted = IcebergJson.newObject();
    converted.put("spec-id", spec.path("specId").asInt(0));
    ArrayNode fields = IcebergJson.newArray();
    for (JsonNode field : spec.path("fields")) {
      ObjectNode partitionField = IcebergJson.newObject();
      if (field.hasNonNull("sourceId")) {
        partitionField.put("source-id", field.path("sourceId").asInt());
      }
      // Left to the catalog if the request has none, since a later field may hold the one that would be next.
      if (field.hasNonNull("fieldId")) {
        partitionField.put("field-id", field.path("fieldId").asInt());
      }
      partitionField.put("name", stringOr(field, "name", ""));
      partitionField.put("transform", stringOr(field, "transform", "identity"));
      fields.add(partitionField);
    }
    converted.set("fields", fields);
    return converted;
  }

  private static ObjectNode icebergSortOrder(JsonNode order) {
    requireFields(order, "writeOrder");
    ObjectNode converted = IcebergJson.newObject();
    converted.put("order-id", order.path("orderId").asInt(1));
    ArrayNode fields = IcebergJson.newArray();
    for (JsonNode field : order.path("fields")) {
      ObjectNode sortField = IcebergJson.newObject();
      if (field.hasNonNull("sourceId")) {
        sortField.put("source-id", field.path("sourceId").asInt());
      }
      sortField.put("transform", stringOr(field, "transform", "identity"));
      sortField.put("direction", stringOr(field, "direction", "asc"));
      sortField.put("null-order", stringOr(field, "nullOrder", "nulls-first"));
      fields.add(sortField);
    }
    converted.set("fields", fields);
    return converted;
  }

  /**
   * The table bucket of an ARN.
   *
   * @throws S3TablesException if the ARN names no table bucket of this service.
   */
  private TableBucketRecord requireBucket(String tableBucketArn) {
    S3TablesArn arn = S3TablesArn.parseBucket(tableBucketArn);
    TableBucketRecord record = store.getBucket(arn.bucket());
    if (record == null) {
      throw S3TablesException.notFound("No table bucket named '" + arn.bucket() + "'.");
    }
    return record;
  }

  /**
   * Check that a namespace exists, which the Iceberg catalog of the table bucket is the truth about.
   *
   * @throws S3TablesException if it doesn't.
   */
  private void requireNamespace(TableBucketRecord bucket, String namespace) {
    if (!catalog(bucket).namespaceExists(List.of(namespace))) {
      throw S3TablesException.notFound("No namespace named '" + namespace + "' in the table bucket '"
          + bucket.name() + "'.");
    }
  }

  /**
   * The namespaces of a table bucket, in order, read from its catalog: whichever of the two protocols created one, it
   * is there.
   */
  private List<String> namespaceNames(TableBucketRecord bucket) {
    List<String> names = new ArrayList<>();
    for (JsonNode levels : catalog(bucket).listNamespaces(List.of()).path("namespaces")) {
      if (levels.isArray() && !levels.isEmpty()) {
        names.add(levels.get(0).asString());
      }
    }
    names.sort(Comparator.naturalOrder());
    return names;
  }

  /**
   * The tables of a namespace of a table bucket, read from its catalog. Views are not among them: the S3 Tables API has
   * no views, and one created over the Iceberg REST endpoint is left to that endpoint.
   */
  private List<String> tableNames(TableBucketRecord bucket, String namespace) {
    List<String> names = new ArrayList<>();
    for (JsonNode identifier : catalog(bucket).listTables(List.of(namespace), false).path("identifiers")) {
      String name = identifier.path("name").asString(null);
      if (name != null) {
        names.add(name);
      }
    }
    return names;
  }

  /**
   * The attributes of a table of a table bucket, given to it if it has none.
   *
   * <p>A table that was created over the Iceberg REST endpoint of the table bucket is in the catalog but has no ID, no
   * version token and no timestamps, because nothing of this API created it. It is given them the first time this API
   * is asked about it, and keeps them: so the table an engine created is a table this API can then address by ARN,
   * commit to and delete, rather than one it claims never existed.
   *
   * @return the attributes; {@code null} if the catalog holds no such table.
   */
  @Nullable
  private TableAttributes tableOf(TableBucketRecord bucket, String namespace, String name) {
    TableAttributes stored = store.getTable(bucket.name(), namespace, name);
    if (stored != null) {
      return inCatalog(bucket, stored);
    }
    IcebergIdentifier identifier = IcebergIdentifier.of(List.of(namespace), name);
    IcebergCatalogService catalog = catalog(bucket);
    if (!catalog.tableExists(identifier, false)) {
      return null;
    }
    String location = catalog.locationOf(identifier);
    TableAttributes created = TableAttributes.created(UUID.randomUUID().toString(), namespace, name, accountId,
        location != null ? location : bucket.warehouse(), catalog.metadataLocationOf(identifier), Map.of());
    if (store.putTableIfAbsent(bucket.name(), created)) {
      return created;
    }
    // Another request gave it its attributes first; those are the ones that count, so that its ARN is stable.
    TableAttributes raced = store.getTable(bucket.name(), namespace, name);
    return raced != null ? raced : created;
  }

  /**
   * Stored attributes of a table, if the catalog still holds the table; forgotten, with its tags, if it doesn't.
   *
   * <p>A drop or a rename over the Iceberg REST endpoint doesn't pass through this API, so the attributes of the table
   * outlive it. Kept, they would answer for a table that is gone and refuse a new one under the name.
   *
   * @return the attributes; {@code null} if the table is gone.
   */
  @Nullable
  private TableAttributes inCatalog(TableBucketRecord bucket, TableAttributes stored) {
    if (catalog(bucket).tableExists(IcebergIdentifier.of(List.of(stored.namespace()), stored.name()), false)) {
      return stored;
    }
    // The ID is still indexed if a RenameTable of this API moved the attributes to the new name meanwhile; the tags
    // are then the renamed table's.
    if (store.removeTableIfSame(bucket.name(), stored) && store.getTableById(bucket.name(), stored.tableId()) == null) {
      store.removeTags(tableArn(bucket.name(), stored.tableId()));
    }
    return null;
  }

  /**
   * The attributes of a table at the metadata file its catalog now points at.
   *
   * <p>A commit made over the Iceberg REST endpoint moves that pointer without going through this API, so the version
   * token this API vends has to follow it: the token is drawn again here, which is what makes a client that is still
   * holding the token from before that commit lose its next {@code UpdateTableMetadataLocation} instead of silently
   * overwriting the commit it never saw.
   */
  private TableAttributes atCurrentMetadata(TableBucketRecord bucket, TableAttributes table) {
    String current = metadataLocation(bucket, table);
    if (current == null || current.equals(table.metadataLocation())) {
      return table;
    }
    TableAttributes committed = table.committed(current);
    if (store.replaceTable(bucket.name(), table, committed)) {
      return committed;
    }
    TableAttributes raced = store.getTable(bucket.name(), table.namespace(), table.name());
    return raced != null ? raced : committed;
  }

  /**
   * The table that a request addresses, either by table bucket, namespace and name, or by ARN, with the table bucket
   * it is in, and at the metadata file its catalog currently points at.
   *
   * @throws S3TablesException if the request names neither form, or names nothing that exists.
   */
  private Located locate(@Nullable String tableBucketArn, @Nullable String namespace, @Nullable String name,
                         @Nullable String tableArn) {
    if (tableArn != null && !tableArn.isBlank()) {
      S3TablesArn arn = S3TablesArn.parseTable(tableArn);
      TableBucketRecord bucket = store.getBucket(arn.bucket());
      if (bucket == null) {
        throw S3TablesException.notFound("No table bucket named '" + arn.bucket() + "'.");
      }
      TableAttributes table = store.getTableById(bucket.name(), arn.tableId());
      if (table != null) {
        table = inCatalog(bucket, table);
      }
      if (table == null) {
        throw S3TablesException.notFound("No table of the ARN " + tableArn + ".");
      }
      return new Located(bucket, atCurrentMetadata(bucket, table));
    }
    if (tableBucketArn == null || namespace == null || name == null) {
      throw S3TablesException.badRequest("A table is addressed either by tableBucketARN, namespace and name, or by"
          + " tableArn.");
    }
    TableBucketRecord bucket = requireBucket(tableBucketArn);
    TableAttributes table = tableOf(bucket, namespace, name);
    if (table == null) {
      throw S3TablesException.notFound("No table named '" + name + "' in the namespace '" + namespace
          + "' of the table bucket '" + bucket.name() + "'.");
    }
    return new Located(bucket, atCurrentMetadata(bucket, table));
  }

  /**
   * Check that a table bucket or a table of an ARN exists, which the tagging operations do before they touch the tags
   * of a resource that isn't there.
   *
   * @throws S3TablesException if it doesn't.
   */
  private void requireResource(String resourceArn) {
    S3TablesArn arn = S3TablesArn.parse(resourceArn);
    if (arn.tableId() == null) {
      requireBucket(resourceArn);
    } else {
      locate(null, null, null, resourceArn);
    }
  }

  /**
   * Check that the version token a client sent is the one the table is at.
   *
   * @param table the table.
   * @param versionToken the token the client sent; {@code null} for a request that carries none, which is allowed
   *     where the API makes the token optional.
   * @throws S3TablesException if it is stale.
   */
  private static void requireCurrentVersion(TableAttributes table, @Nullable String versionToken) {
    if (versionToken != null && !versionToken.isBlank() && !versionToken.equals(table.versionToken())) {
      throw S3TablesException.conflict("The version token of the request is not the current one of the table '"
          + table.name() + "'. Read the table again and retry.");
    }
  }

  /**
   * Claim the version token a client sent before a change that the token guards, the way
   * {@linkplain #updateTableMetadataLocation} does: the token is moved on with a compare-and-set, so a commit that
   * landed after the table was read makes this request lose, rather than be dropped or renamed away under it.
   *
   * @param versionToken the token the client sent; {@code null} or blank for a request that carries none, which claims
   *     nothing.
   * @return the attributes before and after the claim, which are both {@code table} if nothing was claimed.
   * @throws S3TablesException if the table changed since it was read.
   */
  private Claim claimVersion(TableBucketRecord bucket, TableAttributes table, @Nullable String versionToken) {
    if (versionToken == null || versionToken.isBlank()) {
      return new Claim(table, table);
    }
    Claim claim = replaceAtVersion(bucket, table, current -> current.committed(current.metadataLocation()));
    if (claim == null) {
      throw S3TablesException.conflict("The table '" + table.name() + "' changed while this request was being"
          + " prepared. Read it again and retry.");
    }
    return claim;
  }

  /**
   * Replace the attributes of a table with a compare-and-set that only another change of its version token makes lose:
   * a configuration stored on it meanwhile (a policy, say) leaves the token alone, so the change is applied again on
   * top of it rather than refused as a conflict the client never caused.
   *
   * @return the attributes replaced and the ones stored; {@code null} if the token or the metadata file moved on.
   */
  @Nullable
  private Claim replaceAtVersion(TableBucketRecord bucket, TableAttributes table,
                                 UnaryOperator<TableAttributes> change) {
    TableAttributes current = table;
    while (true) {
      TableAttributes updated = change.apply(current);
      if (store.replaceTable(bucket.name(), current, updated)) {
        return new Claim(current, updated);
      }
      current = store.getTable(bucket.name(), table.namespace(), table.name());
      if (current == null || !current.tableId().equals(table.tableId())
          || !current.versionToken().equals(table.versionToken())
          || !Objects.equals(current.metadataLocation(), table.metadataLocation())) {
        return null;
      }
    }
  }

  /**
   * Give back a token {@linkplain #claimVersion} claimed, for a change that didn't land.
   */
  private void releaseVersion(TableBucketRecord bucket, Claim claim) {
    if (claim.after() != claim.before()) {
      store.replaceTable(bucket.name(), claim.after(), claim.before());
    }
  }

  /**
   * The metadata file that the catalog of a table bucket points a table at.
   *
   * @return the location; {@code null} if the catalog no longer holds the table, which a client reads as a table that
   *     has yet to be committed to rather than as a failure.
   */
  @Nullable
  private String metadataLocation(TableBucketRecord bucket, TableAttributes table) {
    try {
      return catalog(bucket).metadataLocationOf(IcebergIdentifier.of(List.of(table.namespace()), table.name()));
    } catch (RuntimeException e) {
      log.debug("The catalog of the table bucket '{}' holds no pointer for the table '{}'.", bucket.name(),
          table.name(), e);
      return null;
    }
  }

  private ObjectNode namespaceSummary(TableBucketRecord bucket, String namespace) {
    NamespaceAttributes attributes = store.getNamespace(bucket.name(), namespace);
    ObjectNode summary = IcebergJson.newObject();
    summary.set("namespace", IcebergJson.newArray().add(namespace));
    summary.put("createdAt", timestamp(attributes == null ? bucket.createdAt() : attributes.createdAt()));
    summary.put("createdBy", attributes == null ? bucket.ownerAccountId() : attributes.createdBy());
    summary.put("ownerAccountId", bucket.ownerAccountId());
    summary.put("namespaceId", namespaceId(bucket, namespace));
    summary.put("tableBucketId", bucket.tableBucketId());
    return summary;
  }

  /**
   * The ID of a namespace; its name for a namespace created over the Iceberg REST endpoint, which assigned none.
   */
  private String namespaceId(TableBucketRecord bucket, String namespace) {
    NamespaceAttributes attributes = store.getNamespace(bucket.name(), namespace);
    return attributes == null ? namespace : attributes.namespaceId();
  }

  /**
   * The catalog of a table bucket, opened once per table bucket.
   */
  private IcebergCatalogService catalog(TableBucketRecord bucket) {
    OpenedCatalog opened = catalogs.get(bucket.name());
    if (opened != null && Objects.equals(opened.tableBucketId(), bucket.tableBucketId())) {
      return opened.catalog();
    }
    opened = catalogs.compute(bucket.name(), (name, current) -> {
      if (current != null && Objects.equals(current.tableBucketId(), bucket.tableBucketId())) {
        return current;
      }
      // A catalog of another table bucket of the name is either of one deleted since, which this request replaces, or
      // of one created since, when the record this request holds is the deleted one: it mustn't reach the new
      // table bucket's namespaces, nor take its catalog.
      TableBucketRecord stored = store.getBucket(name);
      if (stored == null || !Objects.equals(stored.tableBucketId(), bucket.tableBucketId())) {
        return current;
      }
      return new OpenedCatalog(bucket.tableBucketId(), catalogFactory.create(name, bucket.warehouse()));
    });
    if (opened == null || !Objects.equals(opened.tableBucketId(), bucket.tableBucketId())) {
      throw S3TablesException.notFound("No table bucket named '" + bucket.name() + "'.");
    }
    return opened.catalog();
  }

  /**
   * The name of the bucket of the service that the tables of a table bucket are written to, see
   * {@code docs/data-tools.md#what-it-stores-and-where}.
   *
   * @param tableBucket the name of the table bucket.
   * @return the name of the bucket, e.g. {@code sales--table-s3}.
   */
  public static String warehouseBucket(String tableBucket) {
    // A table bucket persisted before the name took Amazon's rules may still hold '_', which a bucket name may not.
    String base = tableBucket.replace('_', '-');
    String bucket = base + WAREHOUSE_BUCKET_SUFFIX;
    // A longer name is no DNS label, so virtual-hosted-style requests and clients that check the length can't reach
    // it. The hash is of the table bucket's name, so the same table bucket keeps getting the same name.
    return bucket.length() <= MAX_BUCKET_NAME_LENGTH ? bucket : taggedWarehouseBucket(base,
        HexFormat.of().formatHex(sha256(tableBucket), 0, WAREHOUSE_TAG_LENGTH / 2));
  }

  /**
   * {@code <prefix>-<tag>--table-s3}, with the prefix cut so that the name fits in a bucket name.
   */
  private static String taggedWarehouseBucket(String base, String tag) {
    int room = MAX_BUCKET_NAME_LENGTH - WAREHOUSE_BUCKET_SUFFIX.length() - 1 - tag.length();
    String prefix = base.substring(0, Math.min(base.length(), room));
    return prefix + "-" + tag + WAREHOUSE_BUCKET_SUFFIX;
  }

  private static byte[] sha256(String value) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * Create the bucket that the tables of a table bucket are written to. A name that another table bucket already took
   * is made unique rather than shared, so that deleting one table bucket can't take the files of another with it.
   *
   * @return the name of the bucket created.
   */
  private String createWarehouseBucket(String tableBucket) {
    String bucket = warehouseBucket(tableBucket);
    try {
      bucketService.createBucket(bucket);
      log.info("Created the bucket '{}' of the table bucket '{}'.", bucket, tableBucket);
      return bucket;
    } catch (BucketAlreadyExistsException _) {
      // Taken by another table bucket, or by a bucket of the service: this table bucket gets one of its own.
    }
    String unique = taggedWarehouseBucket(tableBucket.replace('_', '-'),
        UUID.randomUUID().toString().substring(0, WAREHOUSE_TAG_LENGTH));
    bucketService.createBucket(unique);
    log.info("Created the bucket '{}' of the table bucket '{}'; '{}' was taken.", unique, tableBucket, bucket);
    return unique;
  }

  /**
   * Delete the bucket that the tables of a deleted table bucket were written to. A failure is logged rather than
   * raised: the table bucket is already gone, and a client that was told the delete failed would have nothing to do
   * about it.
   */
  private void deleteWarehouseBucket(TableBucketRecord record) {
    String bucket = record.warehouse().substring("s3://".length());
    try {
      // The bucket belongs to this table bucket alone, see createWarehouseBucket, so what is left in it, e.g. the files
      // of a table dropped over the Iceberg REST endpoint without a purge, is referenced by nothing any more.
      files.empty(bucket);
      bucketService.deleteBucket(bucket);
    } catch (LocalS3Exception e) {
      log.warn("Deleted the table bucket '{}' but not its bucket '{}': {}", record.name(), bucket, e.getMessage());
    } catch (RuntimeException e) {
      // E.g. a storage I/O failure: the record is gone already, so a 500 would only make a retry answer 404.
      log.warn("Deleted the table bucket '{}' but not its bucket '{}'.", record.name(), bucket, e);
    }
  }

  private static ObjectNode identifierNode(String namespace, String name) {
    ObjectNode identifier = IcebergJson.newObject();
    identifier.set("namespace", IcebergJson.newArray().add(namespace));
    identifier.put("name", name);
    return identifier;
  }

  /**
   * A stored configuration document, or the default that a resource which never had one answers.
   */
  private static JsonNode document(@Nullable String stored, ObjectNode fallback) {
    return stored == null ? fallback : IcebergJson.read(stored);
  }

  private static ObjectNode defaultEncryption() {
    ObjectNode configuration = IcebergJson.newObject();
    configuration.put("sseAlgorithm", "AES256");
    return configuration;
  }

  private static ObjectNode defaultStorageClass() {
    ObjectNode configuration = IcebergJson.newObject();
    configuration.put("storageClass", "STANDARD");
    return configuration;
  }

  /**
   * A {@code ...MaintenanceConfigurationValue} with the settings of one maintenance type.
   */
  private static ObjectNode maintenanceValue(String type, String firstSetting, int firstValue,
                                             @Nullable String secondSetting, int secondValue) {
    ObjectNode values = IcebergJson.newObject();
    values.put(firstSetting, firstValue);
    if (secondSetting != null) {
      values.put(secondSetting, secondValue);
    }
    ObjectNode settings = IcebergJson.newObject();
    settings.set(type, values);
    ObjectNode value = IcebergJson.newObject();
    value.put("status", "enabled");
    value.set("settings", settings);
    return value;
  }

  private String tableArn(String tableBucket, String tableId) {
    return S3TablesArn.ofTable(region, accountId, tableBucket, tableId).toString();
  }

  private static String listKey(TableAttributes table) {
    return table.namespace() + '\u001F' + table.name();
  }

  /**
   * The page size a listing asked for. One out of range is refused rather than clamped, because Amazon refuses it and a
   * client that gets away with it here would fail there.
   */
  private static int pageSize(String parameter, @Nullable Integer requested) {
    if (requested == null) {
      return MAX_PAGE_SIZE;
    }
    if (requested < 1 || requested > MAX_PAGE_SIZE) {
      throw S3TablesException.badRequest("The parameter '" + parameter + "' must be from 1 to " + MAX_PAGE_SIZE
          + "; got: " + requested + ".");
    }
    return requested;
  }

  private static String timestamp(long epochMillis) {
    return Instant.ofEpochMilli(epochMillis).toString();
  }

  /**
   * Put a configuration document of a request into the configuration of the resource being created, if the request
   * carried one.
   */
  private static void put(Map<String, String> configuration, String key, @Nullable JsonNode value) {
    if (value != null && value.isObject()) {
      configuration.put(key, IcebergJson.write(value));
    }
  }

  /**
   * A required string field of a request.
   */
  private static String requireName(ObjectNode request, String field) {
    String value = request.path(field).asString(null);
    if (value == null || value.isBlank()) {
      throw S3TablesException.missingField(field);
    }
    return value;
  }

  private static void requireTableBucketName(String name) {
    if (!TABLE_BUCKET_NAME.matcher(name).matches()
        || TABLE_BUCKET_RESERVED_PREFIXES.stream().anyMatch(name::startsWith)
        || TABLE_BUCKET_RESERVED_SUFFIXES.stream().anyMatch(name::endsWith)) {
      throw S3TablesException.badRequest("The name '" + name + "' is not a valid table bucket name: it takes 3 to 63"
          + " lower-case letters, digits and hyphens, begins and ends with a letter or a digit, and neither begins with "
          + String.join(", ", TABLE_BUCKET_RESERVED_PREFIXES) + " nor ends with "
          + String.join(", ", TABLE_BUCKET_RESERVED_SUFFIXES) + ".");
    }
  }

  /**
   * @param kind {@code namespace} or {@code table}, for the message.
   */
  private static void requireTableName(String kind, String name) {
    if (!TABLE_NAME.matcher(name).matches()) {
      throw S3TablesException.badRequest("The name '" + name + "' is not a valid " + kind + " name: it takes 1 to 255"
          + " lower-case letters, digits and underscores, and begins with a letter or a digit.");
    }
    if ("namespace".equals(kind) && name.startsWith("aws")) {
      throw S3TablesException.badRequest("The namespace '" + name + "' begins with the reserved prefix 'aws'.");
    }
  }

  /**
   * A required object field of a request, as the JSON that is stored for it.
   */
  private static String requireObject(ObjectNode request, String field) {
    JsonNode value = request.get(field);
    if (value == null || !value.isObject()) {
      throw S3TablesException.missingField(field);
    }
    return IcebergJson.write(value);
  }

  /**
   * The single name of the {@code namespace} of a request, which the API carries as a list of one: Amazon S3 Tables
   * serves one level of namespace, whatever the shape of the field suggests.
   */
  private static String requireNamespaceOf(ObjectNode request) {
    JsonNode namespace = request.get("namespace");
    if (namespace == null || !namespace.isArray() || namespace.isEmpty()) {
      throw S3TablesException.missingField("namespace");
    }
    if (namespace.size() > 1) {
      throw S3TablesException.badRequest("The S3 Tables API serves one level of namespace; got "
          + namespace.size() + ".");
    }
    String name = namespace.get(0).asString();
    if (name == null || name.isBlank()) {
      throw S3TablesException.missingField("namespace");
    }
    requireTableName("namespace", name);
    return name;
  }

  private static void requireIcebergFormat(String format) {
    if (!FORMAT_ICEBERG.equalsIgnoreCase(format)) {
      throw S3TablesException.invalidValue("format", format, List.of(FORMAT_ICEBERG));
    }
  }

  /**
   * Change a table bucket by a compare-and-set that is retried on a fresh read, so that two configuration changes made
   * at once don't drop one another.
   *
   * @throws S3TablesException if the table bucket doesn't exist, or is deleted meanwhile.
   */
  private TableBucketRecord updateBucket(String tableBucketArn, UnaryOperator<TableBucketRecord> change) {
    while (true) {
      TableBucketRecord bucket = requireBucket(tableBucketArn);
      TableBucketRecord updated = change.apply(bucket);
      if (store.replaceBucket(bucket, updated)) {
        return updated;
      }
    }
  }

  /**
   * Change a table the same way. A plain write would put back the version token and metadata location that a
   * concurrent commit moved on, or bring back a table that was deleted or renamed meanwhile, which the fresh
   * {@code locate} answers as not found instead.
   *
   * @throws S3TablesException if the table doesn't exist, or is deleted meanwhile.
   */
  private TableAttributes updateTable(Supplier<Located> locate, UnaryOperator<TableAttributes> change) {
    while (true) {
      Located located = locate.get();
      TableAttributes updated = change.apply(located.table());
      if (store.replaceTable(located.bucket().name(), located.table(), updated)) {
        return updated;
      }
    }
  }

  /**
   * A table and the table bucket it is in, which every operation on a table starts by finding.
   */
  private record Located(TableBucketRecord bucket, TableAttributes table) {
  }

  /**
   * The attributes of a table just before and just after a {@linkplain #replaceAtVersion} landed.
   */
  private record Claim(TableAttributes before, TableAttributes after) {
  }

}
