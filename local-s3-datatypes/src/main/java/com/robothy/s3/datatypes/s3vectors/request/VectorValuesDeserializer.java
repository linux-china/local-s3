package com.robothy.s3.datatypes.s3vectors.request;

import java.util.Arrays;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.deser.std.StdDeserializer;

/**
 * Reads the values of a vector, which are numbers, see {@code docs/apis.md#supported-amazon-s3-vectors-apis}. Jackson
 * itself reads {@code null} and an empty string as {@code 0}, which nothing could tell from a value of the vector.
 */
final class VectorValuesDeserializer extends StdDeserializer<float[]> {

  VectorValuesDeserializer() {
    super(float[].class);
  }

  @Override
  public float[] deserialize(JsonParser parser, DeserializationContext context) {
    if (!parser.isExpectedStartArrayToken()) {
      return (float[]) context.handleUnexpectedToken(getValueType(context), parser);
    }
    float[] values = new float[64];
    int size = 0;
    for (JsonToken token = parser.nextToken(); token != JsonToken.END_ARRAY; token = parser.nextToken()) {
      if (size == values.length) {
        values = Arrays.copyOf(values, size * 2);
      }
      values[size++] = switch (token) {
        case VALUE_NUMBER_INT, VALUE_NUMBER_FLOAT -> parser.getFloatValue();
        // Rejected with the other values that aren't finite, by an error that names the vector and the index.
        case VALUE_NULL -> Float.NaN;
        default -> (float) context.handleUnexpectedToken(Float.TYPE, parser);
      };
    }
    return Arrays.copyOf(values, size);
  }

}
