package com.robothy.s3.rest.utils;

import com.robothy.s3.core.exception.LocalS3InvalidArgumentException;

/**
 * Values that a response answers as a header, but that no request header carried here, so that nothing has checked yet
 * that a header can carry them: see {@code docs/semantics.md#request-validation}.
 */
public final class HeaderValues {

  private HeaderValues() {
  }

  /**
   * Whether a value has a control character, e.g. a line break, that no header can carry.
   *
   * @param value the value.
   * @return {@code true} if it has one.
   */
  public static boolean hasControlCharacter(String value) {
    return value.chars().anyMatch(HeaderValues::isControlCharacter);
  }

  /**
   * Check a value that is about to be stored, or to be answered as a header.
   *
   * @param argumentName the name of the field or of the parameter that carries the value.
   * @param value the value; {@code null} for none.
   * @return the value.
   * @throws LocalS3InvalidArgumentException if the value has a control character.
   */
  public static String requireNoControlCharacter(String argumentName, String value) {
    if (value != null && hasControlCharacter(value)) {
      // The value itself isn't answered: XML can't carry most control characters either.
      throw new LocalS3InvalidArgumentException(argumentName, null,
          "The value of " + argumentName + " has a control character, e.g. a line break, which no header can carry.");
    }
    return value;
  }

  /**
   * Check a value that is about to be answered as a header, which carries the characters of ISO-8859-1: Netty would
   * replace every other one with a {@code ?}.
   *
   * @param argumentName the name of the parameter that carries the value.
   * @param value the value.
   * @return the value.
   * @throws LocalS3InvalidArgumentException if the value has a character that a header can't carry.
   */
  public static String requireHeaderValue(String argumentName, String value) {
    requireNoControlCharacter(argumentName, value);
    if (value.chars().anyMatch(c -> c > 0xFF)) {
      throw new LocalS3InvalidArgumentException(argumentName, value,
          "Header value cannot be represented using ISO-8859-1. Encode a file name as filename*=UTF-8''... instead.");
    }
    return value;
  }

  /**
   * A value as a header can carry it: each control character becomes a space, and the whitespace around the value, which
   * isn't part of the value of a header, is removed.
   *
   * @param value the value.
   * @return the value of the header.
   */
  public static String toHeaderValue(String value) {
    if (value.isEmpty() || value.charAt(0) > ' ' && value.charAt(value.length() - 1) > ' '
        && !hasControlCharacter(value)) {
      return value;
    }
    StringBuilder header = new StringBuilder(value.length());
    value.chars().forEach(c -> header.append(isControlCharacter(c) ? ' ' : (char) c));
    return header.toString().trim();
  }

  private static boolean isControlCharacter(int c) {
    return c < ' ' && c != '\t' || c == 0x7F;
  }

}
