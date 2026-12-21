package com.robothy.s3.rest;

import static org.junit.jupiter.api.Assertions.assertTrue;
import com.robothy.s3.core.exception.S3ErrorCode;
import com.robothy.s3.core.exception.vectors.LocalS3VectorErrorType;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Keeps the errors that the documents name with their status, e.g. {@code `416 InvalidPartNumber`}, in step with
 * {@link S3ErrorCode} and {@link LocalS3VectorErrorType}.
 *
 * <p>Users write the assertions of their tests from the documents, so a status that drifts from the code makes them
 * assert the wrong one; the documents once had {@code 400} for {@code InvalidPartNumber}. The check is by the code that
 * a client receives rather than by the name of the constant, because the two differ: the documents once named
 * {@code InvalidCopySourceRange}, a code that no client ever sees.
 *
 * <p>Errors that are raised without these enums, e.g. those of the Iceberg REST catalog and of S3 Tables, and HTTP
 * reasons such as {@code 200 OK} aren't checked.
 */
class ErrorCodeDocumentationTest {

  private static final Path ROOT = Path.of("..").toAbsolutePath().normalize();

  /** An error named with its status, in code, e.g. {@code `404 NoSuchKey`}. */
  private static final Pattern DOCUMENTED_ERROR = Pattern.compile("`([1-5]\\d{2}) ([A-Z][A-Za-z]+)`");

  @Test
  void theDocumentsNameErrorsWithTheStatusTheyAreAnsweredWith() throws IOException {
    Map<String, Set<Integer>> statuses = new HashMap<>();
    for (S3ErrorCode error : S3ErrorCode.values()) {
      statuses.computeIfAbsent(error.code(), code -> new TreeSet<>()).add(error.httpStatus());
    }
    for (LocalS3VectorErrorType error : LocalS3VectorErrorType.values()) {
      statuses.computeIfAbsent(error.getCode(), code -> new TreeSet<>()).add(error.getStatus());
    }

    Set<String> checked = new TreeSet<>();
    List<String> wrong = new ArrayList<>();
    for (Path document : documents()) {
      List<String> lines = Files.readAllLines(document);
      for (int i = 0; i < lines.size(); i++) {
        Matcher matcher = DOCUMENTED_ERROR.matcher(lines.get(i));
        while (matcher.find()) {
          int status = Integer.parseInt(matcher.group(1));
          String name = matcher.group(2);
          String where = ROOT.relativize(document) + ":" + (i + 1) + " names " + matcher.group();
          if (statuses.containsKey(name)) {
            checked.add(name);
            if (!statuses.get(name).contains(status)) {
              wrong.add(where + ", which is answered with " + statuses.get(name));
            }
          } else if (Arrays.stream(S3ErrorCode.values()).anyMatch(error -> error.name().equals(name))) {
            wrong.add(where + ", a constant whose code is " + S3ErrorCode.valueOf(name).code());
          }
        }
      }
    }

    // Guards the reading above: if the documents stopped matching the pattern, nothing would be checked.
    assertTrue(checked.size() > 30, "The documents name only " + checked.size() + " errors with a status: " + checked);
    assertTrue(wrong.isEmpty(), "Errors whose status or code the documents get wrong:\n" + String.join("\n", wrong));
  }

  private static List<Path> documents() throws IOException {
    List<Path> documents = new ArrayList<>();
    documents.add(ROOT.resolve("README.md"));
    try (Stream<Path> files = Files.list(ROOT.resolve("docs"))) {
      files.filter(file -> file.toString().endsWith(".md")).sorted().forEach(documents::add);
    }
    return documents;
  }

}
