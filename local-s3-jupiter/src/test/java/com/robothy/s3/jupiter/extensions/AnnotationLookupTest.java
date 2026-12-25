package com.robothy.s3.jupiter.extensions;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import com.robothy.s3.jupiter.LocalS3;
import com.robothy.s3.jupiter.LocalS3Endpoint;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.Bucket;

/**
 * {@code @LocalS3} is found wherever JUnit finds the extensions it registers: on the class or method itself, on an
 * annotation composed with it, on a superclass, and on an interface. The bucket of each service tells which annotation
 * it was launched from.
 */
class AnnotationLookupTest {

  @LocalS3(buckets = "base")
  abstract static class AnnotatedBase {
  }

  @LocalS3(buckets = "interface")
  interface AnnotatedInterface {
  }

  // Not @Inherited, as a user may well leave that out.
  @LocalS3(buckets = "composed")
  @Target({ElementType.TYPE, ElementType.METHOD})
  @Retention(RetentionPolicy.RUNTIME)
  @interface Composed {
  }

  @Composed
  abstract static class ComposedBase {
  }

  @Nested
  class OnASuperclass extends AnnotatedBase {

    @Test
    void test(S3Client s3) {
      assertEquals(List.of("base"), buckets(s3));
    }

  }

  @Nested
  class OnAnInterface implements AnnotatedInterface {

    @Test
    void test(S3Client s3) {
      assertEquals(List.of("interface"), buckets(s3));
    }

  }

  @Nested
  @Composed
  class OnAComposedAnnotation {

    @Test
    void test(S3Client s3) {
      assertEquals(List.of("composed"), buckets(s3));
    }

  }

  @Nested
  class OnTheComposedAnnotationOfASuperclass extends ComposedBase {

    @Test
    void test(S3Client s3) {
      assertEquals(List.of("composed"), buckets(s3));
    }

  }

  @Nested
  class OnAMethod {

    @Test
    @Composed
    void composed(S3Client s3) {
      assertEquals(List.of("composed"), buckets(s3));
    }

  }

  @Nested
  @LocalS3(buckets = "own")
  class TheOneOfTheClassReplacesTheInheritedOne extends AnnotatedBase {

    @Test
    void test(S3Client s3) {
      assertEquals(List.of("own"), buckets(s3));
    }

    @Test
    @Composed
    void theOneOfTheMethodComesFirst(S3Client s3) {
      assertEquals(List.of("composed"), buckets(s3));
    }

  }

  @Nested
  class NestedClasses extends AnnotatedBase {

    private static int port;

    @BeforeAll
    static void rememberThePort(LocalS3Endpoint endpoint) {
      port = endpoint.port();
    }

    @Nested
    class WithoutAnAnnotation {

      @Test
      void useTheServiceOfTheEnclosingClass(LocalS3Endpoint endpoint) {
        assertEquals(port, endpoint.port());
      }

    }

    @Nested
    class ThatInheritTheAnnotation extends AnnotatedBase {

      @Test
      void haveAServiceOfTheirOwn(LocalS3Endpoint endpoint, S3Client s3) {
        assertNotEquals(port, endpoint.port());
        assertEquals(List.of("base"), buckets(s3));
      }

    }

  }

  private static List<String> buckets(S3Client s3) {
    return s3.listBuckets().buckets().stream().map(Bucket::name).toList();
  }

}
