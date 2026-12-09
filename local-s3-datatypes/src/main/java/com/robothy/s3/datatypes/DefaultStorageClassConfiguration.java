package com.robothy.s3.datatypes;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * The body of {@code PutBucketDefaultStorageClass} and {@code GetBucketDefaultStorageClass}.
 */
@NoArgsConstructor
@AllArgsConstructor
@Builder
@Getter
@Setter
public class DefaultStorageClassConfiguration {

  @JsonProperty("DefaultStorageClass")
  @JsonInclude(JsonInclude.Include.NON_NULL)
  private String defaultStorageClass;

}
