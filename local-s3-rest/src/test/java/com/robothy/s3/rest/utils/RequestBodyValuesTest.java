package com.robothy.s3.rest.utils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Optional;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.exc.JsonNodeException;
import tools.jackson.databind.json.JsonMapper;

class RequestBodyValuesTest {

  private static final ObjectMapper JSON = JsonMapper.builder().build();

  private static final JsonNode BODY = JSON.readTree("""
      {"updates":[{"action":"set-current-schema","schema-id":{"a":1}}],"twice":[[2],[2]],"a/b":[3]}""");

  @Test
  void namesTheValueAndItsPlaceInTheRequest() {
    assertEquals(Optional.of("The request has a value of the wrong type or out of range at '/updates/0/schema-id': "
        + "{\"a\":1}"), describe(BODY.at("/updates/0/schema-id").deepCopy()));
    assertEquals(Optional.of("The request has a value of the wrong type or out of range at '/a~1b': [3]"),
        describe(BODY.path("a/b")));
    // Which of the two it is isn't known, as the values are the same.
    assertEquals(Optional.of("The request has a value of the wrong type or out of range: [2]"),
        describe(BODY.at("/twice/1")));
  }

  @Test
  void shortensALongValue() {
    JsonNode body = JSON.createObjectNode().set("a", JSON.createArrayNode().add("x".repeat(1000)));
    String message = RequestBodyValues.describeMalformed(failure(body.path("a")), () -> body).orElseThrow();
    assertTrue(message.length() < 200, message);
    assertTrue(message.endsWith("..."), message);
  }

  /** Damaged metadata, or a mistake of LocalS3, isn't an error of the client. */
  @Test
  void aValueThatIsNotOfTheRequestIsNotDescribed() {
    assertTrue(describe(JSON.readTree("{\"a\":2}")).isEmpty());
    assertTrue(describe(JSON.missingNode()).isEmpty());
    assertTrue(RequestBodyValues.describeMalformed(new IllegalStateException("closed"), () -> {
      throw new AssertionError("The body isn't read for another exception.");
    }).isEmpty());
  }

  private static Optional<String> describe(JsonNode value) {
    return RequestBodyValues.describeMalformed(failure(value), () -> BODY);
  }

  private static JsonNodeException failure(JsonNode value) {
    return value.isMissingNode() ? JsonNodeException.from(value, "missing")
        : assertThrows(JsonNodeException.class, value::asString);
  }

}
