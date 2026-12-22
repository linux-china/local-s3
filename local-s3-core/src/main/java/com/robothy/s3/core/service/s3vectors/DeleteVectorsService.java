package com.robothy.s3.core.service.s3vectors;

import com.robothy.s3.core.assertions.vectors.VectorBucketAssertions;
import com.robothy.s3.core.assertions.vectors.VectorIndexAssertions;
import com.robothy.s3.core.exception.vectors.LocalS3VectorException;
import com.robothy.s3.core.exception.vectors.LocalS3VectorErrorType;
import com.robothy.s3.core.model.internal.s3vectors.VectorBucketMetadata;
import com.robothy.s3.core.model.internal.s3vectors.VectorIndexMetadata;
import com.robothy.s3.core.model.internal.s3vectors.VectorObjectMetadata;
import com.robothy.s3.core.model.internal.s3vectors.IndexIdentifier;
import com.robothy.s3.core.util.vectors.ValidationUtils;
import com.robothy.s3.datatypes.s3vectors.response.DeleteVectorsResponse;
import java.util.ArrayList;
import java.util.List;

public interface DeleteVectorsService extends S3VectorsMetadataAware, S3VectorsStorageAware {

  default DeleteVectorsResponse deleteVectors(String vectorBucketName, String indexName,
      List<String> keys) {
    return changeBucket(vectorBucketName, () -> {
      VectorBucketMetadata bucketMetadata = VectorBucketAssertions.assertVectorBucketExists(this, vectorBucketName);
      VectorIndexMetadata indexMetadata = VectorIndexAssertions.assertVectorIndexExists(bucketMetadata, indexName);
      validateKeys(keys);

      List<String> deletedVectorKeys = new ArrayList<>();
      for (String key : keys) {
        deleteVector(key, indexMetadata);
        deletedVectorKeys.add(key);
      }
      return new DeleteVectorsResponse(deletedVectorKeys, null);
    });
  }

  private void validateKeys(List<String> keys) {
    ValidationUtils.validateNotNullOrEmpty(keys, "Keys list cannot be null or empty");
    if (keys.size() > 500) {
      throw new LocalS3VectorException(LocalS3VectorErrorType.INVALID_REQUEST, "Cannot delete more than 500 vectors at once");
    }
    ValidationUtils.validateNoNullKey(keys);
  }

  /**
   * Any failure but a missing key propagates, so that the bucket guard rolls the whole request back rather than
   * answering 200 for a deletion that didn't happen: an SDK ignores the keys the response lists.
   */
  private void deleteVector(String key, VectorIndexMetadata indexMetadata) {
    VectorObjectMetadata vectorMetadata = indexMetadata.getVectorObject(key);
    if (vectorMetadata == null) {
      return;
    }
    // Data that is already gone is what the deletion wants anyway.
    if (vectorMetadata.getStorageId() != null) {
      vectorStorage().deleteVectorData(vectorMetadata.getStorageId());
    }
    indexMetadata.removeVectorObject(key);
  }

}
