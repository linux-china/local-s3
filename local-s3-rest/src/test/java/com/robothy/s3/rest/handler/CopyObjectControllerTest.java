package com.robothy.s3.rest.handler;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import com.robothy.netty.http.RouterHttpRequest;
import com.robothy.s3.core.exception.LocalS3InvalidArgumentException;
import com.robothy.s3.core.model.request.CopyObjectOptions;
import com.robothy.s3.rest.constants.AmzHeaderNames;
import com.robothy.s3.rest.service.ServiceFactory;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Mockito;

class CopyObjectControllerTest {

  @MethodSource("copySources")
  @ParameterizedTest
  void parseCopyOptions(String copySource, CopyObjectOptions result) {
    ServiceFactory serviceFactory = Mockito.mock(ServiceFactory.class);
    CopyObjectController copyObjectController = new CopyObjectController(serviceFactory);
    RouterHttpRequest request = RouterHttpRequest.builder().headers(Map.of(AmzHeaderNames.X_AMZ_COPY_SOURCE, copySource)).build();
    if (result == null) {
      assertThrows(LocalS3InvalidArgumentException.class, () -> copyObjectController.parseCopyOptions(request));
    } else {
      assertEquals(result, copyObjectController.parseCopyOptions(request));
    }
  }

  @Test
  void testParseMetadataDirectiveAndUserMetadata() {
    ServiceFactory serviceFactory = Mockito.mock(ServiceFactory.class);
    CopyObjectController copyObjectController = new CopyObjectController(serviceFactory);

    // Test REPLACE directive with user metadata
    RouterHttpRequest request = RouterHttpRequest.builder().headers(Map.of(
        AmzHeaderNames.X_AMZ_COPY_SOURCE, "/my-bucket/a.txt",
        AmzHeaderNames.X_AMZ_METADATA_DIRECTIVE, "REPLACE",
        AmzHeaderNames.X_AMZ_META_PREFIX + "key1", "value1",
        AmzHeaderNames.X_AMZ_META_PREFIX + "key2", "value2")).build();

    Map<String, String> expectedMetadata = new HashMap<>();
    expectedMetadata.put("key1", "value1");
    expectedMetadata.put("key2", "value2");

    CopyObjectOptions options = copyObjectController.parseCopyOptions(request);
    assertEquals(CopyObjectOptions.MetadataDirective.REPLACE, options.getMetadataDirective());
    assertEquals(expectedMetadata, options.getUserMetadata());

    // Test COPY directive (no user metadata should be parsed)
    request = RouterHttpRequest.builder().headers(Map.of(
        AmzHeaderNames.X_AMZ_COPY_SOURCE, "/my-bucket/a.txt",
        AmzHeaderNames.X_AMZ_METADATA_DIRECTIVE, "COPY",
        AmzHeaderNames.X_AMZ_META_PREFIX + "key3", "value3")).build();

    options = copyObjectController.parseCopyOptions(request);
    assertEquals(CopyObjectOptions.MetadataDirective.COPY, options.getMetadataDirective());
    assertEquals(Collections.emptyMap(), options.getUserMetadata());

    // Test default directive (should be COPY)
    request = RouterHttpRequest.builder().headers(Map.of(AmzHeaderNames.X_AMZ_COPY_SOURCE, "/my-bucket/a.txt")).build();
    options = copyObjectController.parseCopyOptions(request);
    assertEquals(CopyObjectOptions.MetadataDirective.COPY, options.getMetadataDirective());
  }

  @Test
  void aMetadataHeaderWithoutANameIsRejectedOnlyIfTheMetadataIsReplaced() {
    CopyObjectController copyObjectController = new CopyObjectController(Mockito.mock(ServiceFactory.class));
    Map<String, String> headers = new HashMap<>(Map.of(
        AmzHeaderNames.X_AMZ_COPY_SOURCE, "/my-bucket/a.txt",
        AmzHeaderNames.X_AMZ_META_PREFIX, "v"));
    assertEquals(Collections.emptyMap(), copyObjectController.parseCopyOptions(
        RouterHttpRequest.builder().headers(headers).build()).getUserMetadata());

    headers.put(AmzHeaderNames.X_AMZ_METADATA_DIRECTIVE, "REPLACE");
    RouterHttpRequest replacing = RouterHttpRequest.builder().headers(headers).build();
    assertThrows(LocalS3InvalidArgumentException.class, () -> copyObjectController.parseCopyOptions(replacing));
  }

  @Test
  void testInvalidMetadataDirective() {
    ServiceFactory serviceFactory = Mockito.mock(ServiceFactory.class);
    CopyObjectController copyObjectController = new CopyObjectController(serviceFactory);

    RouterHttpRequest request = RouterHttpRequest.builder().headers(Map.of(
        AmzHeaderNames.X_AMZ_COPY_SOURCE, "/my-bucket/a.txt",
        AmzHeaderNames.X_AMZ_METADATA_DIRECTIVE, "INVALID")).build();

    assertThrows(LocalS3InvalidArgumentException.class, () -> copyObjectController.parseCopyOptions(request));
  }

  static Stream<Arguments> copySources() {

    CopyObjectOptions parsedOptionsWithVersion = CopyObjectOptions.builder()
        .sourceBucket("my-bucket").sourceKey("a.txt").sourceVersion("666").build();

    CopyObjectOptions parsedOptionsWithoutVersion = CopyObjectOptions.builder()
        .sourceBucket("my-bucket").sourceKey("a.txt").build();

    return Stream.of(
      arguments("/my-bucket/a.txt?versionId=666", parsedOptionsWithVersion),
      arguments("my-bucket/a.txt?versionId=666", parsedOptionsWithVersion),
      arguments("my-bucket/a.txt?versionId", parsedOptionsWithoutVersion),
      arguments("my-bucket/a.txt?versionId=", parsedOptionsWithoutVersion),
      arguments("my-bucket/a.txt?versionIdFoo=1", parsedOptionsWithoutVersion),
      arguments("my-bucket/a.txt?foo=1&versionId=666", parsedOptionsWithVersion),
      arguments("my-bucket/a.txt?versionId=6=6", CopyObjectOptions.builder()
          .sourceBucket("my-bucket").sourceKey("a.txt").sourceVersion("6=6").build()),
      arguments("my-bucket/folder/?versionId=666", CopyObjectOptions.builder()
          .sourceBucket("my-bucket").sourceKey("folder/").sourceVersion("666").build()),
      arguments("my-bucket/folder/", CopyObjectOptions.builder()
          .sourceBucket("my-bucket").sourceKey("folder/").build()),
      arguments("/my-bucket/a/b/", CopyObjectOptions.builder()
          .sourceBucket("my-bucket").sourceKey("a/b/").build()),
      arguments("/my-bucket/a+b.txt", CopyObjectOptions.builder()
          .sourceBucket("my-bucket").sourceKey("a+b.txt").build()),
      arguments("/my-bucket/a%2Bb%20c.txt", CopyObjectOptions.builder()
          .sourceBucket("my-bucket").sourceKey("a+b c.txt").build()),
      arguments("a.txt", null),
      arguments("/a.txt/", null),
      arguments("/a.txt", null),
      arguments("a.txt/", null)
    );
  }


}