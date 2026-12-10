(ns wagoe.storage.core.validation
  "Pure functional file validation logic.

  This namespace contains no side effects - only pure functions for validating
  files based on size, type, extension, etc."
  (:require [wagoe.core.utils.text :as text]
            [clojure.string :as str]))

;; ============================================================================
;; Constants
;; ============================================================================

(def max-signed-seconds
  "The longest a signed URL may live, on every adapter: 7 days, as S3 and GCS
   allow (BOU-991)."
  (* 7 24 3600))

(def default-max-file-size
  "Default maximum file size in bytes (10 MB)."
  (* 10 1024 1024))

(def common-mime-types
  "Common MIME type mappings for file extensions."
  {"jpg"  "image/jpeg"
   "jpeg" "image/jpeg"
   "png"  "image/png"
   "gif"  "image/gif"
   "webp" "image/webp"
   "bmp"  "image/bmp"
   "tif"  "image/tiff"
   "tiff" "image/tiff"
   "svg"  "image/svg+xml"
   "pdf"  "application/pdf"
   "txt"  "text/plain"
   "csv"  "text/csv"
   "json" "application/json"
   "xml"  "application/xml"
   "zip"  "application/zip"
   "doc"  "application/msword"
   "docx" "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
   "xls"  "application/vnd.ms-excel"
   "xlsx" "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
   "ppt"  "application/vnd.ms-powerpoint"
   "pptx" "application/vnd.openxmlformats-officedocument.presentationml.presentation"
   "odt"  "application/vnd.oasis.opendocument.text"
   "ods"  "application/vnd.oasis.opendocument.spreadsheet"
   "odp"  "application/vnd.oasis.opendocument.presentation"
   "rtf"  "application/rtf"
   "md"   "text/markdown"
   "heic" "image/heic"
   "avif" "image/avif"
   "ico"  "image/x-icon"
   "mp3"  "audio/mpeg"
   "wav"  "audio/wav"
   "ogg"  "audio/ogg"
   "mp4"  "video/mp4"
   "webm" "video/webm"
   "mov"  "video/quicktime"
   "gz"   "application/gzip"})

(def inline-safe-types
  "What a download may show in the browser: none of these runs script on the
   app's origin, as an SVG or HTML file would (BOU-1079)."
  #{"image/png" "image/jpeg" "image/gif" "image/webp" "image/avif" "application/pdf"})

(def image-mime-types
  "Set of image MIME types."
  #{"image/jpeg"
    "image/png"
    "image/gif"
    "image/webp"
    "image/svg+xml"
    "image/bmp"
    "image/tiff"})

;; ============================================================================
;; Validation Result Helpers
;; ============================================================================

(defn validation-success
  "Create a successful validation result."
  ([]
   {:valid? true})
  ([data]
   {:valid? true
    :data   data}))

(defn validation-failure
  "Create a failed validation result with error details."
  ([error-message]
   {:valid? false
    :errors [{:message error-message}]})
  ([error-code error-message]
   {:valid? false
    :errors [{:code    error-code
              :message error-message}]})
  ([error-code error-message details]
   {:valid? false
    :errors [{:code    error-code
              :message error-message
              :details details}]}))

;; ============================================================================
;; File Extension Helpers
;; ============================================================================

(defn get-file-extension
  "Extract file extension from filename.

  Returns lowercase extension without the dot, or nil if no extension."
  [filename]
  (when filename
    (when-let [dot-index (str/last-index-of filename ".")]
      (-> filename
          (subs (inc dot-index))
          text/lower-case))))

(defn mime-type-from-extension
  "Get MIME type from file extension."
  [filename]
  (when-let [ext (get-file-extension filename)]
    (get common-mime-types ext)))

(defn key-for-log
  "`file-key` as a log line may show it. A key an adapter generated, a
   timestamp and a uuid or random hex, is kept; a named one keeps its directory
   and a known extension, as its name is the uploader's filename (BOU-1082)."
  [file-key]
  (when file-key
    (let [segs (str/split (str file-key) #"/")
          base (peek segs)]
      (if (re-matches #"\d+-[0-9a-f]{8}((-[0-9a-f]{4}){3}-[0-9a-f]{12}(-[0-9a-f]{16})?)?(\.\w+)?" base)
        file-key
        (let [ext (get-file-extension base)]
          (str/join "/" (conj (pop segs) (cond-> "*" (contains? common-mime-types ext) (str "." ext)))))))))

(defn content-type-of
  "The type a file named `filename` is validated, stored and served as: its
   extension's, or application/octet-stream. Never the client's word, which the
   local adapter ignores when it serves by extension (BOU-1078)."
  [filename]
  (or (mime-type-from-extension filename) "application/octet-stream"))

(defn extension-matches-mime-type?
  "Check if file extension matches the declared MIME type."
  [filename content-type]
  (when-let [expected-type (mime-type-from-extension filename)]
    (= expected-type content-type)))

;; ============================================================================
;; Size Validation
;; ============================================================================

(defn validate-file-size
  "Validate file size against maximum allowed size.

  Returns validation result map."
  [file-size max-size]
  (let [limit (or max-size default-max-file-size)]
    (if (<= file-size limit)
      (validation-success)
      (validation-failure
       :file-too-large
       (format "File size %d bytes exceeds maximum allowed size of %d bytes"
               file-size limit)
       {:file-size file-size
        :max-size  limit}))))

;; ============================================================================
;; Type Validation
;; ============================================================================

(defn validate-content-type
  "Validate content type against allowed types.

  Returns validation result map."
  [content-type allowed-types]
  (if (or (nil? allowed-types)
          (empty? allowed-types)
          (contains? (set allowed-types) content-type))
    (validation-success)
    (validation-failure
     :invalid-content-type
     (format "Content type '%s' is not allowed" content-type)
     {:content-type   content-type
      :allowed-types  allowed-types})))

(defn validate-extension
  "Validate file extension against allowed extensions.

  Returns validation result map."
  [filename allowed-extensions]
  (let [ext (get-file-extension filename)]
    (if (or (nil? allowed-extensions)
            (empty? allowed-extensions)
            (and ext (contains? (set allowed-extensions) ext)))
      (validation-success)
      (validation-failure
       :invalid-extension
       (format "File extension '%s' is not allowed" (or ext "none"))
       {:extension          ext
        :allowed-extensions allowed-extensions}))))

(defn- narrow
  "What `requested` asks for, within `configured`; nil for no list."
  [configured requested]
  (cond (empty? requested)  configured
        (empty? configured) requested
        :else               (filterv (set configured) requested)))

(defn tighten-limits
  "The limits an upload runs under: `configured`, narrowed by what the request
   asks. A request never loosens them (BOU-1076). Returns {:limits ...}, or
   {:error ...} when the request leaves no type or extension to accept."
  [configured requested]
  (let [cap   (or (:max-size configured) default-max-file-size)
        types (narrow (:allowed-types configured) (:allowed-types requested))
        exts  (narrow (:allowed-extensions configured) (:allowed-extensions requested))]
    (if (or (and (seq (:allowed-types requested)) (empty? types))
            (and (seq (:allowed-extensions requested)) (empty? exts)))
      {:error "The upload asks for types or extensions the configuration does not allow"}
      {:limits {:max-size           (min cap (or (:max-size requested) cap))
                :allowed-types      types
                :allowed-extensions exts}})))

;; ============================================================================
;; Image Validation
;; ============================================================================

(defn is-image-mime-type?
  "Check if content type is an image MIME type."
  [content-type]
  (contains? image-mime-types content-type))

(defn validate-image-type
  "Validate that the file is an image based on MIME type.

  Returns validation result map."
  [content-type]
  (if (is-image-mime-type? content-type)
    (validation-success)
    (validation-failure
     :not-an-image
     (format "Content type '%s' is not a valid image type" content-type)
     {:content-type content-type})))

;; ============================================================================
;; Composite Validation
;; ============================================================================

(defn validate-file
  "Perform comprehensive file validation.

  Parameters:
  - file-data: Map with :bytes, :content-type, :size
  - file-metadata: Map with :filename
  - options: Map with :max-size, :allowed-types, :allowed-extensions

  Returns validation result map with all errors if any."
  [{:keys [bytes content-type size] :as _file-data}
   {:keys [filename] :as _file-metadata}
   {:keys [max-size allowed-types allowed-extensions] :as _options}]
  (let [file-size (or size (alength bytes))
        validations [(validate-file-size file-size max-size)
                     (validate-content-type content-type allowed-types)
                     (validate-extension filename allowed-extensions)]
        errors      (mapcat :errors (filter (comp not :valid?) validations))]
    (if (empty? errors)
      (validation-success {:filename     filename
                           :content-type content-type
                           :size         file-size})
      {:valid? false
       :errors errors})))

(defn validate-image-file
  "Validate a file as an image with additional image-specific checks.

  Returns validation result map."
  [file-data file-metadata options]
  (let [base-validation (validate-file file-data file-metadata options)
        image-validation (validate-image-type (:content-type file-data))]
    (if (:valid? base-validation)
      image-validation
      (if (:valid? image-validation)
        base-validation
        {:valid? false
         :errors (concat (:errors base-validation)
                         (:errors image-validation))}))))

;; ============================================================================
;; Sanitization
;; ============================================================================

(defn normalize-path
  "`path` as `/`-joined segments without `.`, `..` or empty ones, or nil when
   none remain. Per segment, so `products/42` keeps its directory (BOU-639)."
  [path]
  (when path
    (some->> (str/split path #"[/\\]+")
             (remove #{"" "." ".."})
             seq
             (str/join "/"))))

(defn sanitize-filename
  "Sanitize filename to remove potentially dangerous characters.

  - Removes path separators
  - Removes special characters
  - Limits length
  - Preserves extension"
  [filename]
  (when filename
    (let [max-length 255
          ;; Remove path separators and dangerous characters
          ;; Idempotent: the local adapter sanitizes a named key again, and a
          ;; second pass that changed the extension changed the served type (BOU-1078)
          safe-name (-> filename
                        (str/replace #"[/\\]" "")      ; Remove path separators
                        (str/replace #"[^\w.]" "")     ; Keep only word chars and dots
                        (str/replace #"\.{2,}" ".")    ; No ".." left
                        (str/replace #"^\." "")        ; Nor a hidden name
                        (str/trim))
          ;; Limit length while preserving extension
          ext (get-file-extension safe-name)
          base (if ext
                 (subs safe-name 0 (- (count safe-name) (count ext) 1))
                 safe-name)
          max-base-length (if ext
                            (- max-length (count ext) 1)
                            max-length)
          ;; A cut just after a dot would leave ".." before the extension
          truncated-base (if (> (count base) max-base-length)
                           (str/replace (subs base 0 max-base-length) #"\.+$" "")
                           base)]
      (if ext
        (str truncated-base "." ext)
        truncated-base))))

(defn generate-unique-filename*
  "Generate a unique filename using explicit shell-supplied components.

  Preserves the original extension."
  [original-filename unique-suffix]
  (let [ext (get-file-extension original-filename)
        base unique-suffix]
    (if ext
      (str base "." ext)
      base)))

(def max-listed-files
  "The most files one `list-files` page holds: S3's own limit."
  1000)

(defn listed-page-size
  "The page size `limit` asks for, from 1 to `max-listed-files`."
  [limit]
  (-> (or limit max-listed-files) long (max 1) (min max-listed-files)))
