(ns wagoe.storage.shell.service
  "Storage service orchestrating file operations.

  This service coordinates file validation, storage, and image processing.
  Follows the Functional Core / Imperative Shell pattern where this service
  represents the imperative shell that coordinates pure validation logic
  with side-effectful storage operations."
  (:require [wagoe.core.utils.text :as text]
            [wagoe.storage.ports :as ports]
            [wagoe.storage.shell.adapters.local :as local]
            [wagoe.storage.core.uploads :as uploads]
            [wagoe.storage.core.validation :as validation]
            [wagoe.observability.logging.ports :as logging]
            [clojure.tools.logging :as log]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.time Instant]))

;; ============================================================================
;; Service Protocol
;; ============================================================================

(defprotocol ^{:deprecated "1.4.0"} IStorageService
  "Deprecated: use `wagoe.storage.ports/IStorageService`, the same methods,
  which `StorageService` implements too. Stays until 2.0 (BOU-1107)."

  (upload-file [_ file-data metadata options]
    "Upload a file with validation.

    Parameters:
    - file-data: Map with :bytes, or :file or :input-stream, which are streamed
      into storage (BOU-1080); a :content-type is ignored, the filename's
      extension decides it (BOU-1078)
    - metadata: Map with :filename and optional :path, :visibility, and
      :owner {:user-id :tenant-id}, which the upload index records
    - options: Map with optional :max-size, :allowed-types, :allowed-extensions

    Returns:
    Storage result map or validation errors")

  (upload-image [_ image-bytes metadata options]
    "Upload an image with optional processing.

    Parameters:
    - image-bytes: Byte array of the image
    - metadata: Map with :filename and optional :path, :visibility
    - options: Map with optional :resize, :create-thumbnail, :thumbnail-size

    Returns:
    Map with :original (storage result) and optional :thumbnail")

  (download-file [_ file-key]
    "Download a file by its storage key.

    Returns:
    File data map or nil if not found")

  (remove-file [_ file-key]
    "Remove a file from storage.

    Returns:
    Boolean indicating success")

  (get-file-url [_ file-key expiration-seconds]
    "Get a URL for accessing a file.

    For public files, returns direct URL.
    For private files, returns signed URL with expiration.

    Returns:
    URL string or nil"))

;; ============================================================================
;; Service Implementation
;; ============================================================================

(defn- index-upload!
  "Record `stored` in the upload index. A file the index does not know is
   invisible to data export and retention, so when recording fails the file
   is deleted again and the upload fails."
  [storage upload-index logger stored owner]
  (when upload-index
    (try
      (ports/record-upload! upload-index (uploads/upload-record stored owner (Instant/now)))
      (catch Exception e
        (try (ports/delete-file storage (:key stored))
             (catch Exception de
               (when logger
                 (logging/warn logger "Could not delete a file the upload index did not record"
                               {:event ::unindexed-file-kept :key (validation/key-for-log (:key stored)) :error (.getName (class de))}))))
        (throw e)))))

(def ^:private tenants-dir
  "Where the local adapter keeps tenants' named paths; no caller may name it."
  ".tenants")

(defn- local? [storage]
  (instance? wagoe.storage.shell.adapters.local.LocalFileStorage storage))

(defn- reserved-path?
  "Whether a normalized `path` names the tenants' directory (BOU-991) or the
   local adapter's versions (BOU-1080)."
  [path]
  ;; Lower case: on a case-insensitive filesystem `.Versions` is `.versions`
  (contains? #{tenants-dir local/versions-dir} (some-> path (str/split #"/") first text/lower-case)))

(defn- in-tenant-dir
  "A tenant's named `path` below `.tenants/<tenant-id>/`, under the local
   adapter: two tenants' `invoices/a.pdf` are two files, and nobody learns or
   occupies another tenant's names (BOU-991). S3 and GCS add a random suffix."
  [path tenant-id]
  (cond->> path
    (and path tenant-id) (str tenants-dir "/" tenant-id "/")))

(defn- refused-key?
  "Whether `metadata` names a key that holds a file `may-replace?` says no to (BOU-950).
   Only the local adapter writes a named key as is; S3 and GCS add a random suffix."
  [storage metadata {:keys [may-replace?]}]
  (when-let [k (and may-replace?
                    (local? storage)
                    (local/named-storage-key metadata))]
    ;; ponytail: checked before the write, not with it; two uploads racing for one path can both pass.
    (and (ports/file-exists? storage k) (not (may-replace? k)))))

(defn- copy-at-most!
  "Copy `in` to `out`, throwing ::too-large past `limit` bytes."
  [^java.io.InputStream in ^java.io.OutputStream out limit]
  (let [buf (byte-array 8192)]
    (loop [total 0]
      (let [n (.read in buf)]
        (when (pos? n)
          (when (> (+ total n) limit)
            (throw (ex-info "File too large" {:type ::too-large :size (+ total n) :max-size limit})))
          (.write out buf 0 n)
          (recur (+ total n)))))))

(defn store-written!
  "Store what `(write! out)` writes: streamed where `storage` can, built in
   memory for an adapter that cannot."
  [storage write! content-type metadata]
  (if (satisfies? ports/IStreamingFileStorage storage)
    (ports/store-stream storage {:write! write! :content-type content-type} metadata)
    (let [out (java.io.ByteArrayOutputStream.)]
      (write! out)
      (ports/store-file storage {:bytes (.toByteArray out) :content-type content-type} metadata))))

(defn- store!
  "Store `file-data`: its `:bytes`, or streamed from its `:file` or
   `:input-stream`, so a large upload never sits in memory (BOU-1080)."
  [storage {:keys [bytes file input-stream content-type] :as file-data} metadata max-size]
  (if bytes
    (ports/store-file storage file-data metadata)
    (store-written! storage
                    (fn [out]
                      (with-open [^java.io.InputStream in (if file (io/input-stream (io/file file)) input-stream)]
                        (copy-at-most! in out max-size)))
                    content-type metadata)))

(defn- signed-version
  "The version a signed URL names, when its `query-params` carry a valid,
   unexpired signature for `file-key`; nil otherwise. The local adapter signs
   with its secret; a cloud store checks its own URLs."
  [storage file-key {:strs [expires v signature]}]
  (when-let [secret (:signing-secret storage)]
    (when (local/verify-signed-url secret file-key {:expires expires :version v :signature signature})
      v)))

#_{:clj-kondo/ignore [:deprecated-var]} ; its own record keeps implementing it until 2.0
(defrecord StorageService [storage image-processor logger upload-index]
  IStorageService

  (upload-file [_ file-data metadata options]
    (when logger
      (logging/info logger "Upload file started"
                    {:event ::upload-file-started
                     :content-type (:content-type file-data)}))

    (try
      (let [on-local?          (local? storage)
            path               (validation/normalize-path (:path metadata))
            sanitized-metadata (-> metadata
                                   (update :filename validation/sanitize-filename)
                                   (assoc :path (cond-> path on-local? (in-tenant-dir (:tenant-id (:owner metadata))))))
            ;; Validated as it is served: by the name's extension (BOU-1078)
            file-data          (cond-> (assoc file-data :content-type (validation/content-type-of (:filename sanitized-metadata)))
                                 (:file file-data)         (assoc :size (.length (io/file (:file file-data))))
                                 ;; Its size is checked while it is copied
                                 (:input-stream file-data) (assoc :size 0))

            ;; Validate file
            validation-result (validation/validate-file file-data sanitized-metadata options)]

        (cond
          (not (:valid? validation-result))
          (do
            (when logger
              (logging/warn logger "Upload file validation failed"
                            {:event ::upload-file-validation-failed
                             :errors (:errors validation-result)}))
            {:success false
             :errors (:errors validation-result)})

          (and on-local? (reserved-path? path))
          {:success false
           :errors [{:code :invalid-path :message "That path is reserved"}]}

          (refused-key? storage sanitized-metadata options)
          {:success false
           :errors [{:code :forbidden :message "That path holds a file you may not replace"}]}

          :else
          (let [result (store! storage file-data (dissoc sanitized-metadata :owner)
                               (or (:max-size options) validation/default-max-file-size))]
            (index-upload! storage upload-index logger result (:owner metadata))
            (when logger
              (logging/info logger "Upload file completed"
                            {:event ::upload-file-completed
                             :key (validation/key-for-log (:key result))
                             :size (:size result)}))
            {:success true
             :data result})))

      (catch Exception e
        (if-let [{:keys [size max-size]} (when (= ::too-large (:type (ex-data e))) (ex-data e))]
          ;; The size when the copy stopped: past the limit, not the whole
          {:success false
           :errors (:errors (validation/validate-file-size size max-size))}
          (do (when logger
                (logging/error logger "Upload file error"
                               {:event ::upload-file-error
                                :error (.getName (class e))}))
              {:success false
               :errors [{:code :storage-error
                         :message "Storage operation failed"}]})))
      ;; Closed when refused before it was read, too
      (finally (some-> ^java.io.Closeable (:input-stream file-data) .close))))

  (upload-image [this image-bytes metadata options]
    (when logger
      (logging/info logger "Upload image started"
                    {:event ::upload-image-started
                     :options options}))

    (try
      (let [{:keys [create-thumbnail thumbnail-size]} options
            thumbnail-size (or thumbnail-size 200)

            ;; upload-file types it by the name's extension (BOU-1078)
            original-data {:bytes image-bytes}

            ;; Images only, within any configured types (BOU-1076). None left is a
            ;; refusal: validation reads an empty list as any type.
            image-types     (let [types (:allowed-types options)]
                              (vec (cond->> validation/image-mime-types (seq types) (filter (set types)))))
            original-result (if (seq image-types)
                              (upload-file this original-data metadata (assoc options :allowed-types image-types))
                              {:success false
                               :errors  [{:code    :invalid-content-type
                                          :message "The configuration allows no image type"}]})

            result (if (:success original-result)
                     {:success true
                      :original (:data original-result)}
                     original-result)]

        ;; Create and upload thumbnail if requested
        (if (and (:success result) create-thumbnail image-processor)
          (try
            (let [thumb-bytes (ports/create-thumbnail image-processor
                                                      image-bytes
                                                      thumbnail-size)
                  ;; A PNG, so named one: the extension decides its type (BOU-1078, BOU-1084)
                  thumb-filename (str "thumb-" (:filename metadata) ".png")
                  thumb-metadata (assoc metadata :filename thumb-filename)
                  thumb-data {:bytes thumb-bytes}
                  ;; Under the original's limits: as a PNG it can outgrow a JPEG (BOU-1076)
                  thumb-result (upload-file this thumb-data thumb-metadata
                                            (assoc (select-keys options [:may-replace? :max-size :allowed-extensions])
                                                   :allowed-types image-types))]

              (if (:success thumb-result)
                (do
                  (when logger
                    (logging/info logger "Thumbnail uploaded"
                                  {:event ::thumbnail-uploaded
                                   :original-key (validation/key-for-log (:key (:original result)))
                                   :thumbnail-key (validation/key-for-log (:key (:data thumb-result)))}))
                  (assoc result :thumbnail (:data thumb-result)))
                (do
                  (when logger
                    (logging/warn logger "Thumbnail upload failed"
                                  {:event ::thumbnail-upload-failed
                                   :errors (:errors thumb-result)}))
                  result)))

            (catch Exception e
              (when logger
                (logging/error logger "Thumbnail creation failed"
                               {:event ::thumbnail-creation-failed
                                :error (.getName (class e))}))
              result))

          result))

      (catch Exception e
        (when logger
          (logging/error logger "Upload image error"
                         {:event ::upload-image-error
                          :error (.getName (class e))}))
        {:success false
         :errors [{:code :storage-error
                   :message "Storage operation failed"}]})))

  (download-file [_ file-key]
    (when logger
      (logging/debug logger "Download file requested"
                     {:event ::download-file-requested
                      :key (validation/key-for-log file-key)}))

    (try
      (let [file-data (ports/retrieve-file storage file-key)]
        (when logger
          (if file-data
            (logging/debug logger "Download file completed"
                           {:event ::download-file-completed
                            :key (validation/key-for-log file-key)
                            :size (:size file-data)})
            (logging/debug logger "Download file not found"
                           {:event ::download-file-not-found
                            :key (validation/key-for-log file-key)})))
        file-data)

      (catch Exception e
        (when logger
          (logging/error logger "Download file error"
                         {:event ::download-file-error
                          :key (validation/key-for-log file-key)
                          :error (.getName (class e))}))
        nil)))

  (remove-file [_ file-key]
    (when logger
      (logging/info logger "Remove file requested"
                    {:event ::remove-file-requested
                     :key (validation/key-for-log file-key)}))

    (try
      (let [success (ports/delete-file storage file-key)]
        ;; A file already gone deletes as false; its record goes all the same.
        (when (and upload-index (or success (not (ports/file-exists? storage file-key))))
          (ports/remove-upload! upload-index file-key))
        (when logger
          (logging/info logger (if success
                                 "Remove file completed"
                                 "Remove file failed")
                        {:event (if success
                                  ::remove-file-completed
                                  ::remove-file-failed)
                         :key (validation/key-for-log file-key)}))
        success)

      (catch Exception e
        (when logger
          (logging/error logger "Remove file error"
                         {:event ::remove-file-error
                          :key (validation/key-for-log file-key)
                          :error (.getName (class e))}))
        false)))

  (get-file-url [_ file-key expiration-seconds]
    (try
      (let [url (ports/generate-signed-url storage file-key (or expiration-seconds 3600))]
        (when logger
          (logging/debug logger "File URL generated"
                         {:event ::file-url-generated
                          :key (validation/key-for-log file-key)
                          :expiration-seconds expiration-seconds
                          :url-type (if (and url (re-find #"X-Amz-|X-Goog-|signature=" url))
                                      :signed
                                      :public)}))
        url)

      (catch Exception e
        (when logger
          (logging/error logger "File URL generation error"
                         {:event ::file-url-generation-error
                          :key (validation/key-for-log file-key)
                          :error (.getName (class e))}))
        nil)))

  ports/ISignedFiles
  (signed-file [this file-key query-params]
    (when-let [v (signed-version storage file-key query-params)]
      ;; A URL serves the file it was signed for, not one written there since (BOU-991)
      (when-let [file (download-file this file-key)]
        (when (= v (:version file)) file)))))

;; The port's, so an app requires no shell namespace (BOU-1077). By `extend`:
;; inline, its methods would clash with this namespace's same-named ones.
(extend StorageService
  ports/IStorageService
  {:upload-file  upload-file
   :upload-image upload-image
   :download-file download-file
   :remove-file  remove-file
   :get-file-url get-file-url})

(defn open-stored
  "`file-key` on the adapter `storage` to send: {:input-stream :size
   :content-type :version}, streamed where it can, its bytes otherwise; nil
   when there is none or it cannot be opened. The caller closes the stream."
  [storage logger file-key]
  (try
    (if (satisfies? ports/IFileStreams storage)
      (ports/open-file storage file-key)
      (local/bytes->stream (ports/retrieve-file storage file-key)))
    (catch Exception e
      ;; The class, not the message: a file system's message names the path
      (let [data {:event ::open-file-error :key (validation/key-for-log file-key) :error (.getName (class e))}]
        (if logger (logging/error logger "Open file error" data) (log/error "Open file error" data)))
      nil)))

(defn open-download
  "`file-key` to send: {:input-stream :size :content-type :version}, streamed
   from an adapter that can, its bytes otherwise; nil when there is none. The
   caller closes the stream (BOU-1106)."
  [service file-key]
  (let [storage (:storage service)]
    (if (satisfies? ports/IFileStreams storage)
      (open-stored storage (:logger service) file-key)
      (local/bytes->stream (ports/download-file service file-key)))))

(extend StorageService
  ports/ISignedFileStreams
  {:open-signed-file
   (fn [service file-key query-params]
     (when-let [v (signed-version (:storage service) file-key query-params)]
       (when-let [file (open-download service file-key)]
         ;; As signed-file: only the version it was signed for (BOU-991)
         (if (= v (:version file))
           file
           (.close ^java.io.InputStream (:input-stream file))))))})

(defn file-at?
  "Whether the storage backend holds a file at `file-key`."
  [service file-key]
  (ports/file-exists? (:storage service) file-key))

(defn upload-at
  "The upload index's record of `file-key`, or nil when there is no index or no record."
  [service file-key]
  (some-> (:upload-index service) (ports/find-upload file-key)))

;; ============================================================================
;; Factory
;; ============================================================================

(defn create-storage-service
  "Create a storage service.

  Parameters:
  - storage: Implementation of IFileStorage
  - image-processor: Implementation of IImageProcessor (optional)
  - logger: Logger instance (optional)
  - upload-index: Implementation of IUploadIndex (optional); records every upload"
  [{:keys [storage image-processor logger upload-index]}]
  (when-not storage
    (throw (ex-info "storage adapter is required"
                    {:type :configuration-error
                     :provided {:storage storage}})))

  (when logger
    (logging/info logger "Storage service created"
                  {:event ::storage-service-created
                   :has-image-processor (boolean image-processor)}))

  (->StorageService storage image-processor logger upload-index))
