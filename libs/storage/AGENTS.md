# Storage Library - Development Guide

> For general conventions, testing commands, and architecture patterns, see the [root AGENTS.md](../../AGENTS.md).

## Purpose

File storage abstraction with pluggable backends. Ships local filesystem, AWS
S3 / S3-compatible, and Google Cloud Storage adapters behind a single
`IFileStorage` port, plus pure file validation, a Java-AWT image processor
(resize + thumbnails, no native deps), signed-URL generation, a
`:wagoe/storage` Integrant key, and Ring upload/download handlers.

## Key Namespaces

| Namespace | Purpose |
|-----------|---------|
| `wagoe.storage.ports` | Protocols: `IFileStorage`, `IFileStreams`, `IStreamingFileStorage`, `IFileListing`, `IStorageService`, `ISignedFiles`, `ISignedFileStreams`, `IUploadIndex`, `IUploadPages`, `IExportJobStore`, `IImageProcessor` |
| `wagoe.storage.core.validation` | Pure: size/type/extension validation, filename sanitization, MIME lookup |
| `wagoe.storage.core.uploads` | Pure: the upload index record and the data-export section |
| `wagoe.storage.shell.upload-index` | `JdbcUploadIndex` on `storage_uploads`, and its boot-time table creation |
| `wagoe.storage.shell.data-export` | `UploadDataExporter` (`IDataExporter` + `IFileExporter`) and `UploadRetention` (`:storage/uploads`) |
| `wagoe.storage.core.export-jobs` | Pure: an export job's states, expiry and status view |
| `wagoe.storage.shell.export-job-store` | `JdbcExportJobStore` (`IExportJobStore`) on `storage_export_jobs` |
| `wagoe.storage.shell.export-jobs` | Data export as a background job: request (one open job per subject and requester, `:export-requests-per-hour` per requester, default 5), job handler, download, `:storage/export-archives` retention |
| `wagoe.storage.shell.export-job-http` | `/me/export-jobs` routes, mounted when the jobs module is on; `ExportJobs`, the `privacy/IExportJobs` other modules ask as `:wagoe/export-jobs` |
| `wagoe.storage.schema` | Malli schemas: `FileData`, `FileMetadata`, `StorageResult`, `ImageInfo`, `*StorageConfig` |
| `wagoe.storage.shell.service` | `StorageService` record and `create-storage-service` — validation + storage + optional image processing; its own `IStorageService` is deprecated for the port's (BOU-1107) |
| `wagoe.storage.shell.adapters.local` | `LocalFileStorage` — filesystem, content-addressed keys with directory sharding |
| `wagoe.storage.shell.adapters.s3` | `S3FileStorage` — AWS S3 / S3-compatible (MinIO, DO Spaces) via AWS SDK v2 |
| `wagoe.storage.shell.adapters.gcs` | `GCSFileStorage` — Google Cloud Storage via `google-cloud-storage`; V4 signed URLs |
| `wagoe.storage.shell.adapters.spool` | A streamed file spooled to a temporary file before upload |
| `wagoe.storage.shell.adapters.image-processor` | `JavaImageProcessor` — Java AWT / `javax.imageio` |
| `wagoe.storage.shell.module-wiring` | `:wagoe/storage` + `:wagoe/storage-routes` Integrant keys |
| `wagoe.storage.shell.http-handlers` | Ring handlers + `storage-routes` (the module's `:api` contribution) |

## Ports

### `IFileStorage` — the storage seam (every adapter implements it)

```clojure
(store-file          [this file-data metadata])       ; => {:key :url :size :content-type :stored-at}
(retrieve-file       [this file-key])                 ; => {:bytes :content-type :size} or nil
(delete-file         [this file-key])                 ; => boolean
(file-exists?        [this file-key])                 ; => boolean; throws when it cannot tell
(generate-signed-url [this file-key expiration-seconds]) ; => url string or nil
```

- `file-data` is `{:bytes <byte-array> :content-type <string>}`.
- `metadata` is `{:filename <string> :path <optional> :visibility :public|:private}`.
- Local `generate-signed-url` issues a real HMAC-SHA256 signed URL
  (`?expires=<epoch>&v=<content hash>&signature=<hex>`) when `:signing-secret`
  is configured, living at most `validation/max-signed-seconds` (7 days). The serving
  route enforces it via `local/verify-signed-url` and serves only the content
  it was signed for, so a replaced or deleted file kills it (BOU-991). A member
  who leaves a tenant keeps a URL they hold until it expires. Without a secret
  it falls back to the plain public URL (or `nil` if `:url-base` is unset).
- **A signed URL is only checked where a route checks it.** The URL is built as
  `<url-base>/<key>`, and the module's own download route
  (`<http-base-path>/download/<key>`, mounted under `/api/v1` when
  `:expose-http? true`) is the only thing that calls `verify-signed-url`. So
  with a secret configured, point `:url-base` at that route. Aimed at a CDN or
  a static server, the link resolves and the signature is never verified.

### `IStreamingFileStorage` — optional, a file written to a stream

```clojure
(store-stream [this {:keys [write! content-type]} metadata]) ; => store-file's result
```

`(write! out)` writes the file to an OutputStream. Local, S3 and GCS implement
it by spooling to a temporary file (local: `<root>/.spool/`, cleared of
abandoned spools at boot), so the length is known up front and a
writer that throws stores nothing. Export archives use it; a caller holding
another adapter falls back to `store-file` (see `export-jobs/store-archive!`).

### `IFileListing` — optional, the stored files a page at a time

```clojure
(list-files [this prefix {:keys [limit after]}]) ; => {:files [{:key :size :stored-at}] :next token}
```

Key order, `:limit` 1000 at most (S3's). A nil prefix lists under the store's
`:prefix`, or everything without one; a `:path` file is under its path. S3 and
GCS page with their continuation token; local sorts every key under its root,
less `.versions` and `.spool` (`.tenants/` is listed), and skips symlinks.
For orphan sweeps on a cloud store (BOU-1149); the GCS test fake pages out of
order, so its paging is checked against a stub.

### `IUploadIndex` — who stored which file

`IFileStorage` cannot list files, so the service records every upload in
`storage_uploads`: `{:key :user-id :tenant-id :size :content-type :stored-at}`.
Pass the owner as `:owner {:user-id :tenant-id}` in the upload metadata; the
upload routes take it from the request. When recording fails the file is
deleted and the upload fails. `remove-file` forgets the record. Data export
(`:storage` section, files in a zip export) and the `:storage/uploads`
retention policy read the index; retention keeps an upload `:wagoe/storage
:in-use?` says the app still refers to. It pages by `IUploadPages`, a cursor on
(stored-at, key), so a kept upload is read once a run; an index without it
falls back to `uploads-stored-before`, which a full page of kept ones ends (BOU-1081).
A store straight through `IFileStorage` is not recorded. Keys are compared case-sensitively on every engine
(`db/ensure-binary-collation!` on MySQL), and a re-store of one key is a
`db/upsert!`, which retries a racing insert and a MySQL deadlock.
`IUploadLookup/find-upload`, beside it, tells the mounted routes who owns a key;
they refuse to boot without it (WGE-107).

### `IImageProcessor` — optional image ops

```clojure
(resize-image     [this image-bytes dimensions])  ; dimensions {:width w :height h}, either nil => proportional
(create-thumbnail [this image-bytes size])        ; size is an INTEGER (max dimension), NOT a map
(get-image-info   [this image-bytes])             ; => {:width :height :format :size}
(is-image?        [this bytes content-type])      ; => boolean
```

## Adapters & config selection

### Local (`create-local-storage`)

```clojure
(require '[wagoe.storage.shell.adapters.local :as local])

(def storage
  (local/create-local-storage
    {:base-path "uploads"          ; required — root dir
     ;; With :signing-secret, this must be the public URL of the mounted
     ;; download route — nothing else verifies the signature.
     :url-base  "https://app.example.com/api/v1/storage/download"
     :signing-secret (System/getenv "STORAGE_SIGNING_SECRET") ; optional: signed URLs; 32+ chars
     :create-directories? true     ; default true
     :logger    logger}))          ; optional
```

- Auto-generated key (no `:path`): `{shard}/{timestamp}-{uuid}-{hash16}.{ext}`
  where `shard` = first 2 hex chars of the content SHA-256 (directory sharding
  to avoid huge dirs). With an explicit `:path`, the key is
  `{sanitized-path}/{sanitized-filename}`, below `.tenants/{tenant-id}/` for an
  upload in a tenant, so tenants' names never collide; no caller may name
  `.tenants` itself (BOU-991).
- A file's version, which a signed URL carries as `v`, is recorded at
  `.versions/{key}` with the file's size and modification time when the
  adapter writes it (each writer the stamp of its own spooled file), and
  removed with it, so a signed URL does not hash the file again. A file whose
  size or time no longer match, written another way, and one with no record
  are hashed and recorded. `retrieve-file` hashes the bytes it returns, so its
  `:version` is always theirs (BOU-1080).
- The download route streams: `IFileStreams/open-file` opens the file and
  checks its size and time before and after, so the version it reports is the
  streamed bytes' (BOU-1106). Replaced while it opened, it falls back to
  `retrieve-file`. An adapter without `IFileStreams` is read whole.

### S3 (`create-s3-storage` / `close-s3-storage`)

```clojure
(require '[wagoe.storage.shell.adapters.s3 :as s3])

(def storage
  (s3/create-s3-storage
    {:bucket      "my-bucket"      ; required
     :region      "us-east-1"      ; required
     :access-key  "..."            ; optional — falls back to DefaultCredentialsProvider
     :secret-key  "..."            ; optional
     :endpoint    "http://localhost:9000" ; optional — MinIO/Spaces; enables path-style access
     :prefix      "app/"           ; optional — key prefix
     :public-read? false           ; optional — PUBLIC_READ vs PRIVATE ACL
     :logger      logger}))

(s3/close-s3-storage storage)      ; releases S3Client + S3Presigner — call on shutdown
```

- S3 key: `{prefix}/{timestamp}-{uuid8}.{ext}`.
- Signed URLs use `S3Presigner` (`X-Amz-*` query params); public objects get a
  direct `https://{bucket}.s3.amazonaws.com/{key}` URL.

### GCS (`create-gcs-storage` / `close-gcs-storage`)

```clojure
(require '[wagoe.storage.shell.adapters.gcs :as gcs])

(def storage
  (gcs/create-gcs-storage
    {:bucket           "my-bucket"   ; required
     :project-id       "my-project"  ; required
     :credentials-path "sa.json"     ; optional — else Application Default Credentials
     :prefix           "app/"        ; optional — key prefix
     :public-read?     false         ; optional — controls public-URL emission
     :logger           logger}))

(gcs/close-gcs-storage storage)      ; releases the GCS client — call on shutdown
```

- GCS key: `{prefix}/{timestamp}-{uuid8}.{ext}`.
- `generate-signed-url` uses GCS V4 signing (needs service-account credentials);
  returns `nil` + logs on failure.

## Wiring — `:wagoe/storage` Integrant key

`wagoe.storage.shell.module-wiring` ships `defmethod ig/init-key
:wagoe/storage`, dispatching on `:provider` (`:local` / `:s3` / `:gcs`). It
builds the adapter + a default image processor and returns
`{:provider <kw> :storage <IFileStorage> :service <IStorageService>}`; the
halt-key closes the S3/GCS client. `:wagoe/storage-routes` turns the service
into the module's `:api` contribution. The config matches the `wagoe new` catalogue
(`:local` accepts `:root` as an alias for `:base-path`):

```clojure
:wagoe/storage {:provider :local :root "uploads"}
;; or :s3 / :gcs — see the adapter configs above
```

`ig-config` adds `:wagoe/storage-routes`; it is mounted only with
`:expose-http? true`. `wagoe.storage.schema/StorageConfig` is the shape.

To wire the factories by hand instead (no Integrant), use
`create-storage-service`:

```clojure
(require '[wagoe.storage.shell.service :as service])
(require '[wagoe.storage.shell.adapters.image-processor :as img])

(def svc
  (service/create-storage-service
    {:storage         storage                 ; required — any IFileStorage
     :image-processor (img/create-image-processor {:logger logger}) ; optional
     :logger          logger}))               ; optional
```

`create-storage-service` throws if `:storage` is missing. The service is the
imperative shell: it sanitizes filenames, runs pure `validate-file`, then
delegates to the adapter, wrapping results as `{:success bool ...}`.

## Usage — service layer (`IStorageService`)

Call the service through `wagoe.storage.ports/IStorageService`: another module
or an app then needs no storage shell namespace, which `bb check:ports` refuses
(BOU-1077). `wagoe.storage.shell.service/IStorageService`, the same methods, is
deprecated and stays until 2.0 (BOU-1107). `StorageService` gets the port one by
`extend`: inline, its methods would clash with the shell protocol's.

```clojure
(require '[wagoe.storage.ports :as ports])

;; Upload with validation options
(ports/upload-file svc
  {:bytes (.getBytes "hi") :content-type "text/plain"}
  {:filename "note.txt"}
  {:max-size 5242880 :allowed-types ["text/plain"] :allowed-extensions ["txt"]})
;=> {:success true :data {:key "..." :url "..." :size 2 :content-type "text/plain" :stored-at #inst"..."}}
;=> {:success false :errors [{:code :file-too-large :message "..." :details {...}}]}

;; Upload an image, optionally producing a thumbnail
(ports/upload-image svc image-bytes
  {:filename "pic.jpg"}
  {:create-thumbnail true :thumbnail-size 200})
;=> {:success true :original {...} :thumbnail {...}}

(ports/download-file svc file-key)   ; => {:bytes :content-type :size} or nil
(ports/remove-file   svc file-key)   ; => boolean
(ports/get-file-url  svc file-key 3600) ; signed (S3 private) or public URL
```

`ports/signed-file` serves what `get-file-url` signed from an app's own route:
`(ports/signed-file svc file-key (:query-params request))` is the file when the
signature is valid, unexpired and for the file as it is now, else nil. On S3
and GCS it is nil: their own store checks their URLs.
`ports/open-signed-file` is the same, streamed: `{:input-stream :size
:content-type :version}`, which the caller closes. Use it for large files.

To bypass the service, call the `wagoe.storage.ports` fns directly on an
adapter (`store-file`, `retrieve-file`, `file-exists?`, `delete-file`,
`generate-signed-url`) — but you then lose validation and filename sanitization.

## Validation (pure — `wagoe.storage.core.validation`)

```clojure
(require '[wagoe.storage.core.validation :as v])

(v/validate-file file-data metadata {:max-size 5242880 :allowed-types ["image/jpeg"]})
;=> {:valid? true :data {...}} | {:valid? false :errors [{:code ... :message ...}]}

(v/sanitize-filename "../../etc/passwd")  ; => "etcpasswd" (strips .., separators, non-word chars)
```

- Never throws — returns result maps. Error codes: `:file-too-large`,
  `:invalid-content-type`, `:invalid-extension`, `:not-an-image`.
- `default-max-file-size` = 10 MB. `image-mime-types` / `common-mime-types` back
  the type checks and extension→MIME lookup.

## HTTP endpoints (`storage-routes`)

`(http-handlers/storage-routes svc {:base-path "/storage"})` returns
the module's **`:api` contribution** — a vector of Reitit route data. Paths
carry NO `/api` prefix (versioning adds `/api/v1`). Mount via the module route
mechanism (`:wagoe/storage-routes`). Every endpoint requires a signed-in user,
which the platform enforces (BOU-568) — except the download route when a
`:signing-secret` is set: there the signature is the credential, so the route is
`:public true` and a signed link works without a session. Without a secret it
stays behind login:

| Method | Path | Handler |
|--------|------|---------|
| POST | `/storage/upload` | multipart `file` + `path`/`visibility`; query `max-size`, `allowed-types`, `allowed-extensions` only narrow `:upload-limits` (BOU-1076) |
| POST | `/storage/upload/image` | multipart `file` + `create-thumbnail`, `thumbnail-size` |
| GET | `/storage/download/{*file-key}` | streams bytes with `Content-Disposition: attachment` |
| DELETE | `/storage/delete/{*file-key}` | 204 on success, 404 otherwise |
| GET | `/storage/url/{*file-key}` | query `expiration` (default 3600) → JSON `{:url :expiration-seconds}` |

`:may-access?` in config (a fn or qualified symbol, `(fn [request file-key])`)
narrows every key route beside the tenant rule, admins included: refused is a
404, and an upload may not replace that key (BOU-1075).

`/storage` is the default `:base-path` (`:http-base-path` in config). `{*file-key}` matches the whole key, slashes included.

Errors are the framework's one JSON error body, `{"error": {"type" "message" "details"}}`,
built by `wagoe.platform.core.http.problem-details`.

## Gotchas

1. **`create-thumbnail` takes an integer**, not a map — `size` is the max
   dimension (aspect ratio preserved), and it never scales up (BOU-1084). Passing
   a map will break. A thumbnail is always a PNG, named `thumb-<filename>.png`,
   so `:upload-limits` must allow PNG for one to be stored. `resize-image` keeps
   the source format and throws on a JPEG (no RGB path yet) instead of returning
   empty bytes.
2. **Validation never throws.** The service also catches adapter exceptions and
   returns `{:success false :errors [{:code :storage-error ...}]}`.
3. **Image processor is optional.** `upload-image` only builds a thumbnail
   `(when (and create-thumbnail image-processor) ...)`; a failed thumbnail does
   not fail the original upload.
4. **The extension decides a file's type** (`validation/content-type-of`), on
   every upload: it is validated, stored and served as that type, whatever the
   client declared. An unknown extension is `application/octet-stream`, so the
   image route refuses it (BOU-1078).
5. **Cloud resources must be released** — call `close-s3-storage` /
   `close-gcs-storage` on shutdown (the `:wagoe/storage` halt-key does this).
6. **Local signed URLs** are real HMAC-SHA256 signatures **only with a
   `:signing-secret`**; a serving route must call `local/verify-signed-url` and
   compare the URL's `v` with `retrieve-file`'s `:version` (the filesystem
   adapter can't). Without a secret the URL is the plain public one.
7. **GCS public-read?** controls public-URL *emission*, not object ACLs — make
   the bucket/object publicly accessible via GCS itself for those URLs to work.

## Testing

```bash
clojure -M:test :storage
```

Adapter tests are tagged `^:integration`. The local-adapter suite writes to the
`target/test-storage` temp directory with cleanup fixtures. The image-processor
suite exercises real `javax.imageio` encode/decode.

## Links

- [Library README](README.md)
- [Root AGENTS Guide](../../AGENTS.md)
