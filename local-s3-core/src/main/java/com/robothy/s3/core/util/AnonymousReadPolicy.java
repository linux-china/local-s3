package com.robothy.s3.core.util;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * What a bucket policy says about anonymous reads, by the rules of
 * {@code docs/semantics.md#which-buckets-are-public}.
 *
 * <p>Only the resources of a statement depend on the request, so everything else is decided when the document is
 * parsed. An instance is immutable: the requests of a bucket share it.
 */
public final class AnonymousReadPolicy {

  /**
   * What a policy says about an anonymous read of a key.
   */
  enum Decision {
    /** The policy explicitly denies it. */
    DENY,
    /** The policy allows it to every principal. */
    ALLOW,
    /** The policy says nothing about it. */
    NONE
  }

  /**
   * The actions that reading an object is, which the action patterns of a statement are matched against.
   */
  private static final List<String> READ_ACTIONS = List.of("s3:GetObject", "s3:GetObjectVersion");

  private static final JsonMapper JSON = JsonMapper.builderWithJackson2Defaults().build();

  private static final AnonymousReadPolicy NONE = new AnonymousReadPolicy(List.of());

  private final List<Statement> statements;

  private AnonymousReadPolicy(List<Statement> statements) {
    this.statements = statements;
  }

  /**
   * Parse a bucket policy. One that can't be read as JSON says nothing, so that a document LocalS3 stored without
   * checking doesn't make a bucket public by accident.
   *
   * @param document the policy document; {@code null} for a bucket without a policy.
   * @return what the policy says about anonymous reads.
   */
  public static AnonymousReadPolicy parse(String document) {
    if (document == null) {
      return NONE;
    }
    JsonNode policy;
    try {
      policy = JSON.readTree(document);
    } catch (JacksonException _) {
      return NONE;
    }

    List<Statement> statements = new ArrayList<>();
    for (JsonNode statement : asList(policy.path("Statement"))) {
      String effect = statement.path("Effect").asString("");
      if ("Deny".equalsIgnoreCase(effect) && mayDenyRead(statement)) {
        boolean notResource = statement.has("NotResource");
        statements.add(new Statement(Decision.DENY,
            resourcePatterns(statement.path(notResource ? "NotResource" : "Resource")), notResource));
      } else if ("Allow".equalsIgnoreCase(effect) && mayAllowRead(statement)) {
        statements.add(new Statement(Decision.ALLOW, resourcePatterns(statement.path("Resource")), false));
      }
    }
    return new AnonymousReadPolicy(List.copyOf(statements));
  }

  /**
   * Evaluate the policy against an anonymous {@code s3:GetObject} of a key. An explicit deny wins over every allow,
   * like it does on Amazon S3.
   *
   * @param bucketName the bucket that the request addresses.
   * @param key the object key; {@code null} for a request that addresses the bucket itself, which is covered only by
   *     a resource that names every object of the bucket.
   * @return what the policy says about it.
   */
  Decision evaluate(String bucketName, String key) {
    String arn = "arn:aws:s3:::" + bucketName + "/" + Objects.toString(key, "");
    Decision decision = Decision.NONE;
    for (Statement statement : statements) {
      if (statement.covers(arn)) {
        if (statement.effect() == Decision.DENY) {
          return Decision.DENY;
        }
        decision = Decision.ALLOW;
      }
    }
    return decision;
  }

  /**
   * A statement that applies to an anonymous read of the objects it covers.
   *
   * @param excludes whether the resources are those of a {@code NotResource}.
   */
  private record Statement(Decision effect, List<Pattern> resources, boolean excludes) {

    boolean covers(String arn) {
      return resources.stream().anyMatch(resource -> resource.matcher(arn).matches()) != excludes;
    }
  }

  /**
   * Whether an {@code Allow} statement lets an anonymous request read the objects of its resources: it must name every
   * principal and an action that covers reading an object.
   *
   * <p>A statement with a {@code Condition} or a {@code Not*} element is skipped rather than guessed at: LocalS3
   * evaluates no conditions, and a statement that is meant to narrow a public policy, e.g. one that requires a
   * referer, would otherwise open the bucket wider than the policy says.
   */
  private static boolean mayAllowRead(JsonNode statement) {
    return !statement.has("Condition")
        && !statement.has("NotPrincipal")
        && !statement.has("NotAction")
        && !statement.has("NotResource")
        && matchesEveryPrincipal(statement.path("Principal"))
        && matchesReadAction(statement.path("Action"));
  }

  /**
   * Whether a {@code Deny} statement forbids an anonymous request to read the objects it covers. It errs the other way
   * from {@link #mayAllowRead}: its {@code Condition} is taken to hold, e.g. {@code aws:SecureTransport} being
   * {@code false}, which the plain-HTTP website endpoint would meet anyway, and its {@code Not*} elements apply
   * unless they exclude the read.
   */
  private static boolean mayDenyRead(JsonNode statement) {
    boolean principal = statement.has("NotPrincipal")
        ? !matchesEveryPrincipal(statement.path("NotPrincipal"))
        : matchesEveryPrincipal(statement.path("Principal"));
    boolean action = statement.has("NotAction")
        ? !matchesReadAction(statement.path("NotAction"))
        : matchesReadAction(statement.path("Action"));
    return principal && action;
  }

  /**
   * Whether a {@code Principal} names every principal: {@code "*"}, or {@code {"AWS": "*"}}.
   */
  private static boolean matchesEveryPrincipal(JsonNode principal) {
    if (principal.isObject()) {
      return asList(principal.path("AWS")).stream().anyMatch(aws -> "*".equals(aws.asString("")));
    }
    return asList(principal).stream().anyMatch(value -> "*".equals(value.asString("")));
  }

  /**
   * Whether an {@code Action} covers reading an object. Action names are case-insensitive and may use the same
   * wildcards as resources, e.g. {@code s3:Get*}.
   */
  private static boolean matchesReadAction(JsonNode action) {
    return asList(action).stream()
        .map(value -> wildcardPattern(value.asString("").trim(), Pattern.CASE_INSENSITIVE))
        .anyMatch(pattern -> READ_ACTIONS.stream().anyMatch(read -> pattern.matcher(read).matches()));
  }

  private static List<Pattern> resourcePatterns(JsonNode resource) {
    return asList(resource).stream().map(value -> wildcardPattern(value.asString(""), 0)).toList();
  }

  /**
   * A resource or action pattern of a policy as a regular expression: {@code *} stands for any characters and
   * {@code ?} for one, and everything else is matched literally.
   */
  private static Pattern wildcardPattern(String pattern, int flags) {
    StringBuilder regex = new StringBuilder();
    StringBuilder literal = new StringBuilder();
    for (int i = 0; i < pattern.length(); i++) {
      char c = pattern.charAt(i);
      if (c == '*' || c == '?') {
        if (literal.length() > 0) {
          regex.append(Pattern.quote(literal.toString()));
          literal.setLength(0);
        }
        regex.append(c == '*' ? ".*" : ".");
      } else {
        literal.append(c);
      }
    }
    if (literal.length() > 0) {
      regex.append(Pattern.quote(literal.toString()));
    }
    return Pattern.compile(regex.toString(), Pattern.DOTALL | flags);
  }

  /**
   * A policy element that is either one value or an array of them, as a list of values.
   */
  private static List<JsonNode> asList(JsonNode node) {
    if (node == null || node.isMissingNode() || node.isNull()) {
      return List.of();
    }
    if (node.isArray()) {
      List<JsonNode> values = new ArrayList<>(node.size());
      node.forEach(values::add);
      return values;
    }
    return List.of(node);
  }

}
