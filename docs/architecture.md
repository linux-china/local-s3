# Architecture

This page is for contributors, and for users who want to know why LocalS3 behaves the way it does under concurrency or
after a crash. It covers the modules, the path of a request, the concurrency model around `BucketGuard`, the layers of
storage, and the layout of a data directory.

- [Modules](#modules)
- [The path of a request](#the-path-of-a-request)
- [BucketGuard: the concurrency model](#bucketguard-the-concurrency-model)
- [Metadata and storage](#metadata-and-storage)
- [Persistence layout](#persistence-layout)

## Modules

| Module | Responsibility |
|---|---|
| `local-s3-datatypes` | The request and response models of S3 and S3 Vectors (Jackson XML / JSON). |
| `local-s3-core` | The metadata model, the services, the storage, the locks, persistence and vector search. No HTTP. |
| `local-s3-rest` | The Netty HTTP server: routing, controllers, SigV4 verification, CORS, virtual hosts, change listeners, admin endpoints. |
| `local-s3-jupiter` | The JUnit 5 extension `@LocalS3`, which injects `S3Client` and `S3VectorsClient`. |
| `local-s3-testcontainers` | `LocalS3Container`. |
| `local-s3-standalone` | The executable fat jar and the Docker images (JVM and GraalVM native). |
| `local-s3-spring-boot-starter` | The starter for Spring Boot 3/4 applications. |
| `local-s3-integration-test` | End-to-end tests with the AWS SDK v2, DuckDB and Apache Iceberg. Not published. |

`local-s3-core` knows nothing of HTTP, so the services can be called directly, e.g. through
`localS3.getS3Manager().objectService()`, and behave the same as through the HTTP API: they take the same locks and
publish the same changes.

## The path of a request

```
socket ─▶ event loop (Netty)                                  ─▶ executor (virtual thread per request)
          HttpRequestDecoder                                      LocalS3Router ─▶ controller
          LocalS3HttpRequestDecoder  (head verified, body            │
                                      buffered in heap or file)     ▼
          LocalS3HttpResponseEncoder                              service (local-s3-core)
          LocalS3HttpMessageHandler  ◀── response written ───────   │  BucketGuard: lock, persist, publish
                                                                     ▼
                                                                  metadata store + storage
```

+ **Event loop.** `LocalS3ServerInitializer` builds the pipeline. HTTP parsing, body aggregation and response encoding
  run on the connection's event loop. A body up to `requestBodyFileThreshold` (4 MiB) is buffered on the heap, a larger
  one in a temporary file, written by the executor so that an event loop never waits for the disk. In `PERSISTENCE`
  mode that file is created under `.storage/.request-bodies/`, on the file system of the storage, so that storing an
  upload renames the file into place instead of writing the body a second time. An `aws-chunked` body, the default of
  the AWS SDKs over plain HTTP, is decoded while it is written, with its chunk signatures verified chunk by chunk, so
  its file holds the decoded content and is renamed like any other. A smaller `aws-chunked` body, buffered on the heap,
  is decoded by the same decoder once it is complete, so both sizes reject a malformed body alike (`IncompleteBody`).
  A signed `aws-chunked` body that is received encoded, e.g. one without `x-amz-decoded-content-length`, has its chunk
  and trailer signatures verified by that decoder too, once it is received, and what it decodes to is discarded: one
  parser reads the chunks and the trailer of every body.
  In `IN_MEMORY` mode the large body of a `PUT`, i.e.
  of `PutObject` and `UploadPart`, is received into the heap instead, decoded the same way, in chunks that the
  `InMemoryStorage` takes over when it stores the body (`HeapContent`): the upload neither touches the disk, e.g. a
  small `/tmp` of a CI container, nor is held twice. Its declared length is reserved in the budget of the storage
  (`maxInMemoryBytes`) before `100 Continue` is sent, so a body that can't fit is answered `507 InsufficientStorage`
  before it is uploaded. A body of another method, one whose length isn't declared, or one larger than 2 GiB, is
  still buffered in a file of the default temporary directory. Whether in a file or in the heap, the large body of a
  `PUT`, other than an append, is measured while it is written, by the executor and alongside the receiving of the
  rest: its length, its MD5, which is its ETag, the checksum that the request names, or else the default one
  (`CRC64NVME`), and the SHA-256 of a signed payload, i.e. one whose `x-amz-content-sha256` is a hash, which the
  signature is verified with. Neither verifying nor storing it reads the body again; only a checksum that the request
  doesn't name, e.g. that of the multipart upload a part belongs to, is computed by reading the body once more.
+ **Verification before the body.** The signature of a request with a body is verified from its head, before
  `100 Continue` is sent, so a request that fails anyway is never uploaded. A browser form upload is the exception:
  its credentials are fields of the body, so `PostObjectController` verifies them once the body is received.
  A client that doesn't send `Expect: 100-continue`, like the AWS SDK for most operations, sends the body anyway:
  the error is answered at once, and the connection is closed only once the body has been received and discarded, since
  closing it with unread input would reset it before the client reads the error. The same goes for a body that is
  rejected for its size, from its head or while it is received, and for one that fails to be decoded or stored; see
  [Request validation](semantics.md#request-validation) for how much is discarded.
+ **Executor.** `LocalS3HttpMessageHandler` hands the request to the executor, which all connections share, and stops
  reading the connection until the response is written. The requests of a connection are handled one at a time, in
  order; a slow request only holds up its own connection. What was already read of a request that a client pipelined
  waits in `LocalS3HttpRequestDecoder` until then as well, since the decoder answers some requests itself: neither a
  rejection nor a `100 Continue` may overtake the response of the request before it.
+ **Routing.** `LocalS3Router` picks the route whose conditions on parameters and headers are the most specific, never
  depending on registration order. A request that still matches several routes equally, e.g. `?acl&tagging`, is
  answered with `InvalidRequest`. Routes are verified for ambiguity when the router is built.
+ **Streaming.** A controller writes a `StreamingRouterHttpResponse`, so the content of a large object is streamed from the
  storage rather than loaded into memory.

`InFlightRequests` counts every request from the moment it is handed to the executor until its response is written,
which is what a graceful shutdown waits for.

## BucketGuard: the concurrency model

Every operation of a service on a bucket runs through the `BucketGuard` of its LocalS3 service. The guard ties three
things together, so that they can't disagree: the **lock** of the bucket, the **persistence** of the bucket, and the
**publication** of its changes.

```java
// A read
return withBucketReadLock(bucketName, () -> ...);

// A change
return changeBucket(bucketName, BucketGuard.Change.UPDATE, () -> ...);
```

The services call it explicitly, through `BucketGuardApplicable`, so the lock and the persistence of an operation are
visible where the operation is implemented.

### Locks

+ **One read-write lock per bucket.** `DefaultBucketLock` stripes the buckets over 64 `ReentrantReadWriteLock`s by the
  hash of the bucket name, so the locks take bounded memory however many buckets come and go. Two buckets that share a
  stripe may wait for each other, which is safe because an operation locks a single bucket.
+ **Per service.** Each LocalS3 service has its own locks, so services in the same JVM don't block each other.
+ **Reentrant, not upgradable.** An operation may call another operation on the same bucket. A change nested in a
  change of the same bucket runs within the outer one, which persists the bucket once. An operation that holds the
  read lock must not call one that changes the bucket.
+ **Exclusive operations.** Around every bucket lock, an operation holds a service-wide lock for reading.
  `exclusive(...)`, e.g. `reset()`, takes it for writing: it waits for the operations in progress and holds off new ones.
+ **A reset holds off the requests.** Each manager has its own service-wide lock, and `LocalS3#reset()` resets four
  managers one after the other, then creates the default buckets, the Iceberg warehouse and the seeded objects again.
  So `LocalS3` has one more lock around all of that: every request of its server holds it for reading while it is
  routed and handled (`RequestGate`), and the reset holds it for writing. The reset request `POST /_admin/reset` holds
  nothing, since it takes the lock itself. The changes that the reset makes are delivered once it releases the lock,
  so a listener that calls the service over HTTP doesn't wait for the reset that waits for it. The changes that a
  request makes are delivered once the request releases the lock too, before its response is written: a listener on
  the thread of the request that calls the service over HTTP would otherwise hold off a reset that the call waits for.

### Why a bucket lock, and not a lock per key

A lock per bucket serializes the changes of a bucket, which looks like a bottleneck. What takes the time is kept outside
the lock, though:

+ `PutObject` and `UploadPart` store the content **before** taking the lock. Only the commit of the metadata, which
  takes microseconds, holds the write lock; a failed commit deletes the stored content.
+ `GetObject` opens the content under the read lock, and the caller streams it without the lock.

What the lock buys is that every conditional write and delete (`If-Match`, `If-None-Match`) is evaluated and applied
atomically, so of the requests that race for a key exactly one wins; see [semantics.md](semantics.md#conditional-requests).
A lock per key would add little on top of that, and would complicate the operations that span keys, such as
`DeleteObjects`, listings and `DeleteBucket`.

### A change

`change(bucket, CREATE | UPDATE | DELETE, operation)` runs the operation under the write lock and then:

1. **Starts a storage transaction.** Within it, deleting an object only records the deletion (`TransactionalStorage`).
2. **Runs the operation**, which changes the in-memory metadata of the bucket. The metadata records which object keys
   it handed out for change (`BucketChangeScope`).
3. **Persists the bucket** to the metadata store: the settings of the bucket and only the changed keys.
4. **Commits the transaction**, which performs the recorded deletions.

If the operation or the persistence fails:

+ the objects written during the transaction are deleted, and the recorded deletions are discarded;
+ in a `PERSISTENCE` service, the in-memory metadata of the bucket is reloaded from the store, dropping what was changed
  in memory only — unless the failure is a rejection of the request (a `LocalS3Exception` or a
  `LocalS3VectorException`), which the services raise before they change anything;
+ in an `IN_MEMORY` service, which has no store to reload from (see [Metadata](#metadata-locals3store)), the change of
  an S3 bucket is undone in memory instead: the bucket records the state of each object key and of the multipart
  uploads of each key before the operation first changes them, together with its settings, and restores them, so a
  failed operation leaves no part of its change behind, rejection or not. A bucket that the operation created is
  removed again, and one that it deleted is put back. Recording keeps only the versions of a key that the operation
  touches, not a copy of all of them, so writing a key with many versions doesn't cost a copy of its history. A vector
  bucket of an `IN_MEMORY` service records nothing to undo, so a failed change of it keeps what it changed.

Deleting only after the metadata is persisted means that persisted metadata never references a deleted object, even if
the process dies in between; at worst an unreferenced file is left behind.

If the commit that makes a persisted change durable fails (`MetadataStore.sync()` of a `DURABLE` service, e.g. on a
full disk), the change is already in the store and in memory, and is served from then on, whether or not it reached the
file. Nothing is undone and nothing is deleted: neither the objects that the change deleted, nor those it references,
including the content that the operation stored before it took the lock, e.g. the body of a `PutObject` or an
`UploadPart`, or the payload of a `PutObjectAnnotation`. The request fails with a `ChangeNotDurableException`, which
answers `500 InternalError`, and its change events are dropped like those of any failed change. What is left
unreferenced is deleted when the data directory is opened next.

A change that fails in any other way, e.g. once its bucket is persisted and before it is made durable, ends its
transaction as well, and deletes nothing: the persisted bucket may reference the objects written during it.

Deleting content that is already gone, e.g. a content file removed by hand or a data directory copied in part, logs a
warning and counts as deleted, so the key that references it can still be deleted or overwritten, and its multipart
uploads aborted or expired. Reading such content still fails: a request answers `500 InternalError`, and the error log
names the request path, i.e. the bucket and key, and the ID of the missing content.

Such a file, or one whose deletion failed, is removed later: when a `PERSISTENCE` service opens a data directory
that no other service of the JVM has open, a background thread deletes the content files under `.storage/ab/cd/`
that the metadata didn't reference when the directory was opened, and that were last modified more than a minute
before. It reads a snapshot of the metadata of that moment, so it is correct while the service handles requests, and
opening a directory doesn't wait for its files to be listed. 

The same sweep deletes the temporary files that a process which died left behind, `.storage/.<id>.<uuid>.tmp` and
`.storage/.request-bodies/*.tmp`, under the same rule of a minute; nothing references them, so they are deleted whatever
the metadata holds. Neither a storage nor a server deletes them when it is created, since another service of the JVM may
be writing them over the same data directory. A request body file that is renamed into place is marked as modified
first, since a rename keeps the time its upload began: every content file is last modified when it was stored, or
later.

### Change events

The changes an operation publishes are held back until the outermost change of the thread has ended. A change that was
persisted is then delivered, after the bucket lock is released, so a listener may call the services again; a change
that failed is dropped. See [semantics.md](semantics.md#change-events).

## Metadata and storage

A service keeps two kinds of data apart:

+ **Metadata**: buckets, their settings, and for every object key its versions, tags, ACLs and the ID of each version's
  content; multipart uploads and their parts; vector buckets and their indexes.
+ **Content**: the bytes of objects and parts, and the values of vectors, each stored under an ID that the metadata
  references.

### Metadata: `LocalS3Store`

A `PERSISTENCE` service keeps its metadata in an [H2 MVStore](https://www.h2database.com/html/mvstore.html),
`buckets.mvstore` in its data directory, wrapped by `LocalS3Store`.

An `IN_MEMORY` service keeps the metadata of its S3 buckets and its vector buckets only in the heap: storing a bucket
writes nothing (`HeapBucketMetadataStore`), so a change costs no serialization. The heap is then the only copy, and there
is nothing to reload a bucket from after a failed change. A failed change of an S3 bucket is undone in memory instead
(see [A change](#a-change)). A vector bucket records no undo: an operation on it that fails after it changed the
metadata keeps that change. This is a deliberate trade-off of a service for tests.

Both modes count on the services to reject the requests that clients get wrong before they change anything: a
`PERSISTENCE` service doesn't reload a bucket after a rejection, and a vector bucket of an `IN_MEMORY` service
undoes nothing. For S3 buckets that is checked rather than assumed: `RejectedChangeLeavesMetadataUnchangedTest` runs the
rejections of the operations that change a bucket in several steps, e.g. `CompleteMultipartUpload`, `CopyObject`,
`RenameObject`, `DeleteObjects` and Object Lock, through `RejectionCheckingBucketGuard`, a guard of its tests that
compares a snapshot of the bucket before and after every rejected change.

With initial data, the metadata of an `IN_MEMORY` service is read once from the data directory's `buckets.mvstore`,
opened read-only, and never written back. The store is closed once it is read, so the metadata of every object is read
as the JSON the store holds, and parsed by a service the first time it uses the object (`MetadataSnapshot`); with the
initial data cache, the services that start from the same directory share that JSON, so starting one, or resetting it,
costs a reference per object rather than a copy of all of the metadata. The Iceberg REST catalog and S3 Tables of an `IN_MEMORY` service still use an
in-memory `LocalS3Store`, i.e. an MVStore that never writes a file.

`MVStoreBucketMetadataStore` spreads an S3 bucket over several maps, so that a change writes only what it changed:

| Map | Key | Value |
|---|---|---|
| `buckets` | bucket name | the settings of the bucket, e.g. region, versioning, ACL, CORS, without its objects |
| `objects/<bucket>` | object key | the metadata of the object without its versions, e.g. its virtual version |
| `versions/<bucket>` | object key + `\0` + version ID | the metadata of that version of the object, with the content IDs of its annotations, whose payloads are in `.storage/` |
| `uploads/<bucket>` | object key | the multipart uploads in progress for that key |
| `vectors/buckets` | vector bucket name | the settings of the vector bucket, e.g. encryption and policy, without its indexes |
| `vectors/indexes/<bucket>` | index name | the configuration of the index, without its vectors |
| `vectors/objects/<bucket>/<index>` | vector ID | the metadata of the vector: its storage ID, dimension and metadata |

The values are JSON, so the metadata model needs no `Serializable`, and a later version that adds fields still reads
the store. An object records the versions that change, so adding a version to a key that holds a thousand writes one
version rather than all of them; the versions of a key are adjacent in `versions/<bucket>` and read by a range scan. A
store written before the versions had a map of their own holds every version of a key in `objects/<bucket>`, which is
still read, and is moved to `versions/<bucket>` the first time the key is written. A vector bucket is spread the same way (`MVStoreVectorBucketMetadataStore`): an index records the vectors
that change, so a `PutVectors` or `DeleteVectors` writes the vectors of the request rather than the whole bucket. Unlike
the objects of an S3 bucket, the metadata of the vectors is read whole when the store is opened, since a `QueryVectors`
filters all vectors of an index anyway. A store of an earlier 2.5 snapshot, which kept a vector bucket as one value of
`vectors/buckets`, is spread over these maps when it is opened for writing.

**Lazy loading.** Opening a persistent store reads the keys of the objects, not their metadata. Each key gets an
`ObjectMetadataRef`, which reads the metadata from `objects/<bucket>` and `versions/<bucket>` on first use; `ObjectMetadataCache` bounds how
many are in heap (`LOCAL_S3_OBJECT_METADATA_CACHE_MAX_ENTRIES`). It evicts with a clock (second chance): reading
metadata that is in heap only sets a flag of its reference, without a lock, and room is made by sweeping the references
in turn, sparing, once, those read since the sweep last passed them. A walk over the objects of a bucket, i.e. a listing
or a lifecycle run, reads them without marking them as read, and keeps what it had to read only while the cache has
room, so walking a bucket larger than the cache doesn't push out the metadata that the service serves. A reference that
a change holds is pinned until the change is written.

**Sharing.** MVStore locks the file it opens, so the services of a JVM that use the same data directory share one open
store, reference-counted, and closed when the last of them shuts down. A service that opens the directory while the
store is being closed waits until it is, and opens it anew. The file is compacted once most of it is room that
superseded chunks take: in place for a bounded time while the store is open, and rewritten when it is closed.

**Commits.** `PersistencePolicy.DURABLE` commits every change before its request is answered; `FAST` lets MVStore
commit in the background, at most a second later, and commits the rest on close. `DURABLE` survives a killed process,
not a power loss: MVStore doesn't `fsync` a commit, and `LocalFileSystemStorage` doesn't `fsync` content before it renames it into place. After a power loss, a version's metadata may therefore survive while its content is truncated or missing; LocalS3 is a service for development and tests, and syncing every write would cost far more than it protects. The `BucketGuard` writes a change into the maps under the lock of the
bucket, and commits it (`MetadataStore.sync()`) once the lock is released, so the concurrent writers of a bucket share a
commit; the content that the change deleted is deleted after that commit. A `FAST` store has no commit to wait for:
`LocalS3Store.whenDurable` holds the deletion until MVStore has written the chunk that holds the change, checked every
200 ms, or until the store is closed. See
[deployment.md](deployment.md#persistence-policy).

### Content: the `Storage` layers

`Storage` is a key-value store of content by ID. The implementations compose:

| Storage | Role |
|---|---|
| `InMemoryStorage` | Content on the heap, in chunks, so an object may exceed the largest Java array. |
| `LocalFileSystemStorage` | One file per ID under `.storage/`, written to a temporary file and renamed into place, so a crash leaves the old content or none. Read-only over initial data. |
| `TransactionalStorage` | Defers deletions to the commit of a change, and deletes the writes of a failed one; see [A change](#a-change). |
| `LayeredStorage` | A writable frontend over a read-only backend: writes and deletes go to the frontend, reads fall through to the backend. |
| `CopyOnAccessStorage` | Over a read-only backend, copies an object into the heap the first time it is read, within a shared byte budget (`CopyBudget`). |

How a service combines them:

| Mode | Metadata | Content |
|---|---|---|
| `IN_MEMORY` | heap only | `TransactionalStorage` over `InMemoryStorage` |
| `IN_MEMORY` with initial data | heap only, loaded from the data directory's `buckets.mvstore`, opened read-only | `TransactionalStorage` over a `LayeredStorage` over the read-only directory; with the initial data cache, over a `CopyOnAccessStorage` over it, shared by the services that start from the same directory |
| `PERSISTENCE` | `buckets.mvstore` | `TransactionalStorage` over `LocalFileSystemStorage` |

Vectors mirror this with `VectorStorage`: `InMemoryVectorStorage`, `FileSystemVectorStorage`, `TransactionalVectorStorage`
and `LayeredVectorStorage`. `FileSystemVectorStorage` keeps all vectors of one dimension in one file of fixed-length
records, and in memory in contiguous `float` arrays, so a query reads no file.

## Persistence layout

```
<data-path>/
├── buckets.mvstore            metadata of all S3 buckets and vector buckets
├── .storage/                  content of objects, parts and annotation payloads
│   ├── 3f/a2/<id>             one file per content ID, in two levels of hashed subdirectories
│   └── .request-bodies/       temporary files of large request bodies, renamed into place on store
└── vectors/
    └── .storage/
        └── vectors-<d>.vec    all vectors of dimension <d>
```

+ **`buckets.mvstore`** holds every piece of metadata, of S3 and S3 Vectors alike, so a copy of this file taken while the
  service is stopped is a consistent point of the whole service. Everything else in the directory is referenced from it
  by ID.
+ **`.storage/ab/cd/<id>`**: the subdirectories are named by a hash of the ID (`ShardedFileLayout`), not by its bits,
  because IDs generated around the same time share their high bits. This keeps any one directory small, which matters
  for listing and lookups on some file systems. The layout decides where existing files are found, so it must never
  change.
+ **`vectors-<d>.vec`**: a 16-byte header (magic `LS3VECTS`, format version, dimension) followed by records of
  `8 + 4·d` bytes, the storage ID and the `float32` values, little-endian. A record whose ID is `0` is free and reused.
  A vector is written as a free record first and its ID last, so a crash never leaves a partial vector. A writable
  storage keeps each file open from its first write until the service is closed, so a `PutVectors` of many vectors
  doesn't open the file once per vector.

### Layouts of earlier versions

| Before 2.5 | 2.5 |
|---|---|
| `.storage/<id>`, flat | `.storage/ab/cd/<id>` — moved on start, one rename at a time, and only looked for in the subdirectories afterwards |
| one file per vector | `vectors/.storage/vectors-<d>.vec` — the files of `vectors/.storage/` are imported on start and deleted; 2.4 wrote them to `.storage/` of the working directory instead, where they aren't looked for |

A read-only storage, e.g. over the initial data of an `IN_MEMORY` service, reads both layouts of the content and changes
nothing.
