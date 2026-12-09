package com.robothy.s3.rest.model.response;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.robothy.s3.datatypes.converter.AmazonInstantConverter;
import com.robothy.s3.datatypes.enums.CheckSumAlgorithm;
import java.time.Instant;
import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import tools.jackson.databind.annotation.JsonSerialize;
import tools.jackson.dataformat.xml.annotation.JacksonXmlElementWrapper;
import tools.jackson.dataformat.xml.annotation.JacksonXmlProperty;
import tools.jackson.dataformat.xml.annotation.JacksonXmlRootElement;

/**
 * The body of the response of {@code ListObjectAnnotations}.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JacksonXmlRootElement(localName = "ListObjectAnnotationsOutput")
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ListObjectAnnotationsOutput {

  @JacksonXmlElementWrapper(localName = "Annotations")
  @JacksonXmlProperty(localName = "AnnotationEntry")
  private List<AnnotationEntry> annotations;

  @JacksonXmlProperty(localName = "Bucket")
  private String bucket;

  @JacksonXmlProperty(localName = "Key")
  private String key;

  @JacksonXmlProperty(localName = "AnnotationPrefix")
  private String annotationPrefix;

  @JacksonXmlProperty(localName = "MaxAnnotationResults")
  private Integer maxAnnotationResults;

  @JacksonXmlProperty(localName = "AnnotationCount")
  private Integer annotationCount;

  @JacksonXmlProperty(localName = "ContinuationToken")
  private String continuationToken;

  @JacksonXmlProperty(localName = "NextContinuationToken")
  private String nextContinuationToken;

  @Data
  @Builder
  @NoArgsConstructor
  @AllArgsConstructor
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public static class AnnotationEntry {

    @JacksonXmlProperty(localName = "AnnotationName")
    private String annotationName;

    @JacksonXmlProperty(localName = "LastModified")
    @JsonSerialize(converter = AmazonInstantConverter.class)
    private Instant lastModified;

    @JacksonXmlProperty(localName = "ETag")
    private String etag;

    @JacksonXmlProperty(localName = "ChecksumAlgorithm")
    @JacksonXmlElementWrapper(useWrapping = false)
    private List<CheckSumAlgorithm> checksumAlgorithm;

    @JacksonXmlProperty(localName = "Size")
    private long size;

  }

}
