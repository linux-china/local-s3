package com.robothy.s3.core.model.request;

import lombok.Builder;
import lombok.Getter;

/**
 * The request of {@code ListObjectAnnotations}.
 */
@Builder
@Getter
public class ListObjectAnnotationsOptions {

  /**
   * The version whose annotations are listed; {@code null} for the current one.
   */
  private String versionId;

  /**
   * Lists only the annotations whose names start with it; {@code null} for all.
   */
  private String prefix;

  /**
   * The most annotations to list, from 1 to 1000; {@code null} for 1000.
   */
  private Integer maxResults;

  /**
   * The token of the page to list; {@code null} for the first page.
   */
  private String continuationToken;

}
