package com.robothy.s3.core.exception;

/**
 * A change of a bucket was applied and persisted, but the commit that makes it durable failed, e.g. on a full disk:
 * the service serves the change, which may or may not have reached the disk. See
 * {@code docs/architecture.md#a-change}.
 *
 * <p>Unlike a failure before the commit, it doesn't undo the change, so the caller must keep what the change
 * references, e.g. the content it stored before the change.
 */
public class ChangeNotDurableException extends RuntimeException {

  /**
   * Construct a {@linkplain ChangeNotDurableException} instance.
   *
   * @param bucketName the bucket whose change wasn't made durable.
   * @param cause the failure of the commit.
   */
  public ChangeNotDurableException(String bucketName, Throwable cause) {
    super("The change of bucket " + bucketName + " was applied, but it couldn't be made durable.", cause);
  }

}
