package com.robothy.s3.rest.handler;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The query parameters that name an operation of Amazon S3, as the HTTP bindings of the AWS SDKs declare them, e.g.
 * {@code ?acl}. See {@code docs/apis.md#not-routed-at-all}: a request that carries one of them, and that no route of its
 * method and path names it for, is answered {@code 501} rather than by the operation without parameters.
 *
 * <p>Parameters that only qualify an operation, e.g. {@code versionId} of {@code GetObject} or {@code partNumber}
 * of {@code HeadObject}, aren't subresources: the operation without parameters answers them.
 */
final class S3Subresources {

  static final Set<String> NAMES = Set.of(
      "abac", "accelerate", "acl", "analytics", "annotation", "attributes", "cors", "default-storage-class", "delete",
      "encryption", "intelligent-tiering", "inventory", "legal-hold", "lifecycle", "location", "logging",
      "metadataAnnotationTable", "metadataConfiguration", "metadataInventoryTable", "metadataJournalTable",
      "metadataTable", "metrics", "notification", "object-lock", "ownershipControls", "part", "policy",
      "policyStatus", "publicAccessBlock", "renameObject", "replication", "requestPayment", "restore", "retention",
      "select", "session", "tagging", "torrent", "uploadId", "uploads", "versioning", "versions", "website");

  /**
   * The subresources whose {@code PUT} or {@code POST} sets a configuration, e.g. {@code ?policy}, so that its body
   * is limited to {@linkplain com.robothy.s3.rest.utils.RequestUtils#MAX_CONFIGURATION_BODY_BYTES}.
   */
  static final Set<String> CONFIGURATIONS = Set.of(
      "abac", "accelerate", "acl", "analytics", "cors", "default-storage-class", "encryption", "intelligent-tiering",
      "inventory", "legal-hold", "lifecycle", "logging", "metrics", "notification", "object-lock", "ownershipControls",
      "policy", "publicAccessBlock", "replication", "requestPayment", "restore", "retention", "tagging", "versioning",
      "website");

  private S3Subresources() {
  }

  static boolean anyConfiguration(Map<String, List<String>> params) {
    return params != null && params.keySet().stream().anyMatch(CONFIGURATIONS::contains);
  }

  static boolean any(Map<String, List<String>> params) {
    return params != null && params.keySet().stream().anyMatch(NAMES::contains);
  }

}
