package com.robothy.s3.core.service;

/**
 * LocalS3 object service abstraction.
 */
public interface ObjectService extends LocalS3MetadataApplicable, StorageApplicable,
    PutObjectService, GetObjectService, GetPartService, DeleteObjectService, ListObjectsService, ListObjectVersionsService,
    CreateMultipartUploadService, UploadPartService, UploadPartCopyService, CompleteMultipartUploadService, CopyObjectService,
    ObjectTaggingService, ObjectAnnotationService, ObjectAclService, DeleteObjectsService, AbortMultipartUploadService, ListPartsService,
    ListObjectsV2Service, ListMultipartUploadsService, ObjectLockService, RenameObjectService, RestoreObjectService,
    LifecycleExecutionService {


}
