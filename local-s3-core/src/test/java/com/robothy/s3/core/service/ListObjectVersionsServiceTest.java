package com.robothy.s3.core.service;

import static org.junit.jupiter.api.Assertions.*;
import com.robothy.s3.core.model.Bucket;
import com.robothy.s3.core.model.answers.DeleteObjectAns;
import com.robothy.s3.core.model.answers.ListObjectVersionsAns;
import com.robothy.s3.core.model.answers.PutObjectAns;
import com.robothy.s3.core.model.request.PutObjectOptions;
import com.robothy.s3.datatypes.response.DeleteMarkerEntry;
import com.robothy.s3.datatypes.response.ObjectVersion;
import com.robothy.s3.datatypes.response.VersionItem;
import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.Stream;

import com.robothy.s3.core.Digests;
import com.robothy.s3.core.exception.LocalS3InvalidArgumentException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class ListObjectVersionsServiceTest extends LocalS3ServiceTestBase {

  @ParameterizedTest
  @MethodSource("localS3Services")
  void listObjectVersions(BucketService bucketService, ObjectService objectService) {
    String bucket = "my-bucket";
    bucketService.createBucket(bucket);
    bucketService.setVersioningEnabled(bucket, true);

    String key1 = "dir1/key1";
    String key2 = "dir2/key2";

    ByteArrayInputStream data = new ByteArrayInputStream("Robothy".getBytes());
    PutObjectOptions putObjectOptions = PutObjectOptions.builder()
        .contentType("plain/text")
        .content(data)
        .size(7)
        .build();
    PutObjectAns putObjectAns1 = objectService.putObject(bucket, key1, putObjectOptions); // key1 version 1
    data.reset();
    PutObjectAns putObjectAns2 = objectService.putObject(bucket, key1, putObjectOptions); // key1 version 2
    DeleteObjectAns deleteObjectAns = objectService.deleteObject(bucket, key1); // key1 version 3

    data.reset();
    PutObjectAns putObjectAns3 = objectService.putObject(bucket, key2, putObjectOptions); // key2 version 1

    data.reset();
    PutObjectAns putObjectAns4 = objectService.putObject(bucket, key2, putObjectOptions); // key2 version 2

    /*-- List all versions. --*/

    // List the 1st batch
    ListObjectVersionsAns listObjectVersionsAns = objectService.listObjectVersions(bucket, null, null, 2, null, null);
    assertEquals(2, listObjectVersionsAns.getVersions().size());
    assertEquals(0, listObjectVersionsAns.getCommonPrefixes().size());
    assertInstanceOf(DeleteMarkerEntry.class, listObjectVersionsAns.getVersions().get(0));
    assertInstanceOf(ObjectVersion.class, listObjectVersionsAns.getVersions().get(1));

    assertEquals(deleteObjectAns.getVersionId(), ((DeleteMarkerEntry)listObjectVersionsAns.getVersions().get(0)).versionId());
    ObjectVersion key1Version2 = (ObjectVersion) listObjectVersionsAns.getVersions().get(1);
    assertEquals(putObjectAns2.getVersionId(), key1Version2.versionId());
    assertEquals("\"" + Digests.md5Hex("Robothy") + "\"", key1Version2.etag());
    assertTrue(listObjectVersionsAns.getNextKeyMarker().isPresent());
    assertEquals(key1, listObjectVersionsAns.getNextKeyMarker().get());
    assertTrue(listObjectVersionsAns.getNextVersionIdMarker().isPresent());
    assertEquals(putObjectAns2.getVersionId(), listObjectVersionsAns.getNextVersionIdMarker().get());

    // List the 2nd batch.
    ListObjectVersionsAns listObjectVersionsAns1 = objectService.listObjectVersions(bucket, null,
        listObjectVersionsAns.getNextKeyMarker().get(), 2, null, listObjectVersionsAns.getNextVersionIdMarker().get());
    assertEquals(2, listObjectVersionsAns1.getVersions().size());
    assertEquals(0, listObjectVersionsAns1.getCommonPrefixes().size());
    assertInstanceOf(ObjectVersion.class, listObjectVersionsAns1.getVersions().get(0));
    assertInstanceOf(ObjectVersion.class, listObjectVersionsAns1.getVersions().get(1));
    assertEquals(putObjectAns1.getVersionId(), ((ObjectVersion)listObjectVersionsAns1.getVersions().get(0)).versionId());
    assertEquals(putObjectAns4.getVersionId(), ((ObjectVersion)listObjectVersionsAns1.getVersions().get(1)).versionId());
    assertTrue(listObjectVersionsAns1.getNextKeyMarker().isPresent());
    assertEquals(key2, listObjectVersionsAns1.getNextKeyMarker().get());
    assertTrue(listObjectVersionsAns1.getNextVersionIdMarker().isPresent());
    assertEquals(putObjectAns4.getVersionId(), listObjectVersionsAns1.getNextVersionIdMarker().get());

    // List the last batch
    ListObjectVersionsAns listObjectVersionsAns2 = objectService.listObjectVersions(bucket, null,
        listObjectVersionsAns1.getNextKeyMarker().get(), 2, null, listObjectVersionsAns1.getNextVersionIdMarker().get());
    assertEquals(1, listObjectVersionsAns2.getVersions().size());
    assertEquals(0, listObjectVersionsAns2.getCommonPrefixes().size());
    assertInstanceOf(ObjectVersion.class, listObjectVersionsAns2.getVersions().get(0));
    assertEquals(putObjectAns3.getVersionId(), ((ObjectVersion) listObjectVersionsAns2.getVersions().get(0)).versionId());
    assertTrue(listObjectVersionsAns2.getNextKeyMarker().isEmpty());
    assertTrue(listObjectVersionsAns2.getNextVersionIdMarker().isEmpty());


    /*------- List with prefix -------*/
    ListObjectVersionsAns listObjectVersionsAns3 = objectService.listObjectVersions(bucket, null, null, 2, "dir1", null);
    assertEquals(2, listObjectVersionsAns3.getVersions().size());
    assertEquals(0, listObjectVersionsAns3.getCommonPrefixes().size());
    assertInstanceOf(DeleteMarkerEntry.class, listObjectVersionsAns3.getVersions().get(0));
    assertEquals(deleteObjectAns.getVersionId(), ((DeleteMarkerEntry)listObjectVersionsAns3.getVersions().get(0)).versionId());
    assertInstanceOf(ObjectVersion.class, listObjectVersionsAns3.getVersions().get(1));
    assertEquals(putObjectAns2.getVersionId(), ((ObjectVersion) listObjectVersionsAns3.getVersions().get(1)).versionId());
    assertTrue(listObjectVersionsAns3.getNextKeyMarker().isPresent());
    assertEquals(key1, listObjectVersionsAns3.getNextKeyMarker().get());
    assertTrue(listObjectVersionsAns3.getNextVersionIdMarker().isPresent());
    assertEquals(putObjectAns2.getVersionId(), listObjectVersionsAns3.getNextVersionIdMarker().get());

    ListObjectVersionsAns listObjectVersionsAns4 = objectService.listObjectVersions(bucket, null, listObjectVersionsAns3.getNextKeyMarker().get(),
        2, "dir1", listObjectVersionsAns3.getNextVersionIdMarker().get());
    assertEquals(1, listObjectVersionsAns4.getVersions().size());
    assertEquals(0, listObjectVersionsAns4.getCommonPrefixes().size());
    assertInstanceOf(ObjectVersion.class, listObjectVersionsAns4.getVersions().get(0));
    assertEquals(putObjectAns1.getVersionId(), ((ObjectVersion) listObjectVersionsAns4.getVersions().get(0)).versionId());
    assertTrue(listObjectVersionsAns4.getNextKeyMarker().isEmpty());
    assertTrue(listObjectVersionsAns4.getNextVersionIdMarker().isEmpty());

    /*-- List versions with delimiter --*/
    ListObjectVersionsAns listObjectVersionsAns5 = objectService.listObjectVersions(bucket, "/", null, 1, null, null);
    assertEquals(0, listObjectVersionsAns5.getVersions().size());
    assertEquals(1, listObjectVersionsAns5.getCommonPrefixes().size());
    assertEquals("dir1/", listObjectVersionsAns5.getCommonPrefixes().get(0));
    assertTrue(listObjectVersionsAns5.getNextKeyMarker().isPresent());
    assertEquals(key1, listObjectVersionsAns5.getNextKeyMarker().get());
    assertTrue(listObjectVersionsAns5.getNextVersionIdMarker().isEmpty());
  }

  /**
   * Paging through the versions with a delimiter lists each common prefix once, on one page, and the keys it rolls up
   * are skipped rather than listed again as further common prefixes. A delimiter may be longer than one character.
   */
  @ParameterizedTest
  @MethodSource("localS3Services")
  void listsEachCommonPrefixOnce(BucketService bucketService, ObjectService objectService) {
    String bucket = "my-bucket";
    bucketService.createBucket(bucket);
    for (String key : List.of("a.txt", "dir1/k1", "dir1/k2", "dir1/k3", "dir2/k1", "dir3--k1", "dir3--k2", "z.txt")) {
      objectService.putObject(bucket, key, PutObjectOptions.builder()
          .content(new ByteArrayInputStream("Robothy".getBytes()))
          .size(7)
          .build());
    }

    ListObjectVersionsAns all = objectService.listObjectVersions(bucket, "/", null, 100, null, null);
    assertEquals(List.of("dir1/", "dir2/"), all.getCommonPrefixes());
    assertEquals(List.of("a.txt", "dir3--k1", "dir3--k2", "z.txt"), keys(all));
    assertTrue(all.getNextKeyMarker().isEmpty());

    ListObjectVersionsAns longDelimiter = objectService.listObjectVersions(bucket, "--", null, 100, "dir3", null);
    assertEquals(List.of("dir3--"), longDelimiter.getCommonPrefixes());
    assertTrue(longDelimiter.getVersions().isEmpty());

    ListObjectVersionsAns withPrefix = objectService.listObjectVersions(bucket, "/", null, 100, "dir1/", null);
    assertEquals(List.of("dir1/k1", "dir1/k2", "dir1/k3"), keys(withPrefix));
    assertTrue(withPrefix.getCommonPrefixes().isEmpty());

    List<String> listed = new ArrayList<>();
    String keyMarker = null;
    String versionIdMarker = null;
    for (int page = 0; page < 20; page++) {
      ListObjectVersionsAns ans = objectService.listObjectVersions(bucket, "/", keyMarker, 1, null, versionIdMarker);
      listed.addAll(ans.getCommonPrefixes());
      listed.addAll(keys(ans));
      if (ans.getNextKeyMarker().isEmpty()) {
        break;
      }
      keyMarker = ans.getNextKeyMarker().get();
      versionIdMarker = ans.getNextVersionIdMarker().orElse(null);
    }
    assertEquals(List.of("a.txt", "dir1/", "dir2/", "dir3--k1", "dir3--k2", "z.txt"), listed);
  }

  /**
   * A client that empties a bucket deletes the versions of each page before it asks for the next one, with the
   * markers of a version that is gone, e.g. the clean-up of ceph/s3-tests. The listing goes on after the markers,
   * whether versioning is enabled or never was, where the version ID marker is {@code null}.
   */
  @ParameterizedTest
  @MethodSource("localS3Services")
  void listsAfterMarkersOfDeletedVersions(BucketService bucketService, ObjectService objectService) {
    for (boolean versioned : List.of(true, false)) {
      String bucket = versioned ? "versioned-bucket" : "unversioned-bucket";
      bucketService.createBucket(bucket);
      if (versioned) {
        bucketService.setVersioningEnabled(bucket, true);
      }
      for (int i = 0; i < 10; i++) {
        for (int version = 0; version < (versioned ? 2 : 1); version++) {
          objectService.putObject(bucket, "key" + i, PutObjectOptions.builder()
              .content(new ByteArrayInputStream("Robothy".getBytes()))
              .size(7)
              .build());
        }
      }

      int deleted = 0;
      String keyMarker = null;
      String versionIdMarker = null;
      for (int page = 0; page < 20; page++) {
        ListObjectVersionsAns ans = objectService.listObjectVersions(bucket, null, keyMarker, 3, null, versionIdMarker);
        for (VersionItem item : ans.getVersions()) {
          ObjectVersion version = (ObjectVersion) item;
          objectService.deleteObject(bucket, version.key(), version.versionId());
          deleted++;
        }
        if (ans.getNextKeyMarker().isEmpty()) {
          break;
        }
        keyMarker = ans.getNextKeyMarker().get();
        versionIdMarker = ans.getNextVersionIdMarker().orElse(null);
      }

      assertEquals(versioned ? 20 : 10, deleted);
      assertTrue(objectService.listObjectVersions(bucket, null, null, 100, null, null).getVersions().isEmpty());
      // A key marker of a key that never was lists the keys after it.
      assertTrue(objectService.listObjectVersions(bucket, null, "no-such-key", 100, null, "null").getVersions().isEmpty());
    }
  }

  @ParameterizedTest
  @MethodSource("localS3Services")
  void nullVersionAtTheEndOfAPageIsListedAsNull(BucketService bucketService, ObjectService objectService) {
    String bucket = "suspended-bucket";
    bucketService.createBucket(bucket);
    bucketService.setVersioningEnabled(bucket, true);
    String older = put(objectService, bucket, "a").getVersionId();
    bucketService.setVersioningEnabled(bucket, false);
    put(objectService, bucket, "a"); // the null version, the latest
    put(objectService, bucket, "b");

    ListObjectVersionsAns first = objectService.listObjectVersions(bucket, null, null, 1, null, null);
    assertEquals("null", ((ObjectVersion) first.getVersions().get(0)).versionId());
    assertEquals("a", first.getNextKeyMarker().orElseThrow());
    String marker = first.getNextVersionIdMarker().orElseThrow();
    assertNotEquals("null", marker, "the marker keeps the place of the null version");

    ListObjectVersionsAns second = objectService.listObjectVersions(bucket, null, "a", 1, null, marker);
    assertEquals(older, ((ObjectVersion) second.getVersions().get(0)).versionId());
    assertEquals(older, second.getNextVersionIdMarker().orElseThrow());

    // A client that builds the marker from the version it listed sends null.
    ListObjectVersionsAns byNull = objectService.listObjectVersions(bucket, null, "a", 1, null, "null");
    assertEquals(older, ((ObjectVersion) byNull.getVersions().get(0)).versionId());

    ListObjectVersionsAns third = objectService.listObjectVersions(bucket, null, "a", 1, null, older);
    assertEquals(List.of("b"), keys(third));
    assertTrue(third.getNextKeyMarker().isEmpty(), "the last page isn't truncated");
  }

  @ParameterizedTest
  @MethodSource("localS3Services")
  void nullVersionDeletedBetweenPagesListsNoVersionTwice(BucketService bucketService, ObjectService objectService) {
    String bucket = "suspended-bucket";
    String oldest = putNullVersionBetweenVersions(bucketService, objectService, bucket);

    ListObjectVersionsAns first = objectService.listObjectVersions(bucket, null, null, 2, null, null);
    assertEquals("null", ((ObjectVersion) first.getVersions().get(1)).versionId());
    objectService.deleteObject(bucket, "a", "null");

    ListObjectVersionsAns second = objectService.listObjectVersions(bucket, null,
        first.getNextKeyMarker().orElseThrow(), 2, null, first.getNextVersionIdMarker().orElseThrow());
    assertEquals(List.of(oldest), versionIds(second));
  }

  @ParameterizedTest
  @MethodSource("localS3Services")
  void nullVersionReplacedBetweenPagesListsNoVersionTwice(BucketService bucketService, ObjectService objectService) {
    String bucket = "suspended-bucket";
    String oldest = putNullVersionBetweenVersions(bucketService, objectService, bucket);

    ListObjectVersionsAns first = objectService.listObjectVersions(bucket, null, null, 2, null, null);
    assertEquals("null", ((ObjectVersion) first.getVersions().get(1)).versionId());
    bucketService.setVersioningEnabled(bucket, false);
    put(objectService, bucket, "a"); // replaces the null version, and becomes the latest

    ListObjectVersionsAns second = objectService.listObjectVersions(bucket, null,
        first.getNextKeyMarker().orElseThrow(), 2, null, first.getNextVersionIdMarker().orElseThrow());
    assertEquals(List.of(oldest), versionIds(second));
  }

  /**
   * Stores, from the newest, a version, the null version and the returned version of key {@code a}.
   */
  private static String putNullVersionBetweenVersions(BucketService bucketService, ObjectService objectService,
                                                      String bucket) {
    bucketService.createBucket(bucket);
    bucketService.setVersioningEnabled(bucket, true);
    String oldest = put(objectService, bucket, "a").getVersionId();
    bucketService.setVersioningEnabled(bucket, false);
    put(objectService, bucket, "a");
    bucketService.setVersioningEnabled(bucket, true);
    put(objectService, bucket, "a");
    return oldest;
  }

  private static List<String> versionIds(ListObjectVersionsAns ans) {
    return ans.getVersions().stream()
        .map(item -> switch (item) {
          case ObjectVersion version -> version.versionId();
          case DeleteMarkerEntry deleteMarker -> deleteMarker.versionId();
        })
        .toList();
  }

  @ParameterizedTest
  @MethodSource("localS3Services")
  void nullVersionMarkerOfADeletedNullVersionSkipsNoVersion(BucketService bucketService, ObjectService objectService) {
    String bucket = "suspended-bucket";
    bucketService.createBucket(bucket);
    bucketService.setVersioningEnabled(bucket, true);
    String older = put(objectService, bucket, "a").getVersionId();
    bucketService.setVersioningEnabled(bucket, false);
    put(objectService, bucket, "a");

    ListObjectVersionsAns first = objectService.listObjectVersions(bucket, null, null, 1, null, null);
    // A client that empties the bucket deletes the page before it asks for the next one.
    objectService.deleteObject(bucket, "a", "null");

    ListObjectVersionsAns second = objectService.listObjectVersions(bucket, null,
        first.getNextKeyMarker().orElseThrow(), 1, null, first.getNextVersionIdMarker().orElseThrow());
    assertEquals(older, ((ObjectVersion) second.getVersions().get(0)).versionId());
    assertEquals(List.of(true), latest(second));

    // So does a client that builds the marker from the version it listed.
    ListObjectVersionsAns byNull = objectService.listObjectVersions(bucket, null, "a", 1, null, "null");
    assertEquals(List.of(older), versionIds(byNull));
    assertEquals(List.of(true), latest(byNull));
  }

  @ParameterizedTest
  @MethodSource("localS3Services")
  void firstVersionLeftOfTheKeyMarkerIsTheLatest(BucketService bucketService, ObjectService objectService) {
    String bucket = "versioned-bucket";
    bucketService.createBucket(bucket);
    bucketService.setVersioningEnabled(bucket, true);
    put(objectService, bucket, "a");
    objectService.deleteObject(bucket, "a"); // a delete marker, which becomes the latest in turn
    put(objectService, bucket, "a");
    put(objectService, bucket, "a");

    ListObjectVersionsAns page = objectService.listObjectVersions(bucket, null, null, 1, null, null);
    assertEquals(List.of(true), latest(page));
    for (int left = 3; left > 0; left--) {
      String keyMarker = page.getNextKeyMarker().orElseThrow();
      String versionIdMarker = page.getNextVersionIdMarker().orElseThrow();
      // While the version of the previous page exists, none of the versions after it is the latest.
      assertEquals(Collections.nCopies(left, false),
          latest(objectService.listObjectVersions(bucket, null, keyMarker, 100, null, versionIdMarker)));

      objectService.deleteObject(bucket, "a", versionIds(page).getFirst());
      ListObjectVersionsAns rest = objectService.listObjectVersions(bucket, null, keyMarker, 100, null,
          versionIdMarker);
      assertEquals(left, rest.getVersions().size());
      assertEquals(objectService.listObjectVersions(bucket, null, null, 100, null, null).getVersions(),
          rest.getVersions(), "the same as a listing from the start");
      page = objectService.listObjectVersions(bucket, null, keyMarker, 1, null, versionIdMarker);
      assertEquals(List.of(true), latest(page));
    }
  }

  @ParameterizedTest
  @MethodSource("localS3Services")
  void versionPutBetweenPagesIsTheLatest(BucketService bucketService, ObjectService objectService) {
    String bucket = "versioned-bucket";
    bucketService.createBucket(bucket);
    bucketService.setVersioningEnabled(bucket, true);
    put(objectService, bucket, "a");
    put(objectService, bucket, "a");

    ListObjectVersionsAns first = objectService.listObjectVersions(bucket, null, null, 1, null, null);
    objectService.deleteObject(bucket, "a", versionIds(first).getFirst());
    put(objectService, bucket, "a");

    // The new version has its place before the marker, so this listing doesn't show it.
    assertEquals(List.of(false), latest(objectService.listObjectVersions(bucket, null, "a", 100, null,
        first.getNextVersionIdMarker().orElseThrow())));
  }

  private static List<Boolean> latest(ListObjectVersionsAns ans) {
    return ans.getVersions().stream()
        .map(item -> switch (item) {
          case ObjectVersion version -> version.latest();
          case DeleteMarkerEntry deleteMarker -> deleteMarker.latest();
        })
        .toList();
  }

  @ParameterizedTest
  @MethodSource("localS3Services")
  void keyMarkerWithoutVersionIdMarkerStartsAfterTheKey(BucketService bucketService, ObjectService objectService) {
    String bucket = "versioned-bucket";
    bucketService.createBucket(bucket);
    bucketService.setVersioningEnabled(bucket, true);
    put(objectService, bucket, "a");
    put(objectService, bucket, "a");
    put(objectService, bucket, "b");

    assertEquals(List.of("b"), keys(objectService.listObjectVersions(bucket, null, "a", 100, null, null)));
    // An empty marker, which some clients send on their first request, is no marker.
    assertEquals(List.of("a", "a", "b"), keys(objectService.listObjectVersions(bucket, null, "", 100, null, "")));
  }

  @ParameterizedTest
  @MethodSource("localS3Services")
  void malformedVersionIdMarkerIsAnInvalidArgument(BucketService bucketService, ObjectService objectService) {
    String bucket = "versioned-bucket";
    bucketService.createBucket(bucket);
    bucketService.setVersioningEnabled(bucket, true);
    String older = put(objectService, bucket, "a").getVersionId();
    String newer = put(objectService, bucket, "a").getVersionId();

    for (String malformed : new String[] {"abc", "12a", "-", "１２"}) {
      LocalS3InvalidArgumentException e = assertThrows(LocalS3InvalidArgumentException.class,
          () -> objectService.listObjectVersions(bucket, null, "a", 100, null, malformed), malformed);
      assertEquals("version-id-marker", e.getArgumentName());
    }
    // A well-formed marker, even of a version that doesn't exist, still has its place.
    assertEquals(List.of(newer, older), objectService.listObjectVersions(bucket, null, "a", 100, null,
        String.valueOf(Long.MAX_VALUE)).getVersions().stream()
        .map(item -> ((ObjectVersion) item).versionId()).toList());
  }

  @ParameterizedTest
  @MethodSource("localS3Services")
  void pageThatEndsWithTheLastVersionIsNotTruncated(BucketService bucketService, ObjectService objectService) {
    String bucket = "versioned-bucket";
    bucketService.createBucket(bucket);
    bucketService.setVersioningEnabled(bucket, true);
    put(objectService, bucket, "a");
    put(objectService, bucket, "a");
    put(objectService, bucket, "dir/b");

    ListObjectVersionsAns all = objectService.listObjectVersions(bucket, null, null, 3, null, null);
    assertEquals(3, all.getVersions().size());
    assertTrue(all.getNextKeyMarker().isEmpty());
    assertTrue(all.getNextVersionIdMarker().isEmpty());

    ListObjectVersionsAns withPrefix = objectService.listObjectVersions(bucket, "/", null, 3, null, null);
    assertEquals(2, withPrefix.getVersions().size());
    assertEquals(List.of("dir/"), withPrefix.getCommonPrefixes());
    assertTrue(withPrefix.getNextKeyMarker().isEmpty());

    ListObjectVersionsAns truncated = objectService.listObjectVersions(bucket, null, null, 2, null, null);
    assertEquals("a", truncated.getNextKeyMarker().orElseThrow());

    // The page of the key marker is full, and nothing is left after it.
    String last = ((ObjectVersion) truncated.getVersions().get(1)).versionId();
    ListObjectVersionsAns rest = objectService.listObjectVersions(bucket, null, "a", 1, null,
        ((ObjectVersion) truncated.getVersions().get(0)).versionId());
    assertEquals(last, ((ObjectVersion) rest.getVersions().get(0)).versionId());
    assertEquals("a", rest.getNextKeyMarker().orElseThrow(), "dir/b is left");
  }

  private static PutObjectAns put(ObjectService objectService, String bucket, String key) {
    return objectService.putObject(bucket, key, PutObjectOptions.builder()
        .content(new ByteArrayInputStream("Robothy".getBytes()))
        .size(7)
        .build());
  }

  private static List<String> keys(ListObjectVersionsAns ans) {
    return ans.getVersions().stream()
        .map(item -> switch (item) {
          case ObjectVersion version -> version.key();
          case DeleteMarkerEntry deleteMarker -> deleteMarker.key();
        })
        .toList();
  }

}
