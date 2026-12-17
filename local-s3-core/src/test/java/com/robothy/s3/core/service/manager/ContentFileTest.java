package com.robothy.s3.core.service.manager;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import com.robothy.s3.core.exception.LocalS3BadDigestException;
import com.robothy.s3.core.model.request.CompleteMultipartUploadPartOption;
import com.robothy.s3.core.model.request.CreateMultipartUploadOptions;
import com.robothy.s3.core.model.request.GetObjectOptions;
import com.robothy.s3.core.model.request.PutObjectOptions;
import com.robothy.s3.core.model.request.RequestChecksum;
import com.robothy.s3.core.model.request.UploadPartOptions;
import com.robothy.s3.core.model.answers.PutObjectAns;
import com.robothy.s3.core.model.answers.UploadPartAns;
import com.robothy.s3.core.service.ObjectService;
import com.robothy.s3.core.util.Checksums;
import com.robothy.s3.core.util.ContentDigests;
import com.robothy.s3.datatypes.enums.CheckSumAlgorithm;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import com.robothy.s3.core.Digests;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The content of an upload that is buffered in a file is handed over to the storage, which renames the file into
 * place when it can, rather than writing the content a second time.
 */
class ContentFileTest {

  private static final String BUCKET = "my-bucket";

  @Test
  void aPersistentStorageRenamesTheFileOfAnObject(@TempDir Path dataPath) throws IOException {
    LocalS3Manager manager = LocalS3Manager.createFileSystemS3Manager(dataPath);
    manager.bucketService().createBucket(BUCKET);
    ObjectService objectService = manager.objectService();
    Path storageDirectory = dataPath.resolve(LocalS3Manager.STORAGE_DIRECTORY);
    Path body = Files.writeString(Files.createDirectories(storageDirectory.resolve(".bodies")).resolve("body"),
        "Hello");

    String etag = objectService.putObject(BUCKET, "a.txt", PutObjectOptions.builder()
        .content(Files.newInputStream(body))
        .contentFile(body)
        .size(5)
        .build()).getEtag();

    assertFalse(Files.exists(body), "The file is renamed into the storage.");
    assertEquals(Digests.md5Hex("Hello"), etag);
    assertEquals("Hello", read(objectService, "a.txt"));
    assertEquals(1, countObjects(storageDirectory));
  }

  @Test
  void aPersistentStorageRenamesTheFileOfAPart(@TempDir Path dataPath) throws IOException {
    LocalS3Manager manager = LocalS3Manager.createFileSystemS3Manager(dataPath);
    manager.bucketService().createBucket(BUCKET);
    ObjectService objectService = manager.objectService();
    Path body = Files.writeString(dataPath.resolve("body"), "Hello");
    String uploadId = objectService.createMultipartUpload(BUCKET, "a.txt",
        CreateMultipartUploadOptions.builder().build());

    String etag = objectService.uploadPart(BUCKET, "a.txt", uploadId, 1, UploadPartOptions.builder()
        .contentLength(5)
        .dataFile(body)
        .build()).getEtag();
    objectService.completeMultipartUpload(BUCKET, "a.txt", uploadId,
        List.of(CompleteMultipartUploadPartOption.builder().partNumber(1).build()));

    assertFalse(Files.exists(body));
    assertEquals(Digests.md5Hex("Hello"), etag);
    assertEquals("Hello", read(objectService, "a.txt"));
  }

  @Test
  void anInMemoryStorageCopiesTheFile(@TempDir Path directory) throws IOException {
    LocalS3Manager manager = LocalS3Manager.createInMemoryS3Manager();
    manager.bucketService().createBucket(BUCKET);
    ObjectService objectService = manager.objectService();
    Path body = Files.writeString(directory.resolve("body"), "Hello");

    objectService.putObject(BUCKET, "a.txt", PutObjectOptions.builder()
        .content(Files.newInputStream(body))
        .contentFile(body)
        .size(5)
        .build());

    assertTrue(Files.exists(body), "The file is left to its owner.");
    assertEquals("Hello", read(objectService, "a.txt"));
  }

  @Test
  void theContentOfARejectedObjectIsDeleted(@TempDir Path dataPath) throws IOException {
    LocalS3Manager manager = LocalS3Manager.createFileSystemS3Manager(dataPath);
    manager.bucketService().createBucket(BUCKET);
    ObjectService objectService = manager.objectService();
    Path body = Files.writeString(dataPath.resolve("body"), "Hello");

    assertThrows(LocalS3BadDigestException.class, () -> objectService.putObject(BUCKET, "a.txt",
        PutObjectOptions.builder()
            .content(Files.newInputStream(body))
            .contentFile(body)
            .contentMd5("AAAAAAAAAAAAAAAAAAAAAA==")
            .size(5)
            .build()));

    assertEquals(0, countObjects(dataPath.resolve(LocalS3Manager.STORAGE_DIRECTORY)));
  }

  /**
   * Content whose digests were measured while it was received, e.g. a large request body while it was written to its
   * file, is stored without being read again, with the digests that were measured; see
   * {@code docs/architecture.md#the-path-of-a-request}.
   */
  @Test
  void measuredContentOfAnObjectIsStoredWithoutBeingRead(@TempDir Path dataPath) throws IOException {
    LocalS3Manager manager = LocalS3Manager.createFileSystemS3Manager(dataPath);
    manager.bucketService().createBucket(BUCKET);
    ObjectService objectService = manager.objectService();
    Path body = Files.writeString(dataPath.resolve("body"), "Hello");

    PutObjectAns ans = objectService.putObject(BUCKET, "a.txt", PutObjectOptions.builder()
        .content(unreadable())
        .contentFile(body)
        .contentDigests(digests("Hello", CheckSumAlgorithm.CRC64NVME, CheckSumAlgorithm.CRC32))
        .checksum(RequestChecksum.of(CheckSumAlgorithm.CRC32, checksum(CheckSumAlgorithm.CRC32, "Hello")))
        .contentMd5(java.util.Base64.getEncoder().encodeToString(Digests.md5("Hello")))
        .size(5)
        .build());

    assertFalse(Files.exists(body), "The file is renamed into the storage.");
    assertEquals(Digests.md5Hex("Hello"), ans.getEtag());
    assertEquals(5, ans.getSize());
    assertEquals(checksum(CheckSumAlgorithm.CRC32, "Hello"), ans.getChecksum().getValue());
    assertEquals("Hello", read(objectService, "a.txt"));
  }

  /**
   * The checksum that was measured is verified like one that is computed by reading the content.
   */
  @Test
  void theMeasuredChecksumOfAnObjectIsVerified(@TempDir Path dataPath) throws IOException {
    LocalS3Manager manager = LocalS3Manager.createFileSystemS3Manager(dataPath);
    manager.bucketService().createBucket(BUCKET);
    ObjectService objectService = manager.objectService();
    Path body = Files.writeString(dataPath.resolve("body"), "Hello");

    assertThrows(LocalS3BadDigestException.class, () -> objectService.putObject(BUCKET, "a.txt",
        PutObjectOptions.builder()
            .content(unreadable())
            .contentFile(body)
            .contentDigests(digests("Hello", CheckSumAlgorithm.CRC64NVME, CheckSumAlgorithm.CRC32))
            .checksum(RequestChecksum.of(CheckSumAlgorithm.CRC32, checksum(CheckSumAlgorithm.CRC32, "World")))
            .size(5)
            .build()));

    assertEquals(0, countObjects(dataPath.resolve(LocalS3Manager.STORAGE_DIRECTORY)));
  }

  @Test
  void measuredDataOfAPartIsStoredWithoutBeingRead(@TempDir Path dataPath) throws IOException {
    LocalS3Manager manager = LocalS3Manager.createFileSystemS3Manager(dataPath);
    manager.bucketService().createBucket(BUCKET);
    ObjectService objectService = manager.objectService();
    Path body = Files.writeString(dataPath.resolve("body"), "Hello");
    String uploadId = objectService.createMultipartUpload(BUCKET, "a.txt",
        CreateMultipartUploadOptions.builder().build());

    String etag = objectService.uploadPart(BUCKET, "a.txt", uploadId, 1, UploadPartOptions.builder()
        .contentLength(5)
        .data(unreadable())
        .dataFile(body)
        .dataDigests(digests("Hello", Checksums.DEFAULT_ALGORITHM))
        .build()).getEtag();
    objectService.completeMultipartUpload(BUCKET, "a.txt", uploadId,
        List.of(CompleteMultipartUploadPartOption.builder().partNumber(1).build()));

    assertFalse(Files.exists(body));
    assertEquals(Digests.md5Hex("Hello"), etag);
    assertEquals("Hello", read(objectService, "a.txt"));
  }

  /**
   * A part of an upload that names a checksum, which the request of the part doesn't name, is read for it: that
   * checksum wasn't measured while the part was received.
   */
  @Test
  void aPartIsReadForAChecksumThatWasntMeasured(@TempDir Path dataPath) throws IOException {
    LocalS3Manager manager = LocalS3Manager.createFileSystemS3Manager(dataPath);
    manager.bucketService().createBucket(BUCKET);
    ObjectService objectService = manager.objectService();
    Path body = Files.writeString(dataPath.resolve("body"), "Hello");
    String uploadId = objectService.createMultipartUpload(BUCKET, "a.txt",
        CreateMultipartUploadOptions.builder().checksumAlgorithm(CheckSumAlgorithm.SHA256).build());

    UploadPartAns ans = objectService.uploadPart(BUCKET, "a.txt", uploadId, 1, UploadPartOptions.builder()
        .contentLength(5)
        .dataFile(body)
        .dataDigests(digests("Hello", Checksums.DEFAULT_ALGORITHM))
        .build());

    assertEquals(checksum(CheckSumAlgorithm.SHA256, "Hello"), ans.getChecksum().getValue());
    assertEquals(Digests.md5Hex("Hello"), ans.getEtag());
    assertFalse(Files.exists(body));
  }

  @Test
  void anInMemoryStorageStoresMeasuredContentWithoutReadingTheStream(@TempDir Path directory) throws IOException {
    LocalS3Manager manager = LocalS3Manager.createInMemoryS3Manager();
    manager.bucketService().createBucket(BUCKET);
    ObjectService objectService = manager.objectService();
    Path body = Files.writeString(directory.resolve("body"), "Hello");

    String etag = objectService.putObject(BUCKET, "a.txt", PutObjectOptions.builder()
        .content(unreadable())
        .contentFile(body)
        .contentDigests(digests("Hello", Checksums.DEFAULT_ALGORITHM))
        .size(5)
        .build()).getEtag();

    assertEquals(Digests.md5Hex("Hello"), etag);
    assertEquals("Hello", read(objectService, "a.txt"));
  }

  private static ContentDigests digests(String content, CheckSumAlgorithm... algorithms) {
    ContentDigests.Accumulator accumulator = ContentDigests.accumulator(List.of(algorithms));
    byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
    accumulator.update(bytes, 0, bytes.length);
    return accumulator.finish();
  }

  private static String checksum(CheckSumAlgorithm algorithm, String content) throws IOException {
    return Checksums.encode(Checksums.compute(algorithm,
        new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8))));
  }

  /**
   * The stream of content that has been measured, which the storage takes over instead of reading it.
   */
  private static InputStream unreadable() {
    return new InputStream() {
      @Override
      public int read() throws IOException {
        throw new IOException("The measured content is read again.");
      }
    };
  }

  private static String read(ObjectService objectService, String key) throws IOException {
    try (InputStream in = objectService.getObject(BUCKET, key, GetObjectOptions.builder().build()).getContent()) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  private static long countObjects(Path storageDirectory) throws IOException {
    // The object files are spread over subdirectories; the directory of the request bodies holds none.
    try (Stream<Path> files = Files.walk(storageDirectory)) {
      return files.filter(Files::isRegularFile).count();
    }
  }

}
