package com.robothy.s3.core.service.loader;

import com.robothy.s3.core.model.internal.BucketMetadata;
import com.robothy.s3.core.model.internal.LocalS3Metadata;
import com.robothy.s3.core.model.internal.MetadataSnapshot;
import com.robothy.s3.core.storage.MetadataStore;
import java.nio.file.Path;

/**
 * Load {@linkplain LocalS3Metadata} from file system.
 */
public interface FileSystemS3MetadataLoader {

  /**
   * Create a {@linkplain FileSystemS3MetadataLoader} with default implementation.
   *
   * @return a new {@linkplain FileSystemS3MetadataLoader} instance.
   */
  static FileSystemS3MetadataLoader create() {
    return new DefaultFileSystemS3MetadataLoader();
  }

  /**
   * Load {@linkplain LocalS3Metadata} from the store of the given {@code s3Path}, which is opened and closed again.
   * The metadata of each object is read while the store is open, and parsed the first time it is needed.
   *
   * @param s3Path that contains {@linkplain LocalS3Metadata}.
   * @return loaded {@linkplain LocalS3Metadata} instance.
   */
  default LocalS3Metadata load(Path s3Path) {
    return loadSnapshot(s3Path).copy();
  }

  /**
   * Load a {@linkplain MetadataSnapshot} of the store of the given {@code s3Path}, which is opened and closed again, to
   * {@linkplain MetadataSnapshot#copy() copy} the metadata from as often as needed, e.g. for each service that starts
   * from the same initial data.
   *
   * @param s3Path that contains {@linkplain LocalS3Metadata}.
   * @return the snapshot of the metadata.
   */
  MetadataSnapshot loadSnapshot(Path s3Path);

  /**
   * Load {@linkplain LocalS3Metadata} from an open metadata store, e.g. the one that a manager writes to, which must
   * not be opened a second time.
   *
   * @param bucketMetaStore the store that holds the buckets.
   * @return loaded {@linkplain LocalS3Metadata} instance.
   */
  LocalS3Metadata load(MetadataStore<BucketMetadata> bucketMetaStore);

}
