package com.robothy.s3.core.service;

import com.robothy.s3.core.assertions.BucketAssertions;
import com.robothy.s3.core.assertions.ObjectAssertions;
import com.robothy.s3.core.assertions.ObjectLockAssertions;
import com.robothy.s3.core.assertions.PreconditionAssertions;
import com.robothy.s3.core.event.S3Change;
import com.robothy.s3.core.event.S3ChangeType;
import com.robothy.s3.core.exception.LocalS3InvalidArgumentException;
import com.robothy.s3.core.exception.LocalS3RequestException;
import com.robothy.s3.core.exception.MethodNotAllowedException;
import com.robothy.s3.core.exception.ObjectNotExistException;
import com.robothy.s3.core.exception.PreconditionFailedException;
import com.robothy.s3.core.exception.S3ErrorCode;
import com.robothy.s3.core.model.answers.ListObjectAnnotationsAns;
import com.robothy.s3.core.model.answers.ObjectAnnotationAns;
import com.robothy.s3.core.model.internal.BucketMetadata;
import com.robothy.s3.core.model.internal.ObjectAnnotation;
import com.robothy.s3.core.model.internal.ObjectChecksum;
import com.robothy.s3.core.model.internal.ObjectMetadata;
import com.robothy.s3.core.model.internal.ServerSideEncryption;
import com.robothy.s3.core.model.internal.VersionedObjectMetadata;
import com.robothy.s3.core.model.request.ListObjectAnnotationsOptions;
import com.robothy.s3.core.model.request.PutObjectAnnotationOptions;
import com.robothy.s3.core.model.request.RequestChecksum;
import com.robothy.s3.core.util.Checksums;
import com.robothy.s3.core.util.ContinuationTokenUtils;
import com.robothy.s3.core.util.VersionedObjectUtils;
import com.robothy.s3.datatypes.enums.CheckSumAlgorithm;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.TreeMap;

/**
 * The annotations of object versions; see {@code docs/semantics.md#object-annotations}.
 */
public interface ObjectAnnotationService extends LocalS3MetadataApplicable, StorageApplicable {

  /**
   * The most annotations that a version holds, and that a page of {@code ListObjectAnnotations} lists.
   */
  int MAX_ANNOTATIONS = 1000;

  int MAX_NAME_BYTES = 512;

  int MAX_PAYLOAD_BYTES = 1024 * 1024;

  /**
   * The payload is checked, its digests computed and it is stored before the bucket is locked, like the content of an
   * object; it is deleted again if the annotation isn't added. Like putObject, a failure to deliver the change of a
   * committed annotation doesn't delete its payload.
   */
  default ObjectAnnotationAns putObjectAnnotation(String bucketName, String key, PutObjectAnnotationOptions options) {
    String name = options.getName();
    assertNameIsValid(name);
    byte[] payload = Objects.requireNonNullElse(options.getPayload(), new byte[0]);
    assertPayloadIsValid(payload);
    String md5 = md5Hex(payload);
    Checksums.verifyContentMd5(options.getContentMd5(), md5);
    RequestChecksum requestChecksum = options.getChecksum();
    CheckSumAlgorithm algorithm = Objects.isNull(requestChecksum) ? Checksums.DEFAULT_ALGORITHM
        : requestChecksum.algorithm();
    Checksums.Calculator calculator = Checksums.calculator(algorithm);
    calculator.update(payload, 0, payload.length);
    byte[] checksum = calculator.digest();
    if (Objects.nonNull(requestChecksum)) {
      Checksums.verify(requestChecksum, checksum);
    }

    Long fileId = storage().put(payload);
    return deliverChangesAfter(() -> {
      try {
        return changeBucket(bucketName, () -> addAnnotation(bucketName, key, name, options, ObjectAnnotation.builder()
            .fileId(fileId)
            .etag(md5)
            .lastModified(System.currentTimeMillis())
            .size(payload.length)
            .checksum(ObjectChecksum.fullObject(algorithm, Checksums.encode(checksum)))
            .build()));
      } catch (Throwable e) {
        discardStoredContent(fileId, e);
        throw e;
      }
    });
  }

  /**
   * Add an annotation whose payload is stored; the caller holds the write lock of the bucket.
   */
  private ObjectAnnotationAns addAnnotation(String bucketName, String key, String name,
                                            PutObjectAnnotationOptions options, ObjectAnnotation annotation) {
    BucketMetadata bucketMetadata = BucketAssertions.assertBucketExists(localS3Metadata(), bucketName);
    ObjectMetadata objectMetadata = ObjectAssertions.assertObjectExists(bucketMetadata, key);
    String versionId = options.getVersionId();
    VersionedObjectMetadata version = annotatedVersion(bucketMetadata, objectMetadata, key, versionId);
    if (Objects.nonNull(version.getCustomerEncryption())) {
      throw new LocalS3RequestException(S3ErrorCode.InvalidRequest,
          "Objects encrypted with SSE-C cannot have annotations.");
    }
    assertObjectIfMatch(options.getObjectIfMatch(), version);
    NavigableMap<String, ObjectAnnotation> current = version.getAnnotations();
    if (Objects.nonNull(current) && current.size() >= MAX_ANNOTATIONS && !current.containsKey(name)) {
      throw new LocalS3RequestException(S3ErrorCode.AnnotationLimitExceeded);
    }

    NavigableMap<String, ObjectAnnotation> annotations = Objects.isNull(current) ? new TreeMap<>()
        : new TreeMap<>(current);
    ObjectAnnotation replaced = annotations.put(name, annotation);
    objectMetadata.markVersionChanged(VersionedObjectUtils.resolveVersionKey(objectMetadata, versionId));
    version.setAnnotations(annotations);
    // Deleted once the change is persisted, see TransactionalStorage.
    deletePayload(replaced);

    String returnedVersion = VersionedObjectUtils.resolveReturnedVersion(bucketMetadata, objectMetadata, versionId);
    publishChange(versionChange(S3ChangeType.OBJECT_ANNOTATION_PUT, "PutObjectAnnotation", bucketName, key,
        returnedVersion, version));
    return ObjectAnnotationAns.builder()
        .versionId(returnedVersion)
        .name(name)
        .annotation(annotation)
        .serverSideEncryption(serverSideEncryption(version))
        .build();
  }

  default ObjectAnnotationAns getObjectAnnotation(String bucketName, String key, String versionId, String name) {
    return withBucketReadLock(bucketName, () -> {
      BucketMetadata bucketMetadata = BucketAssertions.assertBucketExists(localS3Metadata(), bucketName);
      ObjectMetadata objectMetadata = ObjectAssertions.assertObjectExists(bucketMetadata, key);
      VersionedObjectMetadata version = annotatedVersion(bucketMetadata, objectMetadata, key, versionId);
      ObjectAnnotation annotation = Objects.isNull(version.getAnnotations()) || Objects.isNull(name) ? null
          : version.getAnnotations().get(name);
      if (Objects.isNull(annotation)) {
        throw new LocalS3RequestException(S3ErrorCode.NoSuchAnnotation);
      }
      return ObjectAnnotationAns.builder()
          .versionId(VersionedObjectUtils.resolveReturnedVersion(bucketMetadata, objectMetadata, versionId))
          .name(name)
          .annotation(annotation)
          // Read under the read lock, which keeps a concurrent put or delete from deleting it; at most 1 MiB.
          .payload(storage().getBytes(annotation.getFileId()))
          .serverSideEncryption(serverSideEncryption(version))
          .build();
    });
  }

  default ListObjectAnnotationsAns listObjectAnnotations(String bucketName, String key,
                                                         ListObjectAnnotationsOptions options) {
    Integer requestedMax = options.getMaxResults();
    if (Objects.nonNull(requestedMax) && (requestedMax < 1 || requestedMax > MAX_ANNOTATIONS)) {
      throw new LocalS3InvalidArgumentException("max-annotation-results", String.valueOf(requestedMax),
          "Argument max-annotation-results must be an integer between 1 and " + MAX_ANNOTATIONS + ".");
    }
    int maxResults = Objects.requireNonNullElse(requestedMax, MAX_ANNOTATIONS);
    String after = ContinuationTokenUtils.decode(options.getContinuationToken());
    String prefix = Objects.requireNonNullElse(options.getPrefix(), "");

    return withBucketReadLock(bucketName, () -> {
      BucketMetadata bucketMetadata = BucketAssertions.assertBucketExists(localS3Metadata(), bucketName);
      ObjectMetadata objectMetadata = ObjectAssertions.assertObjectExists(bucketMetadata, key);
      String versionId = options.getVersionId();
      VersionedObjectMetadata version = annotatedVersion(bucketMetadata, objectMetadata, key, versionId);
      NavigableMap<String, ObjectAnnotation> annotations = Objects.requireNonNullElseGet(version.getAnnotations(),
          TreeMap::new);
      NavigableMap<String, ObjectAnnotation> candidates = Objects.nonNull(after) && after.compareTo(prefix) >= 0
          ? annotations.tailMap(after, false) : annotations.tailMap(prefix, true);

      List<ListObjectAnnotationsAns.Entry> page = new ArrayList<>();
      String nextToken = null;
      for (Map.Entry<String, ObjectAnnotation> entry : candidates.entrySet()) {
        // Sorted by name, so the names that start with the prefix come one after another.
        if (!entry.getKey().startsWith(prefix)) {
          break;
        }
        if (page.size() == maxResults) {
          nextToken = ContinuationTokenUtils.encode(page.getLast().name());
          break;
        }
        page.add(new ListObjectAnnotationsAns.Entry(entry.getKey(), entry.getValue()));
      }
      return ListObjectAnnotationsAns.builder()
          .versionId(VersionedObjectUtils.resolveReturnedVersion(bucketMetadata, objectMetadata, versionId))
          .annotations(page)
          .nextContinuationToken(nextToken)
          .build();
    });
  }

  /**
   * Delete an annotation of a version; deleting one that the version doesn't have succeeds as well.
   *
   * @return the version that held the annotation; {@code null} if the bucket was never versioned.
   */
  default String deleteObjectAnnotation(String bucketName, String key, String versionId, String name,
                                        String objectIfMatch, boolean bypassGovernanceRetention) {
    if (Objects.isNull(name) || name.isEmpty()) {
      throw new LocalS3RequestException(S3ErrorCode.InvalidAnnotationName, "The annotation name must not be empty.");
    }
    return changeBucket(bucketName, () -> {
      BucketMetadata bucketMetadata = BucketAssertions.assertBucketExists(localS3Metadata(), bucketName);
      ObjectMetadata objectMetadata = ObjectAssertions.assertObjectExists(bucketMetadata, key);
      VersionedObjectMetadata version = annotatedVersion(bucketMetadata, objectMetadata, key, versionId);
      assertObjectIfMatch(objectIfMatch, version);
      String returnedVersion = VersionedObjectUtils.resolveReturnedVersion(bucketMetadata, objectMetadata, versionId);
      NavigableMap<String, ObjectAnnotation> current = version.getAnnotations();
      if (Objects.isNull(current) || !current.containsKey(name)) {
        return returnedVersion;
      }

      ObjectLockAssertions.assertVersionIsDeletable(version, System.currentTimeMillis(), bypassGovernanceRetention);
      NavigableMap<String, ObjectAnnotation> annotations = new TreeMap<>(current);
      deletePayload(annotations.remove(name));
      objectMetadata.markVersionChanged(VersionedObjectUtils.resolveVersionKey(objectMetadata, versionId));
      version.setAnnotations(annotations.isEmpty() ? null : annotations);
      publishChange(versionChange(S3ChangeType.OBJECT_ANNOTATION_DELETED, "DeleteObjectAnnotation", bucketName, key,
          returnedVersion, version));
      return returnedVersion;
    });
  }

  /**
   * Assert that a name can be the name of an annotation.
   *
   * @param name the name; {@code null} if the request has none.
   * @throws LocalS3RequestException {@code InvalidAnnotationName} or {@code AnnotationNameTooLong} if it can't.
   */
  static void assertNameIsValid(String name) {
    if (Objects.isNull(name) || name.isEmpty()) {
      throw new LocalS3RequestException(S3ErrorCode.InvalidAnnotationName, "The annotation name must not be empty.");
    }
    if (name.getBytes(StandardCharsets.UTF_8).length > MAX_NAME_BYTES) {
      throw new LocalS3RequestException(S3ErrorCode.AnnotationNameTooLong);
    }
    boolean valid = name.codePoints().allMatch(c -> Character.isLetter(c) || (c >= '0' && c <= '9')
        || c == '_' || c == '.' || c == '-');
    String lowerCase = name.toLowerCase(Locale.ROOT);
    if (!valid || lowerCase.startsWith("aws") || lowerCase.startsWith("s3")) {
      throw new LocalS3RequestException(S3ErrorCode.InvalidAnnotationName);
    }
  }

  private void deletePayload(ObjectAnnotation annotation) {
    if (Objects.nonNull(annotation) && Objects.nonNull(annotation.getFileId())) {
      storage().delete(annotation.getFileId());
    }
  }

  private static void assertPayloadIsValid(byte[] payload) {
    if (payload.length == 0) {
      throw new LocalS3RequestException(S3ErrorCode.InvalidRequest, "The annotation payload must not be empty.");
    }
    if (payload.length > MAX_PAYLOAD_BYTES) {
      throw new LocalS3RequestException(S3ErrorCode.EntityTooLarge,
          "The annotation payload exceeds " + MAX_PAYLOAD_BYTES + " bytes.");
    }
    try {
      StandardCharsets.UTF_8.newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(payload));
    } catch (CharacterCodingException _) {
      throw new LocalS3RequestException(S3ErrorCode.UnsupportedMediaType);
    }
  }

  private static String md5Hex(byte[] payload) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(payload));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * The version that an annotation operation addresses, which a delete marker can't be.
   */
  private static VersionedObjectMetadata annotatedVersion(BucketMetadata bucketMetadata, ObjectMetadata objectMetadata,
                                                          String key, String versionId) {
    VersionedObjectMetadata version = VersionedObjectUtils.getVersionedObjectMetadata(bucketMetadata, objectMetadata,
        versionId);
    if (version.isDeleted()) {
      if (Objects.isNull(versionId)) {
        throw ObjectNotExistException.deleteMarker(key,
            VersionedObjectUtils.resolveReturnedVersion(objectMetadata, null));
      }
      throw new MethodNotAllowedException("The specified method is not allowed against a delete marker.");
    }
    return version;
  }

  private static void assertObjectIfMatch(String objectIfMatch, VersionedObjectMetadata version) {
    if (Objects.isNull(objectIfMatch) || "*".equals(objectIfMatch.trim())) {
      return;
    }
    if (!PreconditionAssertions.normalizeEtag(objectIfMatch).equals(
        PreconditionAssertions.normalizeEtag(version.getEtag()))) {
      throw new PreconditionFailedException("x-amz-object-if-match");
    }
  }

  /**
   * Annotations are encrypted like their object, and with SSE-S3 if it isn't encrypted.
   */
  private static String serverSideEncryption(VersionedObjectMetadata version) {
    return Objects.nonNull(version.getServerSideEncryption()) ? version.getServerSideEncryption().algorithm()
        : ServerSideEncryption.AES256;
  }

  private static S3Change versionChange(S3ChangeType type, String operation, String bucketName, String key,
                                        String versionId, VersionedObjectMetadata version) {
    return S3Change.objectVersion(type, operation, bucketName, key, versionId, version.getSize(), version.getEtag(),
        version.getContentType(), version.getUserMetadata());
  }

}
