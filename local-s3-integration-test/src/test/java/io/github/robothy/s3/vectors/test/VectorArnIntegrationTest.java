package io.github.robothy.s3.vectors.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import com.robothy.s3.jupiter.LocalS3;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.s3vectors.S3VectorsClient;
import software.amazon.awssdk.services.s3vectors.model.DataType;
import software.amazon.awssdk.services.s3vectors.model.DistanceMetric;
import software.amazon.awssdk.services.s3vectors.model.NotFoundException;

/**
 * The ARNs of vector buckets and indexes have the AWS shape, and an ARN built by a client in that shape, or kept from a
 * LocalS3 of before 2.5, addresses the resource.
 */
public class VectorArnIntegrationTest {

  @LocalS3
  @Test
  void arnsHaveTheAwsShape(S3VectorsClient vectorsClient) {
    String bucketName = "arn-bucket-" + UUID.randomUUID().toString().substring(0, 8);
    String bucketArn = vectorsClient.createVectorBucket(b -> b.vectorBucketName(bucketName)).vectorBucketArn();
    assertEquals("arn:aws:s3vectors:us-east-1:000000000000:bucket/" + bucketName, bucketArn);
    assertEquals(bucketArn, vectorsClient.getVectorBucket(b -> b.vectorBucketName(bucketName)).vectorBucket()
        .vectorBucketArn());

    vectorsClient.createIndex(b -> b.vectorBucketName(bucketName).indexName("i1")
        .dataType(DataType.FLOAT32).dimension(2).distanceMetric(DistanceMetric.COSINE));
    String indexArn = vectorsClient.getIndex(b -> b.vectorBucketName(bucketName).indexName("i1")).index().indexArn();
    assertEquals(bucketArn + "/index/i1", indexArn);
    assertEquals(indexArn, vectorsClient.listIndexes(b -> b.vectorBucketName(bucketName)).indexes().get(0).indexArn());
  }

  @LocalS3
  @Test
  void handBuiltAndLegacyArnsAreAccepted(S3VectorsClient vectorsClient) {
    String bucketName = "arn-built-" + UUID.randomUUID().toString().substring(0, 8);
    vectorsClient.createVectorBucket(b -> b.vectorBucketName(bucketName));
    vectorsClient.createIndex(b -> b.vectorBucketName(bucketName).indexName("i1")
        .dataType(DataType.FLOAT32).dimension(2).distanceMetric(DistanceMetric.COSINE));

    String otherAccount = "arn:aws:s3vectors:eu-west-1:123456789012:bucket/" + bucketName;
    String legacy = "arn:aws:s3vectors:::vector-bucket/" + bucketName;
    for (String bucketArn : new String[]{otherAccount, legacy}) {
      assertEquals(bucketName, vectorsClient.getVectorBucket(b -> b.vectorBucketArn(bucketArn)).vectorBucket()
          .vectorBucketName());
      assertEquals("i1", vectorsClient.getIndex(b -> b.indexArn(bucketArn + "/index/i1")).index().indexName());
      vectorsClient.tagResource(b -> b.resourceArn(bucketArn + "/index/i1").tags(Map.of("k", bucketArn)));
    }
    String awsIndexArn = "arn:aws:s3vectors:us-east-1:000000000000:bucket/" + bucketName + "/index/i1";
    assertEquals(Map.of("k", legacy),
        vectorsClient.listTagsForResource(b -> b.resourceArn(awsIndexArn)).tags());

    vectorsClient.deleteIndex(b -> b.indexArn(awsIndexArn));
    vectorsClient.deleteVectorBucket(b -> b.vectorBucketArn(otherAccount));
    assertThrows(NotFoundException.class, () -> vectorsClient.getVectorBucket(b -> b.vectorBucketName(bucketName)));
  }

}
