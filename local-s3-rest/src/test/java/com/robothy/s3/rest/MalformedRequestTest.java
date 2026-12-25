package com.robothy.s3.rest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.StringWriter;
import java.math.BigInteger;
import java.net.Socket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.Transformer;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import tools.jackson.core.JsonPointer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * A request that carries a value of the wrong type, out of range or missing is an error of the client, whatever the
 * protocol: see {@code docs/semantics.md#malformed-requests}.
 *
 * <p>Each request here is first sent as it is, which has to succeed, and then once for every way to spoil one of its
 * fields. A new operation gets this coverage with one more line in the list of its protocol.
 */
class MalformedRequestTest {

  private static final ObjectMapper JSON = JsonMapper.builder().build();

  private static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

  /** What an answer reveals of the implementation when an exception of Java or of Jackson is its message. */
  private static final Pattern INTERNALS = Pattern.compile(
      "java\\.|tools\\.jackson|(Object|Array|String|Long|Int|Double|BigInteger|Missing|Null)Node|as(Int|Long|String)\\(");

  private static final AtomicInteger UNIQUE = new AtomicInteger();

  private static final String JSON_TYPE = "application/json";

  private static final String S3_TABLES_SCOPE = "AWS4-HMAC-SHA256 Credential=a/20260101/us-east-1/s3tables/aws4_request,"
      + " SignedHeaders=host, Signature=0";

  private static LocalS3 localS3;

  @BeforeAll
  static void start() throws Exception {
    localS3 = LocalS3.builder().port(-1).icebergCatalog(true).features(features -> features.mcp(true))
        .buckets("malformed").build();
    localS3.start();
    new Request("", "PUT", "/locked", Map.of("x-amz-bucket-object-lock-enabled", "true"), "", null).send();

    iceberg("", "/namespaces", "{\"namespace\":[\"db\"]}").send();
    s3Tables("", "PUT", "/buckets", "{\"name\":\"table-bucket\"}").send();
    s3Tables("", "PUT", "/namespaces/" + TABLE_BUCKET, "{\"namespace\":[\"ns\"]}").send();
    vectors("CreateVectorBucket", "{\"vectorBucketName\":\"vector-bucket\"}").send();
    vectors("CreateIndex", INDEX.replace("#n", "")).send();
    vectors("PutVectors", VECTORS).send();
  }

  @AfterAll
  static void stop() {
    localS3.shutdown();
  }

  /**
   * A valid request. {@code #n} in its path and body is replaced by a number of its own each time it is sent, so that a
   * request that creates something isn't rejected because an earlier one did.
   *
   * @param prepare sent before, with the same number; {@code null} for none.
   */
  private record Request(String name, String method, String path, Map<String, String> headers, String body,
                         Request prepare) {

    HttpResponse<String> send() throws Exception {
      return send(body);
    }

    HttpResponse<String> send(String body) throws Exception {
      return send(body, String.valueOf(UNIQUE.incrementAndGet()));
    }

    private HttpResponse<String> send(String body, String unique) throws Exception {
      if (prepare != null) {
        HttpResponse<String> prepared = prepare.send(prepare.body, unique);
        assertEquals(2, prepared.statusCode() / 100, "Failed to prepare " + name + ": " + prepared.body());
      }
      HttpRequest.Builder request = HttpRequest.newBuilder(
              URI.create("http://127.0.0.1:" + localS3.getPort() + path.replace("#n", unique)))
          .timeout(Duration.ofSeconds(30))
          .method(method, HttpRequest.BodyPublishers.ofString(body.replace("#n", unique)));
      headers.forEach(request::header);
      return CLIENT.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    Request withoutPreparation() {
      return new Request(name, method, path, headers, body, null);
    }

    @Override
    public String toString() {
      return name;
    }
  }

  /*
   * JSON protocols.
   */

  private static final String TABLE_BUCKET =
      encode("arn:aws:s3tables:us-east-1:000000000000:bucket/table-bucket");

  private static final String INDEX = """
      {"vectorBucketName":"vector-bucket","indexName":"index#n","dimension":2,"dataType":"float32",
       "distanceMetric":"euclidean","metadataConfiguration":{"nonFilterableMetadataKeys":["text"]}}""";

  private static final String VECTORS = """
      {"vectorBucketName":"vector-bucket","indexName":"index","vectors":[
        {"key":"a","data":{"float32":[1,2]},"metadata":{"year":2020,"genre":"drama","text":"x"}}]}""";

  private static final String SCHEMA = """
      {"type":"struct","schema-id":0,"identifier-field-ids":[1],"fields":[
        {"id":1,"name":"id","required":true,"type":"long"},{"id":2,"name":"s","required":false,"type":"string"}]}""";

  private static final String VIEW_VERSION = """
      {"version-id":1,"timestamp-ms":1700000000000,"schema-id":0,"summary":{"engine":"test"},
       "default-namespace":["db"],"representations":[{"type":"sql","sql":"SELECT 1","dialect":"spark"}]}""";

  private static Request vectors(String operation, String body) {
    return new Request("S3 Vectors " + operation, "POST", "/" + operation, Map.of("Content-Type", JSON_TYPE), body, null);
  }

  private static Request s3Tables(String name, String method, String path, String body, Request... prepare) {
    return new Request("S3 Tables " + name, method, path,
        Map.of("Content-Type", JSON_TYPE, "Authorization", S3_TABLES_SCOPE), body, prepare.length == 0 ? null : prepare[0]);
  }

  private static Request iceberg(String name, String path, String body, Request... prepare) {
    return new Request("Iceberg " + name, "POST", "/iceberg/v1" + path, Map.of("Content-Type", JSON_TYPE), body,
        prepare.length == 0 ? null : prepare[0]);
  }

  private static Request kms(String action, String body) {
    return new Request("KMS " + action, "POST", "/", Map.of("Content-Type", "application/x-amz-json-1.1",
        "X-Amz-Target", "TrentService." + action), body, null);
  }

  private static Request mcp(String name, String method, String params) {
    return new Request("MCP " + name, "POST", "/_mcp", Map.of("Content-Type", JSON_TYPE),
        "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"" + method + "\",\"params\":" + params + "}", null);
  }

  private static Request tool(String tool, String arguments) {
    return mcp(tool, "tools/call", "{\"name\":\"" + tool + "\",\"arguments\":" + arguments + "}");
  }

  static Stream<Request> jsonRequests() {
    Request icebergTable = iceberg("CreateTable", "/namespaces/db/tables", """
        {"name":"t#n","schema":%s,"location":"s3://warehouse/db/t#n","stage-create":false,
         "partition-spec":{"spec-id":0,"fields":[{"source-id":1,"field-id":1000,"name":"p","transform":"identity"}]},
         "write-order":{"order-id":1,"fields":[
           {"source-id":1,"transform":"identity","direction":"asc","null-order":"nulls-first"}]},
         "properties":{"format-version":"3","owner":"test"}}""".formatted(SCHEMA));
    Request icebergView = iceberg("CreateView", "/namespaces/db/views", """
        {"name":"v#n","schema":%s,"view-version":%s,"properties":{"owner":"test"}}""".formatted(SCHEMA, VIEW_VERSION));
    // Every update that a table takes, each of which is spoiled while the others are valid.
    Request icebergCommit = iceberg("UpdateTable", "/namespaces/db/tables/t#n", """
        {"requirements":[
           {"type":"assert-current-schema-id","current-schema-id":0},
           {"type":"assert-last-assigned-field-id","last-assigned-field-id":2},
           {"type":"assert-last-assigned-partition-id","last-assigned-partition-id":1000},
           {"type":"assert-default-spec-id","default-spec-id":0},
           {"type":"assert-ref-snapshot-id","ref":"main","snapshot-id":null}],
         "updates":[
           {"action":"upgrade-format-version","format-version":3},
           {"action":"add-schema","schema":{"type":"struct","fields":[
             {"id":1,"name":"id","required":true,"type":"long"},{"id":3,"name":"n","required":false,"type":"int"}]}},
           {"action":"set-current-schema","schema-id":-1},
           {"action":"add-spec","spec":{"fields":[{"source-id":3,"name":"q","transform":"bucket[4]"}]}},
           {"action":"set-default-spec","spec-id":-1},
           {"action":"add-sort-order","sort-order":{"order-id":2,"fields":[
             {"source-id":3,"transform":"identity","direction":"desc","null-order":"nulls-last"}]}},
           {"action":"set-default-sort-order","sort-order-id":-1},
           {"action":"add-snapshot","snapshot":{"snapshot-id":7,"sequence-number":1,"timestamp-ms":1700000000000,
             "first-row-id":0,"added-rows":1,"schema-id":1,"manifest-list":"s3://warehouse/m","summary":{"operation":"append"}}},
           {"action":"set-snapshot-ref","ref-name":"main","type":"branch","snapshot-id":7,"max-ref-age-ms":1},
           {"action":"set-snapshot-ref","ref-name":"tag","type":"tag","snapshot-id":7},
           {"action":"remove-snapshot-ref","ref-name":"tag"},
           {"action":"set-statistics","snapshot-id":7,"statistics":{"snapshot-id":7,"statistics-path":"s3://warehouse/s",
             "file-size-in-bytes":1,"file-footer-size-in-bytes":1,"blob-metadata":[]}},
           {"action":"remove-statistics","snapshot-id":7},
           {"action":"set-partition-statistics","partition-statistics":{"snapshot-id":7,"statistics-path":"s3://warehouse/p",
             "file-size-in-bytes":1}},
           {"action":"remove-partition-statistics","snapshot-id":7},
           {"action":"set-location","location":"s3://warehouse/db/moved#n"},
           {"action":"set-properties","updates":{"a":"b"}},
           {"action":"remove-properties","removals":["a"]},
           {"action":"add-encryption-key","encryption-key":{"key-id":"k","encrypted-key-metadata":"eA=="}},
           {"action":"remove-encryption-key","key-id":"k"},
           {"action":"remove-partition-specs","spec-ids":[0]},
           {"action":"remove-schemas","schema-ids":[0]},
           {"action":"enable-row-lineage"},
           {"action":"remove-snapshots","snapshot-ids":[7]}]}""", icebergTable);
    Request table = s3Tables("CreateTable", "PUT", "/tables/" + TABLE_BUCKET + "/ns", """
        {"name":"t#n","format":"ICEBERG","tags":{"team":"a"},
         "encryptionConfiguration":{"sseAlgorithm":"AES256"},"storageClassConfiguration":{"storageClass":"STANDARD"},
         "metadata":{"iceberg":{"properties":{"owner":"test"},
           "schema":{"fields":[{"id":1,"name":"a","type":"int","required":true},{"id":2,"name":"b","type":"string"}]},
           "partitionSpec":{"specId":0,"fields":[{"sourceId":1,"fieldId":1000,"transform":"identity","name":"p"}]},
           "writeOrder":{"orderId":1,"fields":[
             {"sourceId":1,"transform":"identity","direction":"asc","nullOrder":"nulls-first"}]}}}}""");
    return Stream.of(
        iceberg("CreateNamespace", "/namespaces", "{\"namespace\":[\"n#n\"],\"properties\":{\"owner\":\"test\"}}"),
        iceberg("UpdateNamespaceProperties", "/namespaces/db/properties",
            "{\"removals\":[\"gone\"],\"updates\":{\"a\":\"b\"}}"),
        icebergTable, icebergCommit, icebergView,
        iceberg("ReplaceView", "/namespaces/db/views/v#n", """
            {"requirements":[],"updates":[
              {"action":"add-schema","schema":%s},
              {"action":"add-view-version","view-version":%s},
              {"action":"set-current-view-version","view-version-id":-1},
              {"action":"set-properties","updates":{"a":"b"}},
              {"action":"remove-properties","removals":["a"]},
              {"action":"set-location","location":"s3://warehouse/db/v#n"}]}""".formatted(SCHEMA, VIEW_VERSION
                .replace("SELECT 1", "SELECT 2").replace("\"schema-id\":0", "\"schema-id\":-1")), icebergView),
        iceberg("RenameTable", "/tables/rename", """
            {"source":{"namespace":["db"],"name":"t#n"},"destination":{"namespace":["db"],"name":"r#n"}}""",
            icebergTable),
        iceberg("CommitTransaction", "/transactions/commit", """
            {"table-changes":[{"identifier":{"namespace":["db"],"name":"t#n"},"requirements":[],
              "updates":[{"action":"set-properties","updates":{"a":"b"}}]}]}""", icebergTable),
        iceberg("RemoteSign", "/aws/s3/sign", """
            {"region":"us-east-1","method":"GET","uri":"http://127.0.0.1/malformed/a","provider":"s3",
             "headers":{"x-amz-date":["20260101T000000Z"]}}"""),

        s3Tables("CreateTableBucket", "PUT", "/buckets", """
            {"name":"bucket-#n","tags":{"team":"a"},"encryptionConfiguration":{"sseAlgorithm":"AES256"},
             "storageClassConfiguration":{"storageClass":"STANDARD"}}"""),
        s3Tables("CreateNamespace", "PUT", "/namespaces/" + TABLE_BUCKET, "{\"namespace\":[\"n#n\"]}"),
        table,
        s3Tables("RenameTable", "PUT", "/tables/" + TABLE_BUCKET + "/ns/t#n/rename",
            "{\"newNamespaceName\":\"ns\",\"newName\":\"r#n\",\"versionToken\":null}", table),
        s3Tables("PutTablePolicy", "PUT", "/tables/" + TABLE_BUCKET + "/ns/t#n/policy",
            "{\"resourcePolicy\":\"{}\"}", table),
        s3Tables("PutTableMaintenanceConfiguration", "PUT",
            "/tables/" + TABLE_BUCKET + "/ns/t#n/maintenance/icebergCompaction", """
            {"value":{"status":"enabled","settings":{"icebergCompaction":{"targetFileSizeMB":128}}}}""", table),
        s3Tables("PutTableBucketPolicy", "PUT", "/buckets/" + TABLE_BUCKET + "/policy", "{\"resourcePolicy\":\"{}\"}"),
        s3Tables("PutTableBucketEncryption", "PUT", "/buckets/" + TABLE_BUCKET + "/encryption",
            "{\"encryptionConfiguration\":{\"sseAlgorithm\":\"AES256\"}}"),
        s3Tables("PutTableBucketStorageClass", "PUT", "/buckets/" + TABLE_BUCKET + "/storage-class",
            "{\"storageClassConfiguration\":{\"storageClass\":\"STANDARD\"}}"),
        s3Tables("PutTableBucketMaintenanceConfiguration", "PUT",
            "/buckets/" + TABLE_BUCKET + "/maintenance/icebergUnreferencedFileRemoval", """
            {"value":{"status":"enabled","settings":{"icebergUnreferencedFileRemoval":{"unreferencedDays":5}}}}"""),
        s3Tables("PutTableBucketReplication", "PUT", "/table-bucket-replication?tableBucketARN=" + TABLE_BUCKET, """
            {"configuration":{"role":"arn:aws:iam::1:role/r","rules":[{"destinations":[
              {"destinationTableBucketARN":"arn:aws:s3tables:us-east-1:000000000000:bucket/other"}]}]}}"""),
        s3Tables("TagResource", "POST", "/tag/" + TABLE_BUCKET, "{\"tags\":{\"team\":\"a\"}}"),

        vectors("CreateVectorBucket", """
            {"vectorBucketName":"vectors-#n","encryptionConfiguration":{"sseType":"AES256"},"tags":{"team":"a"}}"""),
        vectors("ListVectorBuckets", "{\"maxResults\":1,\"prefix\":\"vector\"}"),
        vectors("CreateIndex", INDEX),
        vectors("GetIndex", "{\"vectorBucketName\":\"vector-bucket\",\"indexName\":\"index\"}"),
        vectors("ListIndexes", "{\"vectorBucketName\":\"vector-bucket\",\"maxResults\":1,\"prefix\":\"i\"}"),
        vectors("PutVectors", VECTORS),
        vectors("GetVectors", """
            {"vectorBucketName":"vector-bucket","indexName":"index","keys":["a","b"],"returnData":true,
             "returnMetadata":true}"""),
        vectors("ListVectors", """
            {"vectorBucketName":"vector-bucket","indexName":"index","maxResults":1,"segmentCount":2,"segmentIndex":1,
             "returnData":true,"returnMetadata":true}"""),
        vectors("QueryVectors", """
            {"vectorBucketName":"vector-bucket","indexName":"index","topK":1,"queryVector":{"float32":[1,2]},
             "returnDistance":true,"returnMetadata":true,"filter":{"$and":[{"year":{"$gte":2020,"$ne":5}},
               {"genre":{"$in":["drama","comedy"]}},{"text":{"$exists":false}}]}}"""),
        vectors("DeleteVectors", "{\"vectorBucketName\":\"vector-bucket\",\"indexName\":\"index\",\"keys\":[\"z\"]}"),
        vectors("PutVectorBucketPolicy", "{\"vectorBucketName\":\"vector-bucket\",\"policy\":\"{}\"}"),

        kms("GenerateDataKey", "{\"KeyId\":\"k\",\"NumberOfBytes\":32,\"EncryptionContext\":{\"a\":\"b\"}}"),
        kms("GenerateDataKeyWithoutPlaintext", "{\"KeyId\":\"k\",\"KeySpec\":\"AES_256\"}"),
        kms("Encrypt", """
            {"KeyId":"k","Plaintext":"eA==","EncryptionAlgorithm":"SYMMETRIC_DEFAULT","EncryptionContext":{"a":"b"}}"""),
        kms("DescribeKey", "{\"KeyId\":\"k\"}"),
        kms("GenerateRandom", "{\"NumberOfBytes\":8}"),

        mcp("initialize", "initialize",
            "{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{},\"clientInfo\":{\"name\":\"t\",\"version\":\"1\"}}"),
        mcp("resources/list", "resources/list", "{\"cursor\":null}"),
        tool("list_objects", "{\"bucket\":\"malformed\",\"prefix\":\"\",\"delimiter\":\"/\",\"max_keys\":5}"),
        tool("put_object", """
            {"bucket":"malformed","key":"mcp","content":"eA==","encoding":"base64","content_type":"text/plain"}"""),
        tool("read_object", "{\"bucket\":\"malformed\",\"key\":\"mcp\"}"),
        tool("presign", "{\"bucket\":\"malformed\",\"key\":\"mcp\",\"method\":\"GET\",\"expires_in\":60}"),
        tool("create_bucket", "{\"bucket\":\"bucket-#n\"}"),
        tool("delete_object", "{\"bucket\":\"malformed\",\"key\":\"gone\"}"));
  }

  /** The values that a field is replaced with: each type of JSON, and numbers that an int, a long and a double can't hold. */
  private static List<JsonNode> badValues() {
    return Stream.of("null", "true", "\"zz\"", "\"\"", "-1", "1.5", "99999999999", BigInteger.TEN.pow(30).toString(),
        BigInteger.TEN.pow(400).toString(), "{}", "{\"a\":{\"b\":1}}", "[]", "[\"zz\"]", "[null]", "[{\"a\":1}]")
        .map(JSON::readTree).toList();
  }

  @ParameterizedTest
  @MethodSource("jsonRequests")
  void aJsonRequestWithABadValueIsAnErrorOfTheClient(Request request) throws Exception {
    assertAccepted(request);

    JsonNode body = JSON.readTree(request.body());
    Map<String, String> bodies = new LinkedHashMap<>();
    for (JsonPointer pointer : pointers(body)) {
      for (JsonNode badValue : badValues()) {
        JsonNode spoiled = body.deepCopy();
        replace(spoiled, pointer, badValue);
        bodies.put(pointer + " = " + abbreviate(badValue.toString()), JSON.writeValueAsString(spoiled));
      }
      JsonNode without = body.deepCopy();
      remove(without, pointer);
      bodies.put(pointer + " removed", JSON.writeValueAsString(without));
    }
    for (String root : List.of("null", "[]", "[null]", "\"zz\"", "1", "{", "{}", "", "[".repeat(2000),
        "{\"a\":".repeat(2000) + "1" + "}".repeat(2000))) {
      bodies.put("body = " + abbreviate(root), root);
    }
    assertErrorsOfTheClient(request, bodies);
  }

  private static List<JsonPointer> pointers(JsonNode body) {
    List<JsonPointer> pointers = new ArrayList<>();
    collect(body, JsonPointer.empty(), pointers);
    return pointers;
  }

  private static void collect(JsonNode node, JsonPointer at, List<JsonPointer> pointers) {
    if (node instanceof ObjectNode object) {
      object.properties().forEach(property -> {
        JsonPointer pointer = at.appendProperty(property.getKey());
        pointers.add(pointer);
        collect(property.getValue(), pointer, pointers);
      });
    } else if (node instanceof ArrayNode array) {
      for (int i = 0; i < array.size(); i++) {
        JsonPointer pointer = at.appendIndex(i);
        pointers.add(pointer);
        collect(array.get(i), pointer, pointers);
      }
    }
  }

  private static void replace(JsonNode body, JsonPointer pointer, JsonNode value) {
    JsonNode parent = body.at(pointer.head());
    if (parent instanceof ObjectNode object) {
      object.set(pointer.last().getMatchingProperty(), value);
    } else {
      ((ArrayNode) parent).set(pointer.last().getMatchingIndex(), value);
    }
  }

  private static void remove(JsonNode body, JsonPointer pointer) {
    JsonNode parent = body.at(pointer.head());
    if (parent instanceof ObjectNode object) {
      object.remove(pointer.last().getMatchingProperty());
    } else {
      ((ArrayNode) parent).remove(pointer.last().getMatchingIndex());
    }
  }

  /*
   * XML documents of Amazon S3.
   */

  private static Request s3(String name, String method, String path, String body) {
    return new Request(name, method, path, Map.of(), body, null);
  }

  static Stream<Request> xmlRequests() {
    Request object = s3("PutObject", "PUT", "/malformed/o#n", "x");
    Request locked = s3("PutObject", "PUT", "/locked/o#n", "x");
    return Stream.of(
        s3("CreateBucket", "PUT", "/bucket-#n", """
            <CreateBucketConfiguration><LocationConstraint>eu-west-1</LocationConstraint>
            <Tags><Tag><Key>a</Key><Value>b</Value></Tag></Tags></CreateBucketConfiguration>"""),
        s3("PutBucketTagging", "PUT", "/malformed?tagging",
            "<Tagging><TagSet><Tag><Key>a</Key><Value>b</Value></Tag></TagSet></Tagging>"),
        new Request("PutObjectTagging", "PUT", "/malformed/o#n?tagging", Map.of(),
            "<Tagging><TagSet><Tag><Key>a</Key><Value>b</Value></Tag></TagSet></Tagging>", object),
        new Request("DeleteObjects", "POST", "/malformed?delete", Map.of(), """
            <Delete><Object><Key>o#n</Key><VersionId>null</VersionId></Object><Object><Key>gone</Key></Object>
            <Quiet>false</Quiet></Delete>""", object),
        s3("PutBucketVersioning", "PUT", "/malformed?versioning",
            "<VersioningConfiguration><Status>Suspended</Status></VersioningConfiguration>"),
        s3("PutBucketAcl", "PUT", "/malformed?acl", """
            <AccessControlPolicy xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"><Owner><ID>a</ID></Owner>
            <AccessControlList><Grant><Grantee xsi:type="CanonicalUser"><ID>a</ID></Grantee>
            <Permission>READ</Permission></Grant></AccessControlList></AccessControlPolicy>"""),
        s3("PutBucketCors", "PUT", "/malformed?cors", """
            <CORSConfiguration><CORSRule><ID>a</ID><AllowedOrigin>*</AllowedOrigin><AllowedMethod>GET</AllowedMethod>
            <AllowedHeader>*</AllowedHeader><ExposeHeader>ETag</ExposeHeader><MaxAgeSeconds>1</MaxAgeSeconds></CORSRule>
            </CORSConfiguration>"""),
        s3("PutBucketLifecycleConfiguration", "PUT", "/malformed?lifecycle", """
            <LifecycleConfiguration><Rule><ID>a</ID><Status>Enabled</Status><Filter><And><Prefix>tmp/</Prefix>
            <Tag><Key>a</Key><Value>b</Value></Tag><ObjectSizeGreaterThan>1</ObjectSizeGreaterThan></And></Filter>
            <Expiration><Days>1</Days></Expiration><NoncurrentVersionExpiration><NoncurrentDays>1</NoncurrentDays>
            </NoncurrentVersionExpiration></Rule></LifecycleConfiguration>"""),
        s3("PutBucketEncryption", "PUT", "/malformed?encryption", """
            <ServerSideEncryptionConfiguration><Rule><ApplyServerSideEncryptionByDefault><SSEAlgorithm>aws:kms</SSEAlgorithm>
            <KMSMasterKeyID>k</KMSMasterKeyID></ApplyServerSideEncryptionByDefault><BucketKeyEnabled>true</BucketKeyEnabled>
            </Rule></ServerSideEncryptionConfiguration>"""),
        s3("PutBucketWebsite", "PUT", "/malformed?website", """
            <WebsiteConfiguration><IndexDocument><Suffix>index.html</Suffix></IndexDocument>
            <ErrorDocument><Key>error.html</Key></ErrorDocument></WebsiteConfiguration>"""),
        s3("PutPublicAccessBlock", "PUT", "/malformed?publicAccessBlock", """
            <PublicAccessBlockConfiguration><BlockPublicAcls>false</BlockPublicAcls></PublicAccessBlockConfiguration>"""),
        s3("PutBucketOwnershipControls", "PUT", "/malformed?ownershipControls", """
            <OwnershipControls><Rule><ObjectOwnership>ObjectWriter</ObjectOwnership></Rule></OwnershipControls>"""),
        s3("PutBucketDefaultStorageClass", "PUT", "/malformed?defaultStorageClass", """
            <DefaultStorageClassConfiguration><StorageClass>STANDARD</StorageClass></DefaultStorageClassConfiguration>"""),
        s3("PutObjectLockConfiguration", "PUT", "/locked?object-lock", """
            <ObjectLockConfiguration><ObjectLockEnabled>Enabled</ObjectLockEnabled><Rule><DefaultRetention>
            <Mode>GOVERNANCE</Mode><Days>1</Days></DefaultRetention></Rule></ObjectLockConfiguration>"""),
        new Request("PutObjectRetention", "PUT", "/locked/o#n?retention", Map.of(), """
            <Retention><Mode>GOVERNANCE</Mode><RetainUntilDate>2999-01-01T00:00:00Z</RetainUntilDate></Retention>""",
            locked),
        new Request("PutObjectLegalHold", "PUT", "/locked/o#n?legal-hold", Map.of(),
            "<LegalHold><Status>ON</Status></LegalHold>", locked),
        new Request("PutObjectAcl", "PUT", "/malformed/o#n?acl", Map.of(), """
            <AccessControlPolicy xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"><Owner><ID>a</ID></Owner>
            <AccessControlList><Grant><Grantee xsi:type="Group"><URI>http://acs.amazonaws.com/groups/global/AllUsers</URI>
            </Grantee><Permission>READ</Permission></Grant></AccessControlList></AccessControlPolicy>""", object),
        new Request("RestoreObject", "POST", "/malformed/o#n?restore", Map.of(), """
            <RestoreRequest><Days>1</Days><GlacierJobParameters><Tier>Standard</Tier></GlacierJobParameters>
            </RestoreRequest>""", new Request("PutObject", "PUT", "/malformed/o#n",
            Map.of("x-amz-storage-class", "GLACIER"), "x", null)));
  }

  @ParameterizedTest
  @MethodSource("xmlRequests")
  void anXmlRequestWithABadValueIsAnErrorOfTheClient(Request request) throws Exception {
    assertAccepted(request);

    Map<String, String> bodies = new LinkedHashMap<>();
    int elements = parse(request.body()).getElementsByTagName("*").getLength();
    for (int i = 0; i < elements; i++) {
      for (String spoil : List.of("removed", "emptied", "doubled", "zz", "-1", "99999999999999999999", " ")) {
        Document document = parse(request.body());
        Element element = (Element) document.getElementsByTagName("*").item(i);
        if (element == document.getDocumentElement() && ("removed".equals(spoil) || "doubled".equals(spoil))) {
          continue;
        }
        switch (spoil) {
          case "removed" -> element.getParentNode().removeChild(element);
          case "doubled" -> element.getParentNode().appendChild(element.cloneNode(true));
          case "emptied" -> clear(element);
          default -> {
            clear(element);
            element.setTextContent(spoil);
          }
        }
        bodies.put(element.getTagName() + "[" + i + "] " + spoil, write(document));
      }
    }
    for (String root : List.of("", " ", "<", "zz", "{}", "<Foo/>", "<a>".repeat(2000))) {
      bodies.put("body = " + abbreviate(root), root);
    }
    assertErrorsOfTheClient(request, bodies);
  }

  private static void clear(Element element) {
    NodeList children = element.getChildNodes();
    for (int i = children.getLength() - 1; i >= 0; i--) {
      element.removeChild(children.item(i));
    }
  }

  private static Document parse(String xml) throws Exception {
    return DocumentBuilderFactory.newInstance().newDocumentBuilder()
        .parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
  }

  private static String write(Node document) throws Exception {
    Transformer transformer = TransformerFactory.newInstance().newTransformer();
    transformer.setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "yes");
    StringWriter xml = new StringWriter();
    transformer.transform(new DOMSource(document), new StreamResult(xml));
    return xml.toString();
  }

  /** The ID of the upload is only known once it is created, so this request is none of the others. */
  @Test
  void aBadPartOfCompleteMultipartUploadIsAnErrorOfTheClient() throws Exception {
    String created = s3("", "POST", "/malformed/upload?uploads", "").send().body();
    String upload = "/malformed/upload?uploadId=" + created.replaceAll("(?s).*<UploadId>|</UploadId>.*", "");
    HttpResponse<String> part = s3("", "PUT", upload + "&partNumber=1", "x").send();
    assertEquals(200, part.statusCode(), part.body());
    String etag = "<ETag>" + part.headers().firstValue("etag").orElseThrow() + "</ETag>";

    for (String parts : List.of("", "<Part/>", "<Part>" + etag + "</Part>",
        "<Part><PartNumber/>" + etag + "</Part>", "<Part><PartNumber>zz</PartNumber>" + etag + "</Part>",
        "<Part><PartNumber>99999999999</PartNumber>" + etag + "</Part>",
        "<Part><PartNumber>-1</PartNumber>" + etag + "</Part>", "<Part><PartNumber>1</PartNumber><ETag/></Part>")) {
      HttpResponse<String> rejected =
          s3("", "POST", upload, "<CompleteMultipartUpload>" + parts + "</CompleteMultipartUpload>").send();
      assertEquals(400, rejected.statusCode(), parts + " -> " + rejected.body());
      if (!parts.contains("<PartNumber>")) {
        assertTrue(rejected.body().contains("<Code>MalformedXML</Code>"), parts + " -> " + rejected.body());
      }
    }

    HttpResponse<String> completed = s3("", "POST", upload, "<CompleteMultipartUpload><Part><PartNumber>1</PartNumber>"
        + etag + "</Part></CompleteMultipartUpload>").send();
    assertEquals(200, completed.statusCode(), completed.body());
  }

  @Test
  void aBadListOfAttributesOfGetObjectAttributesIsAnErrorOfTheClient() throws Exception {
    s3("", "PUT", "/malformed/attributes", "x").send();
    for (Map<String, String> headers : List.<Map<String, String>>of(Map.of(), Map.of("x-amz-object-attributes", ""),
        Map.of("x-amz-object-attributes", "zz"))) {
      HttpResponse<String> answer =
          new Request("", "GET", "/malformed/attributes?attributes", headers, "", null).send();
      assertEquals(400, answer.statusCode(), headers + " -> " + answer.body());
      assertTrue(answer.body().contains("<Code>InvalidArgument</Code>"), headers + " -> " + answer.body());
    }
  }

  @Test
  void getObjectIgnoresTheAttributesOfGetObjectAttributes() throws Exception {
    s3("", "PUT", "/malformed/attributes", "content").send();
    HttpResponse<String> answer = new Request("", "GET", "/malformed/attributes",
        Map.of("x-amz-object-attributes", "ETag"), "", null).send();
    assertEquals(200, answer.statusCode(), answer.body());
    assertEquals("content", answer.body());
  }

  @Test
  void aMetadataHeaderWithoutANameIsAnErrorOfTheClient() throws Exception {
    s3("", "PUT", "/malformed/source", "x").send();
    for (Map<String, String> headers : List.of(Map.of("x-amz-meta-", "v"), Map.of("x-amz-meta-", "v",
        "x-amz-copy-source", "/malformed/source", "x-amz-metadata-directive", "REPLACE"))) {
      HttpResponse<String> answer = new Request("", "PUT", "/malformed/metadata", headers, "", null).send();
      assertEquals(400, answer.statusCode(), headers + " -> " + answer.body());
      assertTrue(answer.body().contains("<Code>InvalidArgument</Code>"), headers + " -> " + answer.body());
    }
  }

  /** The object wasn't uploaded in parts, so the answer has none that the headers would page. */
  @ParameterizedTest
  @ValueSource(strings = {"x-amz-max-parts", "x-amz-part-number-marker"})
  void aBadPagingHeaderOfGetObjectAttributesIsAnErrorOfTheClient(String header) throws Exception {
    s3("", "PUT", "/malformed/attributes", "x").send();
    for (String value : List.of("zz", "-1", "1.5", "99999999999", "1")) {
      HttpResponse<String> answer = new Request("", "GET", "/malformed/attributes?attributes",
          Map.of("x-amz-object-attributes", "ETag", header, value), "", null).send();
      assertEquals("1".equals(value) ? 200 : 400, answer.statusCode(), value + " -> " + answer.body());
      assertEquals(!"1".equals(value), answer.body().contains("<Code>InvalidArgument</Code>"), answer.body());
    }
  }

  /*
   * Forms of STS.
   */

  @Test
  void anStsRequestWithABadValueIsAnErrorOfTheClient() throws Exception {
    Map<String, String> parameters = new LinkedHashMap<>();
    parameters.put("Action", "AssumeRole");
    parameters.put("Version", "2011-06-15");
    parameters.put("RoleArn", encode("arn:aws:iam::123456789012:role/test"));
    parameters.put("RoleSessionName", "session");
    parameters.put("DurationSeconds", "900");
    parameters.put("Policy", encode("{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"s3:*\","
        + "\"Resource\":\"*\"}]}"));
    Request request = new Request("STS AssumeRole", "POST", "/",
        Map.of("Content-Type", "application/x-www-form-urlencoded"), form(parameters), null);
    assertAccepted(request);

    Map<String, String> bodies = new LinkedHashMap<>();
    for (String name : parameters.keySet()) {
      for (String value : List.of("", "zz", "%zz", "%", "-1", "1.5", "99999999999999999999", "%7B%7D", "%5B%5D",
          encode("{\"Statement\":1}"), encode("[".repeat(1500)))) {
        Map<String, String> spoiled = new LinkedHashMap<>(parameters);
        spoiled.put(name, value);
        bodies.put(name + " = " + abbreviate(value), form(spoiled));
      }
      Map<String, String> without = new LinkedHashMap<>(parameters);
      without.remove(name);
      bodies.put(name + " removed", form(without));
    }
    for (String body : List.of("", "&", "=", "%", "zz")) {
      bodies.put("body = " + body, body);
    }
    assertErrorsOfTheClient(request, bodies);
  }

  private static String form(Map<String, String> parameters) {
    List<String> pairs = new ArrayList<>();
    parameters.forEach((name, value) -> pairs.add(name + "=" + value));
    return String.join("&", pairs);
  }

  /*
   * The error that each protocol answers.
   */

  @Test
  void eachProtocolAnswersItsOwnError() throws Exception {
    HttpResponse<String> kms = kms("GenerateRandom", "{\"NumberOfBytes\":99999999999}").send();
    assertEquals(400, kms.statusCode());
    assertEquals("ValidationException", JSON.readTree(kms.body()).path("__type").asString(), kms.body());

    HttpResponse<String> s3Tables =
        s3Tables("", "PUT", "/namespaces/" + TABLE_BUCKET, "{\"namespace\":[{\"a\":1}]}").send();
    assertEquals(400, s3Tables.statusCode());
    assertEquals("BadRequestException", JSON.readTree(s3Tables.body()).path("__type").asString(), s3Tables.body());

    HttpResponse<String> iceberg = iceberg("", "/namespaces", "{\"namespace\":[{\"a\":1}]}").send();
    assertEquals(400, iceberg.statusCode());
    assertEquals("IllegalArgumentException", JSON.readTree(iceberg.body()).at("/error/type").asString(), iceberg.body());

    HttpResponse<String> vectors = vectors("GetVectors",
        "{\"vectorBucketName\":\"vector-bucket\",\"indexName\":\"index\",\"keys\":[null]}").send();
    assertEquals(400, vectors.statusCode());
    assertEquals("ValidationException", vectors.headers().firstValue("x-amzn-errortype").orElse(null), vectors.body());

    HttpResponse<String> mcp = tool("list_objects",
        "{\"bucket\":\"malformed\",\"max_keys\":99999999999999999999}").send();
    assertEquals(200, mcp.statusCode());
    assertTrue(JSON.readTree(mcp.body()).at("/result/isError").asBoolean(), mcp.body());

    HttpResponse<String> sts = new Request("STS", "POST", "/",
        Map.of("Content-Type", "application/x-www-form-urlencoded"), "Version=2011-06-15", null).send();
    assertEquals(400, sts.statusCode());
    assertTrue(sts.body().contains("<Code>MissingAction</Code>"), sts.body());

    HttpResponse<String> s3 = s3("", "POST", "/malformed?delete", "<Delete><Object/></Delete>").send();
    assertEquals(400, s3.statusCode());
    assertTrue(s3.body().contains("<Code>MalformedXML</Code>"), s3.body());
  }

  /**
   * Jackson reads {@code null} and an empty string as {@code 0} unless told otherwise, which would replace a missing
   * value of a vector silently.
   */
  @ParameterizedTest
  @ValueSource(strings = {"[null,1]", "[1,null]", "[\"\",1]", "[\"1\",1]", "[\"NaN\",1]", "[true,1]", "[[1],1]",
      "[{},1]", "[1e39,1]", "[1]", "[]", "null", "\"\"", "1", "{}"})
  void aVectorTakesOnlyFiniteNumbers(String values) throws Exception {
    vectors("PutVectors", VECTORS).send();

    HttpResponse<String> put = vectors("PutVectors", VECTORS.replace("[1,2]", values)).send();
    assertEquals(400, put.statusCode(), put.body());
    assertEquals("ValidationException", put.headers().firstValue("x-amzn-errortype").orElse(null), put.body());
    JsonNode kept = JSON.readTree(vectors("GetVectors", """
        {"vectorBucketName":"vector-bucket","indexName":"index","keys":["a"],"returnData":true}""").send().body());
    assertEquals(JSON.readTree("[1.0,2.0]"), kept.at("/vectors/0/data/float32"), kept.toString());

    HttpResponse<String> query = vectors("QueryVectors", """
        {"vectorBucketName":"vector-bucket","indexName":"index","topK":1,"queryVector":{"float32":%s}}"""
        .formatted(values)).send();
    assertEquals(400, query.statusCode(), query.body());
  }

  /** A missing value is an ordinary mistake of a client, so the answer tells where it is. */
  @Test
  void theErrorOfAVectorWithAMissingValueNamesIt() throws Exception {
    HttpResponse<String> put = vectors("PutVectors", VECTORS.replace("[1,2]", "[1,null]")).send();
    assertTrue(put.body().contains("key 'a' contains invalid value at index 1"), put.body());
  }

  /**
   * One object without a key rejects the whole request, so none of the others is deleted.
   */
  @Test
  void deleteObjectsWithoutAKeyDeletesNothing() throws Exception {
    s3("", "PUT", "/malformed/kept", "x").send();

    HttpResponse<String> deleted = s3("", "POST", "/malformed?delete",
        "<Delete><Object><Key>kept</Key></Object><Object/></Delete>").send();

    assertEquals(400, deleted.statusCode(), deleted.body());
    assertEquals(200, s3("", "GET", "/malformed/kept", "").send().statusCode());
  }

  /** The URL isn't one that {@link URI} accepts, so it is sent as it is. */
  @ParameterizedTest
  @ValueSource(strings = {"/malformed/%zz", "/malformed/%", "/%zz", "/malformed?prefix=%zz", "/malformed?%zz=a",
      "/iceberg/v1/%zz", "/_mcp?a=%zz"})
  void aMalformedUrlIsInvalidUri(String target) throws Exception {
    try (Socket socket = new Socket("127.0.0.1", localS3.getPort())) {
      socket.setSoTimeout(30_000);
      socket.getOutputStream().write(("GET " + target + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")
          .getBytes(StandardCharsets.US_ASCII));
      String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);

      assertTrue(response.startsWith("HTTP/1.1 400 "), response);
      assertTrue(response.contains("<Code>InvalidURI</Code>"), response);
    }
  }

  /**
   * An empty tag set is a valid document, which removes the tags, unlike a document without one.
   */
  @ParameterizedTest
  @CsvSource({"/malformed/tagged?tagging, 200", "/malformed?tagging, 204"})
  void anEmptyTagSetRemovesTheTags(String path, int accepted) throws Exception {
    s3("", "PUT", "/malformed/tagged", "x").send();
    String tagged = "<Tagging><TagSet><Tag><Key>a</Key><Value>b</Value></Tag></TagSet></Tagging>";
    assertEquals(accepted, s3("", "PUT", path, tagged).send().statusCode());

    for (String malformed : List.of("<Tagging/>", "<Tagging></Tagging>", "<Foo/>")) {
      HttpResponse<String> rejected = s3("", "PUT", path, malformed).send();
      assertEquals(400, rejected.statusCode(), malformed);
      assertTrue(rejected.body().contains("<Code>MalformedXML</Code>"), rejected.body());
      assertTrue(s3("", "GET", path, "").send().body().contains("<Key>a</Key>"), "The tags are kept.");
    }

    for (String empty : List.of("<Tagging><TagSet/></Tagging>", "<Tagging><TagSet></TagSet></Tagging>")) {
      assertEquals(accepted, s3("", "PUT", path, tagged).send().statusCode());
      HttpResponse<String> emptied = s3("", "PUT", path, empty).send();
      assertEquals(accepted, emptied.statusCode(), emptied.body());
      HttpResponse<String> tags = s3("", "GET", path, "").send();
      assertEquals(200, tags.statusCode(), tags.body());
      assertFalse(tags.body().contains("<Tag>"), tags.body());
    }
  }

  private static void assertAccepted(Request request) throws Exception {
    HttpResponse<String> accepted = request.send();
    assertEquals(2, accepted.statusCode() / 100, "The request to spoil must be valid: " + accepted.body());
    assertFalse(accepted.body().contains("\"isError\":true"), accepted.body());
  }

  /**
   * Send the request with each of the bodies, a few at a time, and report all the answers that blame the service. A
   * request that is rejected changes nothing, so the valid one is accepted in its place.
   *
   * @param bodies the bodies, by what is wrong with them.
   */
  private static void assertErrorsOfTheClient(Request request, Map<String, String> bodies) {
    List<String> failures = bodies.entrySet().parallelStream()
        .map(body -> failure(request, body.getKey(), body.getValue()))
        .filter(Objects::nonNull)
        .toList();
    assertTrue(failures.isEmpty(), failures.size() + " answers:\n" + String.join("\n", failures));
  }

  private static String failure(Request request, String what, String body) {
    HttpResponse<String> response;
    try {
      String unique = String.valueOf(UNIQUE.incrementAndGet());
      response = request.send(body, unique);
      if (response.statusCode() >= 400) {
        HttpResponse<String> corrected = request.withoutPreparation().send(request.body(), unique);
        if (corrected.statusCode() / 100 != 2) {
          return "  " + what + " -> " + response.statusCode() + ", and then the valid request -> "
              + corrected.statusCode() + " " + abbreviate(corrected.body());
        }
      }
    } catch (Exception e) {
      return "  " + what + " -> " + e;
    }
    boolean failed = response.statusCode() >= 400 || response.body().contains("\"isError\":true");
    // 501 tells the client that LocalS3 doesn't implement what it asks for.
    boolean serverError = response.statusCode() >= 500 && response.statusCode() != 501;
    return serverError || failed && INTERNALS.matcher(response.body()).find()
        ? "  " + what + " -> " + response.statusCode() + " " + abbreviate(response.body()) : null;
  }

  private static String abbreviate(String value) {
    return value.length() <= 220 ? value : value.substring(0, 220) + "...";
  }

  private static String encode(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8);
  }

}
