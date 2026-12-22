package com.robothy.s3.core.service;

import com.robothy.s3.core.assertions.BucketAssertions;
import com.robothy.s3.core.assertions.ObjectLockAssertions;
import com.robothy.s3.core.assertions.PreconditionAssertions;
import com.robothy.s3.core.event.S3Change;
import com.robothy.s3.core.model.answers.DeleteObjectAns;
import com.robothy.s3.core.model.internal.BucketMetadata;
import com.robothy.s3.core.model.internal.ObjectMetadata;
import com.robothy.s3.core.model.internal.ObjectMetadataRef;
import com.robothy.s3.core.model.internal.VersionedObjectMetadata;
import com.robothy.s3.core.model.request.ObjectPreconditions;
import com.robothy.s3.core.storage.Storage;
import com.robothy.s3.core.util.ObjectContentUtils;
import com.robothy.s3.core.util.IdUtils;
import java.util.Objects;
import java.util.Optional;

/**
 * See {@code docs/semantics.md#versioning} and {@code docs/semantics.md#object-lock}.
 */
public interface DeleteObjectService extends LocalS3MetadataApplicable, StorageApplicable {

  default DeleteObjectAns deleteObject(String bucketName, String key) {
    return deleteObject(bucketName, key, null);
  }

  default DeleteObjectAns deleteObject(String bucketName, String key, String versionId) {
    return deleteObject(bucketName, key, versionId, ObjectPreconditions.none());
  }

  /**
   * The conditions are evaluated under the write lock; see {@code docs/semantics.md#conditional-requests}.
   */
  default DeleteObjectAns deleteObject(String bucketName, String key, String versionId,
                                       ObjectPreconditions preconditions) {
    return deleteObject(bucketName, key, versionId, preconditions, false);
  }

  default DeleteObjectAns deleteObject(String bucketName, String key, String versionId,
                                       ObjectPreconditions preconditions, boolean bypassGovernanceRetention) {
    return changeBucket(bucketName, () -> {
      BucketMetadata bucketMetadata = BucketAssertions.assertBucketExists(localS3Metadata(), bucketName);
      PreconditionAssertions.assertDeletePreconditionsHold(preconditions, key,
          bucketMetadata.getObjectMetadata(key).orElse(null));
      DeleteObjectAns ans;
      if (Objects.isNull(bucketMetadata.getVersioningEnabled())) {
        if (Objects.nonNull(versionId) && !ObjectMetadata.NULL_VERSION.equals(versionId)
            || bucketMetadata.getObjectMetadata(key).isEmpty()) {
          // Only the null version can exist here, so the key or the version is already gone: the delete succeeds, like
          // it does in a versioned bucket, and changes nothing to publish.
          return DeleteObjectAns.builder().build();
        }
        ans = deleteObjectFromUnVersionedBucket(bucketMetadata, storage(), key, versionId);
      } else if (Objects.nonNull(versionId)) {
        Optional<VersionedObjectMetadata> version = bucketMetadata.getObjectMetadataRef(key).map(ObjectMetadataRef::get)
            .flatMap(objectMetadata -> versionToDelete(objectMetadata, versionId));
        long now = System.currentTimeMillis();
        version.ifPresent(v -> ObjectLockAssertions.assertVersionIsDeletable(v, now, bypassGovernanceRetention));
        ans = deleteWithVersionId(storage(), bucketMetadata, key, versionId);
        if (version.isEmpty()) {
          // The version is already gone: the delete succeeds, and changes nothing to publish.
          return ans;
        }
      } else {
        ans = deleteWithoutVersionId(storage(), bucketMetadata, key);
      }
      publishChange(S3Change.objectDeleted("DeleteObject", bucketName, key, ans.getVersionId(), ans.isDeleteMarker()));
      return ans;
    });
  }

  // A client knows the null version as null only; its internal ID reaches a client only as the NextVersionIdMarker of a
  // listing, which marks a place rather than a version (docs/semantics.md#versioning), so it deletes nothing.
  private static Optional<VersionedObjectMetadata> versionToDelete(ObjectMetadata objectMetadata, String versionId) {
    if (ObjectMetadata.NULL_VERSION.equals(versionId)) {
      return objectMetadata.getVirtualVersion().flatMap(objectMetadata::getVersionedObjectMetadata);
    }
    if (objectMetadata.getVirtualVersion().map(versionId::equals).orElse(false)) {
      return Optional.empty();
    }
    return objectMetadata.getVersionedObjectMetadata(versionId);
  }

  static DeleteObjectAns deleteObjectFromUnVersionedBucket(BucketMetadata bucketMetadata, Storage storage, String key, String versionId) {
    ObjectMetadata removedObject = bucketMetadata.removeObjectMetadata(key);
    if (Objects.nonNull(removedObject)) { // the object exists
      VersionedObjectMetadata removedVersion = removedObject.getVersionedObjectMap().firstEntry().getValue();
      ObjectContentUtils.delete(storage, removedVersion);
    }
    return DeleteObjectAns.builder().build();
  }

  static DeleteObjectAns deleteWithoutVersionId(Storage storage, BucketMetadata bucketMetadata, String key) {
    Optional<ObjectMetadata> objectMetadataOpt = bucketMetadata.getObjectMetadata(key);
    String returnedVersionId;
    if (objectMetadataOpt.isPresent()) { // key exists
      ObjectMetadata objectMetadata = objectMetadataOpt.get();
      VersionedObjectMetadata deleteMarker = createDeleteMarker();
      String versionId = IdUtils.defaultGenerator().nextStrId();
      if (Boolean.TRUE.equals(bucketMetadata.getVersioningEnabled())) { // versioning enabled
        objectMetadata.putVersionedObjectMetadata(versionId, deleteMarker);
        returnedVersionId = versionId;
      } else { // versioning disabled.
        objectMetadata.putVersionedObjectMetadata(versionId, deleteMarker);
        if (objectMetadata.getVirtualVersion().isPresent()) {
          VersionedObjectMetadata removed =
              objectMetadata.removeVersionedObjectMetadata(objectMetadata.getVirtualVersion().get());
          if (!removed.isDeleted()) {
            ObjectContentUtils.delete(storage, removed);
          }
        }
        objectMetadata.setVirtualVersion(versionId);
        returnedVersionId = ObjectMetadata.NULL_VERSION;
      }
    } else { // key not exists.
      VersionedObjectMetadata deleteMarker = createDeleteMarker();
      String versionId = returnedVersionId = IdUtils.defaultGenerator().nextStrId();
      ObjectMetadata objectMetadata = new ObjectMetadata(versionId, deleteMarker);
      if (!Boolean.TRUE.equals(bucketMetadata.getVersioningEnabled())) {
        objectMetadata.setVirtualVersion(versionId);
        returnedVersionId = ObjectMetadata.NULL_VERSION;
      }
      bucketMetadata.putObjectMetadata(key, objectMetadata);
    }

    return DeleteObjectAns.builder()
        .isDeleteMarker(true)
        .versionId(returnedVersionId)
        .build();
  }

  static VersionedObjectMetadata createDeleteMarker() {
    VersionedObjectMetadata versionedObjectMetadata = new VersionedObjectMetadata();
    versionedObjectMetadata.setDeleted(true);
    versionedObjectMetadata.setCreationDate(System.currentTimeMillis());
    return versionedObjectMetadata;
  }

  static DeleteObjectAns deleteWithVersionId(Storage storage, BucketMetadata bucketMetadata, String key, String versionId) {
    Optional<ObjectMetadata> objectMetadataOpt = bucketMetadata.getObjectMetadata(key);
    if (objectMetadataOpt.isEmpty()) {
      return DeleteObjectAns.builder()
          .isDeleteMarker(false)
          .versionId(versionId)
          .build();
    }
    ObjectMetadata objectMetadata = objectMetadataOpt.get();
    boolean isDeleteMarker = false;
    if (ObjectMetadata.NULL_VERSION.equals(versionId)) {
      Optional<String> virtualVersionOpt = objectMetadata.getVirtualVersion();
      if (virtualVersionOpt.isPresent()) {
        VersionedObjectMetadata toRemove = objectMetadata.removeVersionedObjectMetadata(virtualVersionOpt.get());
        isDeleteMarker = toRemove.isDeleted();
        if (!isDeleteMarker) {
          ObjectContentUtils.delete(storage, toRemove);
        }
        objectMetadata.setVirtualVersion(null);
      }
    } else {
      Optional<VersionedObjectMetadata> versionedObjectMetadataOpt = objectMetadata.getVersionedObjectMetadata(versionId);
      if (versionedObjectMetadataOpt.isPresent()
          && !objectMetadata.getVirtualVersion().map(versionId::equals).orElse(false)) {
        VersionedObjectMetadata removed = objectMetadata.removeVersionedObjectMetadata(versionId);
        isDeleteMarker = removed.isDeleted();
        if (!isDeleteMarker) {
          ObjectContentUtils.delete(storage, removed);
        }
      }
    }

    if (objectMetadata.getVersionedObjectMap().isEmpty()) {
      bucketMetadata.removeObjectMetadata(key);
    }

    return DeleteObjectAns.builder()
        .isDeleteMarker(isDeleteMarker)
        .versionId(versionId)
        .build();
  }

}
