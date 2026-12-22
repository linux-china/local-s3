package com.robothy.s3.rest.utils;

import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import tools.jackson.core.JsonPointer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.exc.JsonNodeException;

/**
 * Tells a value of a JSON request that can't be read as what its operation expects, e.g. an object in place of a
 * number, from the failure of LocalS3 to read a document that it stored: see
 * {@code docs/semantics.md#malformed-requests}.
 *
 * <p>The services of Iceberg and of S3 Tables read the trees of a request and of the stored metadata alike, and a value
 * that doesn't fit fails both with a {@linkplain JsonNodeException}. Only the one of a request is an error of the
 * client; damaged metadata answered with a {@code 400} would send the developer looking for a mistake of theirs.
 */
public final class RequestBodyValues {

  private static final int MAX_VALUE_LENGTH = 100;

  private RequestBodyValues() {
  }

  /**
   * Describe the value of the request that an exception is about.
   *
   * @param e the exception.
   * @param body reads the body of the request again; only called for an exception that a value caused.
   * @return the message for the client; empty if the exception isn't about a value of the request.
   */
  public static Optional<String> describeMalformed(RuntimeException e, Supplier<? extends JsonNode> body) {
    if (!(e instanceof JsonNodeException failure) || failure.getNode() == null) {
      return Optional.empty();
    }
    Search search = new Search(failure.getNode());
    // Compared by value, since the services read copies of the nodes of the request.
    search.visit(body.get(), JsonPointer.empty());
    if (search.matches == 0) {
      return Optional.empty();
    }
    String value = failure.getNode().toString();
    if (value.length() > MAX_VALUE_LENGTH) {
      value = value.substring(0, MAX_VALUE_LENGTH) + "...";
    }
    return Optional.of("The request has a value of the wrong type or out of range"
        + (search.matches == 1 ? " at '" + search.first + "'" : "") + ": " + value);
  }

  private static final class Search {

    private final JsonNode value;

    private int matches;

    private JsonPointer first;

    private Search(JsonNode value) {
      this.value = value;
    }

    private void visit(JsonNode node, JsonPointer path) {
      if (node.equals(value)) {
        matches++;
        first = first == null ? path : first;
      }
      if (node.isObject()) {
        for (Map.Entry<String, JsonNode> property : node.properties()) {
          visit(property.getValue(), path.appendProperty(property.getKey()));
        }
      } else if (node.isArray()) {
        for (int i = 0; i < node.size(); i++) {
          visit(node.get(i), path.appendIndex(i));
        }
      }
    }

  }

}
