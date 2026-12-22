package com.robothy.s3.core.service;

import com.robothy.s3.core.exception.LocalS3RequestException;
import com.robothy.s3.core.exception.S3ErrorCode;
import com.robothy.s3.core.model.answers.CopyObjectAns;
import com.robothy.s3.core.model.answers.GetObjectAns;
import com.robothy.s3.core.model.answers.PutObjectAns;
import com.robothy.s3.core.model.internal.ObjectAnnotation;
import com.robothy.s3.core.model.internal.SystemMetadata;
import com.robothy.s3.core.model.request.CopyObjectOptions;
import com.robothy.s3.core.model.request.PutObjectOptions;
import com.robothy.s3.core.model.internal.ObjectChecksum;
import com.robothy.s3.core.model.request.RequestChecksum;
import com.robothy.s3.core.storage.ContentRetention;
import com.robothy.s3.datatypes.enums.CheckSumAlgorithm;
import java.io.IOException;
import java.io.InputStream;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;

public interface CopyObjectService extends GetObjectService, PutObjectService, LocalS3MetadataApplicable, StorageApplicable {

  /**
   * See {@code docs/semantics.md#copies}. Neither bucket is locked while the content is copied: only the commit of
   * {@linkplain #putObject} holds the write lock of the destination.
   */
  default CopyObjectAns copyObject(String bucket, String key, CopyObjectOptions options) {
    // The object that putObject stores is created by CopyObject. Its change is delivered after the copy, which would
    // take a failure to deliver it for one of putObject, and delete the annotations of the committed object.
    return asOperation("CopyObject", () -> deliverChangesAfter(() -> copy(bucket, key, options)));
  }

  private CopyObjectAns copy(String bucket, String key, CopyObjectOptions options) {
    String srcVersion = options.getSourceVersion().orElse(null);
    // A version stored with a customer-provided key can't have annotations.
    boolean copyAnnotations = options.getAnnotationDirective() == CopyObjectOptions.AnnotationDirective.COPY
        && Objects.isNull(options.getCustomerEncryption());
    // getCopySource read locks the source bucket while the source object is resolved and its conditions are
    // evaluated; the content is read without the lock. The payloads of its annotations are retained under the same
    // lock, so that a concurrent delete of the source can't take them away before they are copied.
    record Source(GetObjectAns ans, ContentRetention annotations) {
    }
    Source source = withBucketReadLock(options.getSourceBucket(), () -> {
      GetObjectAns ans = getCopySource(options.getSourceBucket(), options.getSourceKey(), srcVersion, null,
          options.getSourcePreconditions(), options.getSourceCustomerEncryption());
      if (!copyAnnotations || Objects.isNull(ans.getAnnotations()) || ans.getAnnotations().isEmpty()) {
        return new Source(ans, ContentRetention.NONE);
      }
      try {
        return new Source(ans, storage().retain(ans.getAnnotations().values().stream()
            .map(ObjectAnnotation::getFileId).filter(Objects::nonNull).toList()).orElse(ContentRetention.NONE));
      } catch (Throwable e) {
        closeQuietly(ans.getContent(), e);
        throw e;
      }
    });
    GetObjectAns srcObjectAns = source.ans();

    PutObjectAns putObjectAns;
    NavigableMap<String, ObjectAnnotation> copiedAnnotations = null;
    try {
      if (srcObjectAns.isDeleteMarker()) {
        throw new LocalS3RequestException(S3ErrorCode.InvalidRequest,
            "The source of a copy request may not specifically refer to a delete marker by version id.");
      }
      if (isCopyToItselfWithoutChanges(bucket, key, options)) {
        throw new LocalS3RequestException(S3ErrorCode.InvalidRequest, "This copy request is illegal because it is "
            + "trying to copy an object to itself without changing the object's metadata, storage class, website "
            + "redirect location or encryption attributes.");
      }

      boolean replaceMetadata = options.getMetadataDirective() == CopyObjectOptions.MetadataDirective.REPLACE;
      Map<String, String> metadataToUse = replaceMetadata ? options.getUserMetadata() : srcObjectAns.getUserMetadata();
      String contentTypeToUse = replaceMetadata ? options.getContentType() : srcObjectAns.getContentType();
      // The storage class of the source is never copied; a request that names none takes the default storage class
      // of the destination bucket, which putObject applies.
      SystemMetadata systemMetadataToUse = SystemMetadata.withRequestedStorageClass(
          SystemMetadata.withWebsiteRedirectLocation(replaceMetadata ? options.getSystemMetadata()
              : srcObjectAns.getSystemMetadata(), options.getWebsiteRedirectLocation()), options.getStorageClass());

      String[][] taggingToUse = options.getTaggingDirective() == CopyObjectOptions.TaggingDirective.REPLACE
          ? options.getTagging().orElse(null)
          : srcObjectAns.getTagging();

      if (copyAnnotations) {
        copiedAnnotations = copyAnnotations(srcObjectAns.getAnnotations());
      }
      source.annotations().close();

      // putObject stores the content before commitPutObject write locks the destination bucket.
      putObjectAns = putObject(bucket, key, PutObjectOptions.builder()
          .content(srcObjectAns.getContent())
          .contentType(contentTypeToUse)
          .systemMetadata(systemMetadataToUse)
          .size(srcObjectAns.getSize())
          .userMetadata(metadataToUse)
          .tagging(taggingToUse)
          .annotations(copiedAnnotations)
          // Evaluated by commitPutObject, under the write lock of the destination bucket that the copy is added under.
          .preconditions(options.getPreconditions())
          .checksum(copyChecksum(options, srcObjectAns))
          .objectLock(options.getObjectLock())
          .customerEncryption(options.getCustomerEncryption())
          .serverSideEncryption(options.getServerSideEncryption())
          .build());
    } catch (Throwable e) {
      // The content is closed once it is stored; close it if it never got that far, so that the parts of a source
      // stored in parts aren't retained.
      closeQuietly(srcObjectAns.getContent(), e);
      source.annotations().close();
      discardAnnotations(copiedAnnotations, e);
      throw e;
    }

    return CopyObjectAns.builder()
        .sourceVersionId(srcObjectAns.getVersionId())
        .versionId(putObjectAns.getVersionId())
        .lastModified(putObjectAns.getCreationDate())
        .etag(putObjectAns.getEtag())
        .size(putObjectAns.getSize())
        .checksum(putObjectAns.getChecksum())
        .serverSideEncryption(putObjectAns.getServerSideEncryption())
        .expiration(putObjectAns.getExpiration())
        .build();
  }

  /**
   * Store the payloads of the annotations of the source again, so that each version owns the payloads it deletes.
   *
   * @return the copies, whose payloads the caller deletes if the copy isn't stored; {@code null} if there are none.
   */
  private NavigableMap<String, ObjectAnnotation> copyAnnotations(NavigableMap<String, ObjectAnnotation> source) {
    if (Objects.isNull(source) || source.isEmpty()) {
      return null;
    }
    NavigableMap<String, ObjectAnnotation> copies = new TreeMap<>();
    try {
      for (Map.Entry<String, ObjectAnnotation> entry : source.entrySet()) {
        ObjectAnnotation annotation = entry.getValue();
        Long fileId = storage().put(storage().getInputStream(annotation.getFileId()));
        copies.put(entry.getKey(), annotation.toBuilder().fileId(fileId).build());
      }
    } catch (Throwable e) {
      discardAnnotations(copies, e);
      throw e;
    }
    return copies;
  }

  private void discardAnnotations(NavigableMap<String, ObjectAnnotation> annotations, Throwable cause) {
    if (Objects.nonNull(annotations)) {
      annotations.values().forEach(annotation -> discardStoredContent(annotation.getFileId(), cause));
    }
  }

  // Excluding the annotations is a change, like replacing the tags, which the message of Amazon S3 doesn't name either:
  // it is the only way to drop all of them at once. Unconfirmed on Amazon S3, see docs/semantics.md#object-annotations.
  private static boolean isCopyToItselfWithoutChanges(String bucket, String key, CopyObjectOptions options) {
    return bucket.equals(options.getSourceBucket()) && key.equals(options.getSourceKey())
        && options.getSourceVersion().isEmpty()
        && options.getMetadataDirective() != CopyObjectOptions.MetadataDirective.REPLACE
        && options.getTaggingDirective() != CopyObjectOptions.TaggingDirective.REPLACE
        && options.getAnnotationDirective() != CopyObjectOptions.AnnotationDirective.EXCLUDE
        && Objects.isNull(options.getStorageClass())
        && Objects.isNull(options.getWebsiteRedirectLocation())
        && Objects.isNull(options.getChecksumAlgorithm())
        && Objects.isNull(options.getServerSideEncryption())
        && Objects.isNull(options.getCustomerEncryption());
  }

  private static void closeQuietly(InputStream content, Throwable cause) {
    if (content == null) {
      return;
    }

    try {
      content.close();
    } catch (IOException e) {
      cause.addSuppressed(e);
    }
  }

  private static RequestChecksum copyChecksum(CopyObjectOptions options, GetObjectAns source) {
    CheckSumAlgorithm algorithm = Objects.nonNull(options.getChecksumAlgorithm()) ? options.getChecksumAlgorithm()
        : Optional.ofNullable(source.getChecksum()).map(ObjectChecksum::getAlgorithm).orElse(null);
    return Objects.isNull(algorithm) ? null : RequestChecksum.of(algorithm, null);
  }

}
