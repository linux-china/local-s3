package com.robothy.s3.core.util;

import com.robothy.s3.core.model.internal.BucketMetadata;
import com.robothy.s3.datatypes.AccessControlPolicy;
import com.robothy.s3.datatypes.Grant;
import com.robothy.s3.datatypes.Grantee;
import com.robothy.s3.datatypes.PublicAccessBlockConfiguration;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

/**
 * Decides whether a bucket lets anonymous requests read an object, which is what the
 * <a href="https://docs.aws.amazon.com/AmazonS3/latest/userguide/WebsiteAccessPermissionsReqd.html">static website
 * endpoint</a> serves an object by; the rules (ACL, bucket policy, public access block) are described in
 * {@code docs/semantics.md#which-buckets-are-public}.
 *
 * <p>Amazon S3 evaluates the policies of the account, the bucket and the object together; LocalS3 has no accounts, so
 * only the bucket is evaluated.
 */
public final class BucketPublicAccess {

  /**
   * The group of every request, whatever its credentials, which a bucket that grants it {@code READ} or
   * {@code FULL_CONTROL} is public by.
   */
  public static final String ALL_USERS_GROUP = "http://acs.amazonaws.com/groups/global/AllUsers";

  /**
   * The permissions of a grant that let the grantee read the objects of the bucket.
   */
  private static final List<String> READ_PERMISSIONS = List.of("READ", "FULL_CONTROL");

  private BucketPublicAccess() {
  }

  /**
   * Whether an anonymous request may read an object of a bucket.
   *
   * @param bucket the bucket.
   * @param key the object key, which the resources of the bucket policy are matched against; {@code null} for a
   *     request that addresses the bucket itself, which only a policy of the whole bucket allows.
   * @return {@code true} if the bucket is public for that key.
   */
  public static boolean allowsAnonymousRead(BucketMetadata bucket, String key) {
    Objects.requireNonNull(bucket, "bucket");
    PublicAccessBlockConfiguration block = bucket.getPublicAccessBlock().orElse(null);
    boolean restricted = isSet(block, PublicAccessBlockConfiguration::getRestrictPublicBuckets);
    if (restricted) {
      return false;
    }

    AnonymousReadPolicy.Decision policy = isSet(block, PublicAccessBlockConfiguration::getBlockPublicPolicy)
        ? AnonymousReadPolicy.Decision.NONE
        : bucket.getAnonymousReadPolicy().evaluate(bucket.getBucketName(), key);
    if (policy == AnonymousReadPolicy.Decision.DENY) {
      return false;
    }
    if (policy == AnonymousReadPolicy.Decision.ALLOW) {
      return true;
    }
    return !isSet(block, PublicAccessBlockConfiguration::getIgnorePublicAcls) && grantsPublicRead(bucket.getAcl());
  }

  private static boolean isSet(PublicAccessBlockConfiguration block,
                               Function<PublicAccessBlockConfiguration, Boolean> setting) {
    return block != null && Boolean.TRUE.equals(setting.apply(block));
  }

  /**
   * Whether the ACL of a bucket grants a read permission to the {@linkplain #ALL_USERS_GROUP AllUsers} group.
   */
  private static boolean grantsPublicRead(Optional<AccessControlPolicy> acl) {
    return acl.map(AccessControlPolicy::getGrants).orElseGet(List::of).stream()
        .filter(grant -> grant != null && READ_PERMISSIONS.contains(permissionOf(grant)))
        .map(Grant::getGrantee)
        .anyMatch(grantee -> grantee != null && ALL_USERS_GROUP.equals(uriOf(grantee)));
  }

  private static String permissionOf(Grant grant) {
    return grant.getPermission() == null ? null : grant.getPermission().trim().toUpperCase(Locale.ROOT);
  }

  private static String uriOf(Grantee grantee) {
    return grantee.getUri() == null ? null : grantee.getUri().trim();
  }

}
