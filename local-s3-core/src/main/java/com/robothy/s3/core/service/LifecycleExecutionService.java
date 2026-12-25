package com.robothy.s3.core.service;

import com.robothy.s3.core.assertions.BucketAssertions;
import com.robothy.s3.core.assertions.ObjectLockAssertions;
import com.robothy.s3.core.event.S3Change;
import com.robothy.s3.core.model.LifecycleRule;
import com.robothy.s3.core.model.answers.DeleteObjectAns;
import com.robothy.s3.core.model.answers.LifecycleActionAns;
import com.robothy.s3.core.model.internal.BucketMetadata;
import com.robothy.s3.core.model.internal.ObjectMetadata;
import com.robothy.s3.core.model.internal.ObjectMetadataRef;
import com.robothy.s3.core.model.internal.UploadMetadata;
import com.robothy.s3.core.model.internal.VersionedObjectMetadata;
import com.robothy.s3.core.util.ObjectContentUtils;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import org.slf4j.LoggerFactory;

/**
 * Applied on demand, at a time the caller chooses, so a test exercises expiration without waiting; see
 * {@code docs/semantics.md#lifecycle-configuration}.
 */
public interface LifecycleExecutionService extends LocalS3MetadataApplicable, StorageApplicable {

  String OPERATION = "LifecycleExpiration";

  // Each bucket under its own write lock. A bucket that fails, e.g. one deleted since it was listed, is logged and
  // skipped, so that it doesn't keep the rules of the other buckets from being applied.
  default List<LifecycleActionAns> applyLifecycle(Instant now) {
    List<LifecycleActionAns> actions = new ArrayList<>();
    for (BucketMetadata bucket : localS3Metadata().listBuckets()) {
      if (bucket.getLifecycle().isPresent()) {
        try {
          actions.addAll(applyLifecycle(bucket.getBucketName(), now));
        } catch (RuntimeException e) {
          LoggerFactory.getLogger(LifecycleExecutionService.class)
              .warn("Skipped the lifecycle configuration of bucket {}.", bucket.getBucketName(), e);
        }
      }
    }
    return actions;
  }

  // Keys scanned per hold of the write lock.
  int LIFECYCLE_BATCH_SIZE = 1000;

  // The keys are applied in batches, each under the write lock of the bucket and persisted on its own, so a run on a
  // large bucket doesn't hold up its writes for the whole scan. A batch re-reads the bucket and its rules, as they may
  // have changed, or the bucket may have been deleted or restored, while the lock was released.
  default List<LifecycleActionAns> applyLifecycle(String bucketName, Instant now) {
    Objects.requireNonNull(now, "now");
    long at = now.toEpochMilli();
    List<LifecycleActionAns> actions = new ArrayList<>();
    String after = null;
    boolean first = true;
    do {
      boolean firstBatch = first;
      String from = after;
      after = changeBucket(bucketName, () -> {
        BucketMetadata bucket = firstBatch
            ? BucketAssertions.assertBucketExists(localS3Metadata(), bucketName)
            : localS3Metadata().getBucketMetadata(bucketName).orElse(null);
        List<LifecycleRule> rules = enabledRules(bucket);
        if (rules.isEmpty()) {
          return null;
        }
        NavigableMap<String, ObjectMetadataRef> objects = bucket.getObjectMap();
        List<String> keys = (from == null ? objects : objects.tailMap(from, false)).keySet().stream()
            .limit(LIFECYCLE_BATCH_SIZE)
            .toList();
        for (String key : keys) {
          List<LifecycleRule> matching = rules.stream().filter(rule -> rule.filter().matchesKey(key)).toList();
          if (!matching.isEmpty() && bucket.getObjectMetadataRef(key).isPresent()) {
            applyToObject(bucket, key, matching, at, actions);
          }
        }
        if (keys.size() < LIFECYCLE_BATCH_SIZE) {
          abortUploads(bucket, rules, at, actions);
          return null;
        }
        return keys.getLast();
      });
      first = false;
    } while (after != null);
    return actions;
  }

  private static List<LifecycleRule> enabledRules(BucketMetadata bucket) {
    if (bucket == null || bucket.getLifecycle().isEmpty()) {
      return List.of();
    }
    return LifecycleRule.rulesOf(bucket.getLifecycle().get().configuration()).stream()
        .filter(LifecycleRule::enabled)
        .toList();
  }

  private void applyToObject(BucketMetadata bucket, String key, List<LifecycleRule> rules, long now,
                             List<LifecycleActionAns> actions) {
    String bucketName = bucket.getBucketName();
    // A run walks every object that a rule selects, so it reads them as a listing does, without evicting what the reads
    // of objects use; the metadata that a change takes hold of is in heap from then on, and is read again from there.
    ObjectMetadata object = bucket.getObjectMetadataRef(key).map(ObjectMetadataRef::scan).orElseThrow();
    VersionedObjectMetadata current = object.getLatest();
    if (!current.isDeleted()) {
      LifecycleRule expiring = rules.stream()
          .filter(rule -> isCurrentVersionExpired(rule, current, now))
          .filter(rule -> rule.filter().matches(key, current.getTagging().orElse(null), current.getSize()))
          .findFirst().orElse(null);
      if (expiring != null) {
        if (Objects.isNull(bucket.getVersioningEnabled())) {
          DeleteObjectService.deleteObjectFromUnVersionedBucket(bucket, storage(), key, null);
          publishChange(S3Change.objectDeleted(OPERATION, bucketName, key, null, false));
          actions.add(new LifecycleActionAns(bucketName, expiring.id(), LifecycleActionAns.Type.OBJECT_EXPIRED, key,
              null, null));
          return;
        }
        DeleteObjectAns marker = DeleteObjectService.deleteWithoutVersionId(storage(), bucket, key);
        object = bucket.getObjectMetadataRef(key).map(ObjectMetadataRef::scan).orElseThrow();
        publishChange(S3Change.objectDeleted(OPERATION, bucketName, key, marker.getVersionId(), true));
        actions.add(new LifecycleActionAns(bucketName, expiring.id(), LifecycleActionAns.Type.DELETE_MARKER_CREATED,
            key, marker.getVersionId(), null));
      }
    }
    if (Objects.isNull(bucket.getVersioningEnabled())) {
      return;
    }

    object = expireNoncurrentVersions(bucket, key, object, rules, now, actions);

    VersionedObjectMetadata marker = object.getLatest();
    if (object.getVersionedObjectMap().size() == 1 && marker.isDeleted()) {
      // A configuration stored before tag filters were refused with ExpiredObjectDeleteMarker may still have one; a
      // delete marker has no tags, so such a rule never selects it.
      LifecycleRule removing = rules.stream()
          .filter(rule -> (rule.expiredObjectDeleteMarker() && rule.filter().tags().isEmpty())
              || (isCurrentVersionExpired(rule, marker, now) && rule.filter().matches(key, null, marker.getSize())))
          .findFirst().orElse(null);
      if (removing != null) {
        String versionId = object.getLatestVersion();
        String returnedVersionId = returnedVersionId(object, versionId);
        bucket.removeObjectMetadata(key);
        publishChange(S3Change.objectDeleted(OPERATION, bucketName, key, returnedVersionId, false));
        actions.add(new LifecycleActionAns(bucketName, removing.id(),
            LifecycleActionAns.Type.EXPIRED_DELETE_MARKER_REMOVED, key, returnedVersionId, null));
      }
    }
  }

  /**
   * @param object the metadata of the object as it is now.
   * @return the metadata of the object once the expired versions are removed.
   */
  private ObjectMetadata expireNoncurrentVersions(BucketMetadata bucket, String key, ObjectMetadata object,
                                                  List<LifecycleRule> rules, long now,
                                                  List<LifecycleActionAns> actions) {
    if (rules.stream().allMatch(rule -> rule.noncurrentDays() == null)) {
      return object;
    }
    List<Map.Entry<String, VersionedObjectMetadata>> versions = List.copyOf(object.getVersionedObjectMap().entrySet());
    List<Map.Entry<String, LifecycleRule>> expired = new ArrayList<>();
    for (int i = 1; i < versions.size(); i++) {
      VersionedObjectMetadata version = versions.get(i).getValue();
      // A version becomes noncurrent when the next one is stored, and is the (i - 1)th newest noncurrent version.
      long noncurrentSince = versions.get(i - 1).getValue().getCreationDate();
      int newerNoncurrentVersions = i - 1;
      LifecycleRule expiring = rules.stream()
          .filter(rule -> rule.noncurrentDays() != null
              && LifecycleRule.dueAt(noncurrentSince, rule.noncurrentDays()) <= now
              && (rule.newerNoncurrentVersions() == null || newerNoncurrentVersions >= rule.newerNoncurrentVersions()))
          .filter(rule -> rule.filter().matches(key, version.getTagging().orElse(null), version.getSize()))
          .findFirst().orElse(null);
      if (expiring != null && !ObjectLockAssertions.isProtected(version, now, false)) {
        expired.add(Map.entry(versions.get(i).getKey(), expiring));
      }
    }
    if (expired.isEmpty()) {
      return object;
    }

    // Marks the object as changed, so that the metadata store writes it.
    object = bucket.getObjectMetadata(key).orElseThrow();
    for (Map.Entry<String, LifecycleRule> entry : expired) {
      String versionId = entry.getKey();
      String returnedVersionId = returnedVersionId(object, versionId);
      VersionedObjectMetadata removed = object.removeVersionedObjectMetadata(versionId);
      if (object.getVirtualVersion().map(versionId::equals).orElse(false)) {
        object.setVirtualVersion(null);
      }
      if (!removed.isDeleted()) {
        ObjectContentUtils.delete(storage(), removed);
      }
      publishChange(S3Change.objectDeleted(OPERATION, bucket.getBucketName(), key, returnedVersionId, false));
      actions.add(new LifecycleActionAns(bucket.getBucketName(), entry.getValue().id(),
          LifecycleActionAns.Type.NONCURRENT_VERSION_EXPIRED, key, returnedVersionId, null));
    }
    return object;
  }

  private void abortUploads(BucketMetadata bucket, List<LifecycleRule> rules, long now,
                            List<LifecycleActionAns> actions) {
    List<LifecycleRule> aborting = rules.stream()
        .filter(rule -> rule.abortIncompleteMultipartUploadDays() != null)
        .toList();
    if (aborting.isEmpty()) {
      return;
    }
    NavigableMap<String, NavigableMap<String, UploadMetadata>> uploads = bucket.getUploads();
    for (String key : List.copyOf(uploads.keySet())) {
      NavigableMap<String, UploadMetadata> uploadsOfKey = uploads.get(key);
      for (Map.Entry<String, UploadMetadata> upload : List.copyOf(uploadsOfKey.entrySet())) {
        LifecycleRule rule = aborting.stream()
            .filter(candidate -> candidate.filter().matchesKey(key)
                && LifecycleRule.dueAt(upload.getValue().getCreateDate(),
                candidate.abortIncompleteMultipartUploadDays()) <= now)
            .findFirst().orElse(null);
        if (rule == null) {
          continue;
        }
        bucket.markUploadsChanged(key);
        uploadsOfKey.remove(upload.getKey());
        upload.getValue().getParts().values().forEach(part -> storage().delete(part.getFileId()));
        publishChange(S3Change.multipartUploadAborted(OPERATION, bucket.getBucketName(), key, upload.getKey()));
        actions.add(new LifecycleActionAns(bucket.getBucketName(), rule.id(),
            LifecycleActionAns.Type.MULTIPART_UPLOAD_ABORTED, key, null, upload.getKey()));
      }
      if (uploadsOfKey.isEmpty()) {
        uploads.remove(key);
      }
    }
  }

  private static boolean isCurrentVersionExpired(LifecycleRule rule, VersionedObjectMetadata current, long now) {
    return (rule.expirationDays() != null && LifecycleRule.dueAt(current.getCreationDate(), rule.expirationDays()) <= now)
        || (rule.expirationDate() != null && rule.expirationDate() <= now);
  }

  private static String returnedVersionId(ObjectMetadata object, String versionId) {
    return object.getVirtualVersion().map(versionId::equals).orElse(false) ? ObjectMetadata.NULL_VERSION : versionId;
  }

}
