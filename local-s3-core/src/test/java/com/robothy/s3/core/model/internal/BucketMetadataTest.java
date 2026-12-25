package com.robothy.s3.core.model.internal;

import static org.junit.jupiter.api.Assertions.*;
import com.robothy.s3.core.exception.InvalidObjectKeyException;
import com.robothy.s3.core.model.BucketLifecycleConfiguration;
import com.robothy.s3.core.util.BucketPublicAccess;
import com.robothy.s3.core.util.JsonUtils;
import com.robothy.s3.datatypes.AccessControlPolicy;
import com.robothy.s3.datatypes.Grant;
import com.robothy.s3.datatypes.Grantee;
import com.robothy.s3.datatypes.Owner;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.concurrent.ConcurrentSkipListMap;
import org.junit.jupiter.api.Test;

class BucketMetadataTest {

  @Test
  void addObjectMetadata() {
    BucketMetadata bucketMetadata = new BucketMetadata();
    assertThrows(InvalidObjectKeyException.class, () -> bucketMetadata.putObjectMetadata("", new ObjectMetadata()));
    bucketMetadata.putObjectMetadata(" ", new ObjectMetadata());
    assertTrue(bucketMetadata.getObjectMetadata(" ").isPresent());

    ObjectMetadata objectMetadata = new ObjectMetadata();
    bucketMetadata.putObjectMetadata("abc.txt", objectMetadata);
    Optional<ObjectMetadata> optionalObjectMetadata = bucketMetadata.getObjectMetadata("abc.txt");
    assertTrue(optionalObjectMetadata.isPresent());
    assertTrue(bucketMetadata.getObjectMap().containsKey("abc.txt"));

    optionalObjectMetadata = bucketMetadata.getObjectMetadata("not exists");
    assertTrue(optionalObjectMetadata.isEmpty());
  }

  @Test
  void serialize() {

    BucketMetadata bucketMetadata = new BucketMetadata();
    bucketMetadata.setBucketName("bucket");
    bucketMetadata.setCreationDate(System.currentTimeMillis());
    bucketMetadata.setTagging(List.of(Map.of("A", "a"), Map.of("B", "b")));

    Grantee grantee = new Grantee();
    grantee.setType("AA");
    grantee.setUri("http://localhost");
    Grant grant = new Grant();
    grant.setGrantee(grantee);
    grant.setPermission("Read");
    AccessControlPolicy acl = AccessControlPolicy.builder()
        .owner(new Owner("Alice", "101"))
        .grants(List.of(grant))
        .build();
    bucketMetadata.setAcl(acl);
    bucketMetadata.setPolicy("Policy JSON text");

    VersionedObjectMetadata versionedObj1 = new VersionedObjectMetadata();
    versionedObj1.setFileId(111L);
    versionedObj1.setContentType("application/json");
    versionedObj1.setCreationDate(2L);
    ObjectMetadata obj1 = new ObjectMetadata("12", versionedObj1);
    ObjectMetadata obj2 = new ObjectMetadata("11", versionedObj1);
    bucketMetadata.putObjectMetadata("a.txt", obj1);
    bucketMetadata.putObjectMetadata("b.json", obj2);

    UploadMetadata uploadMetadata = new UploadMetadata();
    uploadMetadata.setCreateDate(1000);
    UploadPartMetadata part1 = new UploadPartMetadata();
    UploadPartMetadata part2 = new UploadPartMetadata();
    uploadMetadata.getParts().put(1, part1);
    uploadMetadata.getParts().put(2, part2);
    part2.setEtag("123");
    part2.setLastModified(102);
    part2.setFileId(1L);
    part2.setSize(10);
    NavigableMap<String, UploadMetadata> upload = new ConcurrentSkipListMap<>();
    upload.put("upload-id", uploadMetadata);
    bucketMetadata.getUploads().put("a.txt", upload);

    bucketMetadata.setReplication("Replication Configuration");
    bucketMetadata.setEncryption("Encryption");
    bucketMetadata.setNotification("<NotificationConfiguration/>");
    bucketMetadata.setLifecycle(new BucketLifecycleConfiguration("<LifecycleConfiguration/>", "varies_by_storage_class"));

    String json = JsonUtils.toJson(bucketMetadata);
    BucketMetadata deserialized = JsonUtils.fromJson(json, BucketMetadata.class);
    // The metadata carries no equals of its own, so the round trip is asserted on the document it
    // serializes to, which is what the file system mode stores anyway.
    assertEquals(json, JsonUtils.toJson(deserialized));
  }


  @Test
  void undoRestoresWhatTheRecordedChangeChanged() {
    BucketMetadata bucket = new BucketMetadata();
    bucket.setBucketName("bucket");
    bucket.setPolicy("before");
    bucket.getStoredConfigurations().put("website", "<before/>");
    bucket.putObjectMetadata("kept", new ObjectMetadata());
    UploadMetadata upload = new UploadMetadata();
    upload.getParts().put(1, new UploadPartMetadata());
    bucket.getUploads().put("uploaded", new ConcurrentSkipListMap<>(Map.of("u1", upload)));

    BucketMetadata.Undo undo = bucket.recordUndo();
    assertThrows(IllegalStateException.class, bucket::recordUndo);
    bucket.setPolicy("after");
    bucket.getStoredConfigurations().put("website", "<after/>");
    bucket.putObjectMetadata("added", new ObjectMetadata());
    bucket.removeObjectMetadata("kept");
    bucket.markUploadsChanged("uploaded");
    upload.getParts().put(2, new UploadPartMetadata());
    bucket.getUploads().get("uploaded").remove("u1");
    bucket.markUploadsChanged("new");
    bucket.getUploads().put("new", new ConcurrentSkipListMap<>());
    undo.undo();

    assertEquals("before", bucket.getPolicy().orElseThrow());
    assertEquals("<before/>", bucket.getStoredConfigurations().get("website"));
    assertTrue(bucket.getObjectMetadataRef("kept").isPresent());
    assertFalse(bucket.getObjectMetadataRef("added").isPresent());
    assertSame(upload, bucket.getUploads().get("uploaded").get("u1"));
    assertEquals(List.of(1), List.copyOf(upload.getParts().keySet()));
    assertFalse(bucket.getUploads().containsKey("new"));
    assertThrows(IllegalStateException.class, undo::forget, "A recording ends once.");

    BucketMetadata.Undo kept = bucket.recordUndo();
    bucket.setPolicy("after");
    kept.forget();
    assertEquals("after", bucket.getPolicy().orElseThrow());
  }

  @Test
  void undoRestoresTheVersionsThatTheRecordedChangeTouched() {
    BucketMetadata bucket = new BucketMetadata();
    bucket.setBucketName("bucket");
    VersionedObjectMetadata first = version("e1");
    VersionedObjectMetadata second = version("e2");
    ObjectMetadata object = new ObjectMetadata("1", first);
    object.putVersionedObjectMetadata("2", second);
    object.setVirtualVersion("2");
    bucket.putObjectMetadata("key", object);

    BucketMetadata.Undo undo = bucket.recordUndo();
    BucketChangeScope.change(this, "bucket", () -> {
      ObjectMetadata changing = bucket.getObjectMetadata("key").orElseThrow();
      changing.markVersionChanged("2");
      second.setTagging(new String[][] {{"k", "v"}});
      changing.removeVersionedObjectMetadata("1");
      changing.putVersionedObjectMetadata("3", version("e3"));
      changing.setVirtualVersion("3");
      return null;
    });
    undo.undo();

    ObjectMetadata restored = bucket.getObjectMetadataRef("key").orElseThrow().get();
    assertSame(object, restored);
    assertEquals(List.of("2", "1"), List.copyOf(restored.getVersionedObjectMap().keySet()));
    assertSame(first, restored.getVersionedObjectMetadata("1").orElseThrow());
    assertTrue(restored.getVersionedObjectMetadata("2").orElseThrow().getTagging().isEmpty());
    assertEquals("e2", restored.getVersionedObjectMetadata("2").orElseThrow().getEtag());
    assertEquals("2", restored.getVirtualVersion().orElseThrow());

    BucketMetadata.Undo kept = bucket.recordUndo();
    BucketChangeScope.change(this, "bucket", () -> {
      bucket.getObjectMetadata("key").orElseThrow().putVersionedObjectMetadata("4", version("e4"));
      return null;
    });
    kept.forget();
    restored.putVersionedObjectMetadata("5", version("e5"));
    bucket.recordUndo().undo();
    assertEquals(List.of("5", "4", "2", "1"), List.copyOf(restored.getVersionedObjectMap().keySet()),
        "A forgotten recording stops recording the versions it touched.");
  }

  @Test
  void parsesThePolicyOncePerDocument() {
    BucketMetadata bucket = new BucketMetadata();
    bucket.setBucketName("site");
    assertFalse(BucketPublicAccess.allowsAnonymousRead(bucket, "a.txt"));

    bucket.setPolicy(readPolicy("public/*"));
    assertSame(bucket.getAnonymousReadPolicy(), bucket.getAnonymousReadPolicy());
    assertTrue(BucketPublicAccess.allowsAnonymousRead(bucket, "public/a.txt"));
    assertFalse(BucketPublicAccess.allowsAnonymousRead(bucket, "a.txt"));

    BucketMetadata.Undo undo = bucket.recordUndo();
    bucket.setPolicy(readPolicy("*"));
    assertTrue(BucketPublicAccess.allowsAnonymousRead(bucket, "a.txt"), "A replaced policy applies at once.");
    undo.undo();
    assertFalse(BucketPublicAccess.allowsAnonymousRead(bucket, "a.txt"), "An undone policy no longer applies.");
    assertTrue(BucketPublicAccess.allowsAnonymousRead(bucket, "public/a.txt"));

    assertFalse(JsonUtils.toJson(bucket).contains("parsedPolicy"));
    assertFalse(JsonUtils.toJson(bucket).contains("anonymousReadPolicy"));

    bucket.setPolicy(null);
    assertFalse(BucketPublicAccess.allowsAnonymousRead(bucket, "public/a.txt"), "A deleted policy no longer applies.");
  }

  private static String readPolicy(String keys) {
    return "{\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":\"*\",\"Action\":\"s3:GetObject\","
        + "\"Resource\":\"arn:aws:s3:::site/" + keys + "\"}]}";
  }

  private static VersionedObjectMetadata version(String etag) {
    VersionedObjectMetadata version = new VersionedObjectMetadata();
    version.setEtag(etag);
    return version;
  }

  @Test
  void onlyTheThreadThatRecordsAChangeIsRecorded() throws Exception {
    BucketMetadata bucket = new BucketMetadata();
    bucket.setBucketName("bucket");
    BucketMetadata.Undo undo = bucket.recordUndo();
    Thread other = new Thread(() -> bucket.putObjectMetadata("other", new ObjectMetadata()));
    other.start();
    other.join();
    undo.undo();
    assertTrue(bucket.getObjectMetadataRef("other").isPresent());
  }

  @Test
  void ordersTheUploadsOfAKeyByAgeAfterAnUndoAndAJsonRoundTrip() {
    List<String> byAge = List.of("999999999999999999", "1000000000000000000");
    BucketMetadata bucket = new BucketMetadata();
    bucket.setBucketName("bucket");
    NavigableMap<String, UploadMetadata> uploads = UploadMetadata.newUploadsOfKey();
    byAge.forEach(id -> uploads.put(id, new UploadMetadata()));
    bucket.getUploads().put("big.bin", uploads);

    BucketMetadata.Undo undo = bucket.recordUndo();
    bucket.markUploadsChanged("big.bin");
    bucket.getUploads().get("big.bin").clear();
    undo.undo();
    assertEquals(byAge, List.copyOf(bucket.getUploads().get("big.bin").keySet()));

    BucketMetadata read = JsonUtils.fromJson(JsonUtils.toJson(bucket), BucketMetadata.class);
    assertEquals(byAge, List.copyOf(read.getUploads().get("big.bin").keySet()));
  }

}
