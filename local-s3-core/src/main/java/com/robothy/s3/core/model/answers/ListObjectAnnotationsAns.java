package com.robothy.s3.core.model.answers;

import com.robothy.s3.core.model.internal.ObjectAnnotation;
import java.util.List;
import lombok.Builder;
import lombok.Getter;

/**
 * A page of the annotations of an object version, in the order of their names.
 */
@Builder
@Getter
public class ListObjectAnnotationsAns {

  /**
   * The version that holds the annotations; {@code null} if the bucket was never versioned.
   */
  private String versionId;

  private List<Entry> annotations;

  /**
   * The token to list the next page with; {@code null} if no annotation is left.
   */
  private String nextContinuationToken;

  /**
   * An annotation and its name.
   */
  public record Entry(String name, ObjectAnnotation annotation) {
  }

}
