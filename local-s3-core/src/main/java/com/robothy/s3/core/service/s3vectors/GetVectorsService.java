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
import com.robothy.s3.datatypes.s3vectors.response.GetVectorsResponse;
import com.robothy.s3.datatypes.s3vectors.response.GetOutputVector;
import com.robothy.s3.datatypes.s3vectors.request.PutInputVector;
import tools.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;

public interface GetVectorsService extends S3VectorsMetadataAware, S3VectorsStorageAware {

    /**
     * Get vectors under the read lock of the vector bucket, so that the data of a vector isn't dropped by a concurrent
     * PutVectors or DeleteVectors between reading its storage ID and its data.
     */
    default GetVectorsResponse getVectors(String vectorBucketName, String indexName,
                                         List<String> keys, Boolean returnData, Boolean returnMetadata) {
        return withBucketReadLock(vectorBucketName, () -> {
            VectorBucketMetadata bucketMetadata = VectorBucketAssertions.assertVectorBucketExists(this, vectorBucketName);
            VectorIndexMetadata indexMetadata = VectorIndexAssertions.assertVectorIndexExists(bucketMetadata, indexName);
            validateKeys(keys);

            List<GetOutputVector> vectors = new ArrayList<>();
            List<String> errorVectorKeys = new ArrayList<>();

            processVectorKeys(keys, indexMetadata, returnData, returnMetadata, vectors, errorVectorKeys);

            return buildResponse(vectors, errorVectorKeys);
        });
    }

    private void validateKeys(List<String> keys) {
        ValidationUtils.validateNotNullOrEmpty(keys, "Keys list cannot be null or empty");
        if (keys.size() > 100) {
            throw new LocalS3VectorException(LocalS3VectorErrorType.INVALID_REQUEST, "Cannot get more than 100 vectors at once");
        }
        ValidationUtils.validateNoNullKey(keys);
    }

    /**
     * Only a missing vector, or a vector whose data is missing, is answered among the error keys; any other failure
     * propagates rather than reading as a missing vector.
     */
    private void processVectorKeys(List<String> keys, VectorIndexMetadata indexMetadata,
                                  Boolean returnData, Boolean returnMetadata,
                                  List<GetOutputVector> vectors, List<String> errorVectorKeys) {
        for (String key : keys) {
            GetOutputVector vector = createOutputVector(key, indexMetadata.getVectorObject(key), returnData, returnMetadata);
            if (vector == null) {
                errorVectorKeys.add(key);
            } else {
                vectors.add(vector);
            }
        }
    }

    /**
     * A vector whose data is missing gets no output vector, as a {@code data} without values would read as if
     * returnData weren't set.
     */
    private GetOutputVector createOutputVector(String key, VectorObjectMetadata vectorMetadata,
                                              Boolean returnData, Boolean returnMetadata) {
        if (vectorMetadata == null) {
            return null;
        }
        PutInputVector.VectorData data = null;
        if (Boolean.TRUE.equals(returnData)) {
            Long storageId = vectorMetadata.getStorageId();
            float[] values = storageId == null ? null : vectorStorage().getVectorData(storageId);
            if (values == null) {
                return null;
            }
            data = new PutInputVector.VectorData();
            data.setValues(values);
        }
        JsonNode metadata = Boolean.TRUE.equals(returnMetadata) ? vectorMetadata.getMetadata() : null;
        return new GetOutputVector(data, key, metadata);
    }

    private GetVectorsResponse buildResponse(List<GetOutputVector> vectors, List<String> errorVectorKeys) {
        return new GetVectorsResponse(vectors, errorVectorKeys.isEmpty() ? null : errorVectorKeys);
    }
}
