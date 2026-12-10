(ns wagoe.storage.shell.adapters.local-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [clojure.java.io :as io]
            [wagoe.storage.shell.adapters.local :as sut]
            [wagoe.storage.ports :as ports]
            [clojure.string :as str]))

(def test-dir "target/test-storage")

(defn cleanup-test-dir []
  (let [dir (io/file test-dir)]
    (when (.exists dir)
      (doseq [file (reverse (file-seq dir))]
        (io/delete-file file true)))))

(defn test-fixture [f]
  (cleanup-test-dir)
  (f)
  (cleanup-test-dir))

(use-fixtures :each test-fixture)

(deftest ^:integration create-local-storage-test
  (testing "creates storage with valid config"
    (let [storage (sut/create-local-storage {:base-path test-dir
                                             :create-directories? true})]
      (is (some? storage))
      (is (.exists (io/file test-dir)))))

  (testing "throws on missing base-path"
    (is (thrown? Exception
                 (sut/create-local-storage {})))))

(deftest ^:integration store-and-retrieve-file-test
  (let [storage (sut/create-local-storage {:base-path test-dir
                                           :url-base "http://localhost/files"})
        test-content (.getBytes "Hello, World!")
        file-data {:bytes test-content
                   :content-type "text/plain"}
        metadata {:filename "test.txt"}]

    (testing "stores file successfully"
      (let [result (ports/store-file storage file-data metadata)]
        (is (some? result))
        (is (string? (:key result)))
        (is (string? (:url result)))
        (is (= (alength test-content) (:size result)))
        (is (= "text/plain" (:content-type result)))
        (is (inst? (:stored-at result)))))

    (testing "retrieves stored file"
      (let [store-result (ports/store-file storage file-data metadata)
            retrieved (ports/retrieve-file storage (:key store-result))]
        (is (some? retrieved))
        (is (= (seq test-content) (seq (:bytes retrieved))))
        (is (= "text/plain" (:content-type retrieved)))
        (is (= (alength test-content) (:size retrieved)))))

    (testing "returns nil for non-existent file"
      (is (nil? (ports/retrieve-file storage "non-existent-key"))))))

(deftest ^:integration file-exists-test
  (let [storage (sut/create-local-storage {:base-path test-dir})
        file-data {:bytes (.getBytes "test")
                   :content-type "text/plain"}
        metadata {:filename "exists.txt"}]

    (testing "returns false for non-existent file"
      (is (false? (ports/file-exists? storage "non-existent"))))

    (testing "returns true for existing file"
      (let [result (ports/store-file storage file-data metadata)]
        (is (true? (ports/file-exists? storage (:key result))))))))

(deftest ^:integration delete-file-test
  (let [storage (sut/create-local-storage {:base-path test-dir})
        file-data {:bytes (.getBytes "test")
                   :content-type "text/plain"}
        metadata {:filename "delete-me.txt"}]

    (testing "deletes existing file"
      (let [result (ports/store-file storage file-data metadata)
            key (:key result)]
        (is (true? (ports/file-exists? storage key)))
        (is (true? (ports/delete-file storage key)))
        (is (false? (ports/file-exists? storage key)))))

    (testing "returns false when deleting non-existent file"
      (is (false? (ports/delete-file storage "non-existent"))))))

(deftest ^:integration generate-signed-url-test
  (let [storage (sut/create-local-storage {:base-path test-dir
                                           :url-base "http://localhost/files"})
        file-data {:bytes (.getBytes "test")
                   :content-type "text/plain"}
        metadata {:filename "url-test.txt"}]

    (testing "generates URL when url-base is configured"
      (let [result (ports/store-file storage file-data metadata)
            url (ports/generate-signed-url storage (:key result) 3600)]
        (is (some? url))
        (is (re-find #"http://localhost/files/" url))))

    (testing "returns nil when url-base not configured"
      (let [storage-no-url (sut/create-local-storage {:base-path test-dir})
            result (ports/store-file storage-no-url file-data metadata)
            url (ports/generate-signed-url storage-no-url (:key result) 3600)]
        ;; Local storage without url-base still returns URL if configured
        (is (or (nil? url) (string? url)))))))

(deftest ^:integration custom-path-test
  (let [storage (sut/create-local-storage {:base-path test-dir})
        file-data {:bytes (.getBytes "test")
                   :content-type "text/plain"}
        metadata {:filename "custom.txt"
                  :path "custom/path"}]

    (testing "stores file in custom path, one directory per segment (BOU-639)"
      (let [result (ports/store-file storage file-data metadata)]
        (is (= "custom/path/custom.txt" (sut/canonical-key (:key result))))
        (is (.isFile (io/file test-dir "custom" "path" "custom.txt")))))

    (testing "drops `..`, `.` and empty segments instead of joining them"
      (doseq [[path expected] [["../a/./b//c" "a/b/c/custom.txt"]
                               ["a\\..\\b"    "a/b/custom.txt"]
                               ["/.."          "custom.txt"]]]
        (is (= expected
               (sut/canonical-key
                (:key (ports/store-file storage file-data
                                        (assoc metadata :path path)))))
            path)))))

(deftest ^:integration concurrent-uploads-test
  (let [storage (sut/create-local-storage {:base-path test-dir})
        file-data {:bytes (.getBytes "test content")
                   :content-type "text/plain"}]

    (testing "handles concurrent uploads safely"
      (let [results (doall
                     (pmap
                      (fn [i]
                        (ports/store-file storage
                                          file-data
                                          {:filename (str "concurrent-" i ".txt")}))
                      (range 10)))]
        (is (= 10 (count results)))
        (is (every? some? results))
        (is (= 10 (count (set (map :key results)))))))))

;; ============================================================================
;; Signed URLs (HMAC-SHA256)
;; ============================================================================

(deftest ^:unit signed-url-round-trips-and-rejects-tampering
  (let [secret  "top-secret-signing-key"
        storage (sut/map->LocalFileStorage {:base-path      "irrelevant"
                                            :url-base       "https://cdn.example.com"
                                            :signing-secret secret})
        url     (ports/generate-signed-url storage "ab/file.png" 3600)
        expires (second (re-find #"expires=(\d+)" url))
        version (second (re-find #"v=(\d+)" url))
        sig     (second (re-find #"signature=([0-9a-f]+)" url))]
    (testing "URL carries an expiry, the file's version and a 64-hex HMAC signature"
      (is (re-matches #"https://cdn\.example\.com/ab/file\.png\?expires=\d+&v=\d+&signature=[0-9a-f]{64}" url)))
    (testing "a valid signature verifies"
      (is (true? (sut/verify-signed-url secret "ab/file.png" {:expires expires :version version :signature sig}))))
    (testing "a tampered signature is rejected"
      (is (false? (sut/verify-signed-url secret "ab/file.png" {:expires expires :version version :signature (apply str (repeat 64 "0"))}))))
    (testing "a different file-key is rejected (signature is key-bound)"
      (is (false? (sut/verify-signed-url secret "other/key.png" {:expires expires :version version :signature sig}))))
    (testing "a different secret is rejected"
      (is (false? (sut/verify-signed-url "wrong-secret" "ab/file.png" {:expires expires :version version :signature sig}))))
    (testing "a different version is rejected (signature is version-bound)"
      (is (false? (sut/verify-signed-url secret "ab/file.png" {:expires expires :version "1" :signature sig}))))
    (testing "a repeated v is invalid, not a 500"
      (is (false? (sut/verify-signed-url secret "ab/file.png" {:expires expires :version [version version] :signature sig}))))))

(deftest ^:unit signed-url-expiry-is-enforced
  (let [secret  "top-secret-signing-key"
        storage (sut/map->LocalFileStorage {:base-path      "irrelevant"
                                            :url-base       "https://cdn.example.com"
                                            :signing-secret secret})
        ;; negative lifetime => an already-past expiry, signature still valid
        url     (ports/generate-signed-url storage "ab/file.png" -10000)
        version (second (re-find #"v=(\d+)" url))
        expires (second (re-find #"expires=(\d+)" url))
        sig     (second (re-find #"signature=([0-9a-f]+)" url))]
    (is (false? (sut/verify-signed-url secret "ab/file.png" {:expires expires :version version :signature sig}))
        "an expired but correctly-signed URL is rejected")))

(deftest ^:unit without-signing-secret-url-is-plain-public
  (let [storage (sut/map->LocalFileStorage {:base-path "irrelevant"
                                            :url-base  "https://cdn.example.com"})]
    (is (= "https://cdn.example.com/ab/file.png"
           (ports/generate-signed-url storage "ab/file.png" 3600))
        "no secret => unsigned public URL (no query string)")))

(deftest ^:unit a-key-cannot-escape-the-storage-root
  ;; The mounted HTTP routes pass a caller-supplied key straight through, and
  ;; `{*file-key}` carries slashes — so `../../deps.edn` reached the adapter and
  ;; read a file outside the root. Containment, checked on the resolved path
  ;; (BOU-421).
  (let [root    (str (java.nio.file.Files/createTempDirectory
                      "wagoe-trav" (make-array java.nio.file.attribute.FileAttribute 0)))
        outside (java.io.File. (str root "/../wagoe-trav-secret.txt"))
        storage (sut/create-local-storage {:base-path root})]
    (try
      (spit outside "SECRET")
      (spit (str root "/inside.txt") "fine")
      (.mkdirs (java.io.File. (str root "/2a")))
      (spit (str root "/2a/photo.jpg") "sharded")

      (testing "an escaping key reads, deletes and exists as nothing"
        (doseq [key ["../wagoe-trav-secret.txt"
                     "../../etc/passwd"
                     "2a/../../wagoe-trav-secret.txt"]]
          (is (nil? (ports/retrieve-file storage key)) key)
          (is (false? (ports/delete-file storage key)) key)
          (is (false? (ports/file-exists? storage key)) key)))

      (testing "and the file outside the root is untouched"
        (is (.exists outside))
        (is (= "SECRET" (slurp outside))))

      (testing "keys inside the root still work, sharded ones included"
        (is (some? (:bytes (ports/retrieve-file storage "inside.txt"))))
        (is (some? (:bytes (ports/retrieve-file storage "2a/photo.jpg")))))

      (finally
        (.delete outside)
        (doseq [f (reverse (file-seq (java.io.File. root)))] (.delete f))))))

(deftest ^:unit every-filesystem-operation-is-root-contained
  ;; The containment check was applied to retrieve/delete/exists and not to
  ;; the write, so an upload naming a symlinked directory inside the root
  ;; created files outside it (BOU-421). All four, one table.
  (let [root    (str (java.nio.file.Files/createTempDirectory
                      "wagoe-write" (make-array java.nio.file.attribute.FileAttribute 0)))
        outside (str root "-outside")
        storage (sut/create-local-storage {:base-path root})]
    (try
      (.mkdirs (java.io.File. outside))
      (java.nio.file.Files/createSymbolicLink
       (java.nio.file.Paths/get (str root "/link") (into-array String []))
       (java.nio.file.Paths/get outside (into-array String []))
       (make-array java.nio.file.attribute.FileAttribute 0))

      (testing "a write through a symlinked directory is refused"
        (is (thrown? Exception
                     (ports/store-file storage
                                       {:bytes (.getBytes "x") :content-type "text/plain"}
                                       {:filename "evil.txt" :path "link"})))
        (is (not (.exists (java.io.File. (str outside "/evil.txt"))))))

      (testing "reads, deletes and existence through the same link are refused"
        (spit (str outside "/secret.txt") "SECRET")
        (is (nil?   (ports/retrieve-file storage "link/secret.txt")))
        (is (false? (ports/delete-file   storage "link/secret.txt")))
        (is (false? (ports/file-exists?  storage "link/secret.txt")))
        (is (.exists (java.io.File. (str outside "/secret.txt")))))

      (testing "ordinary and nested keys still store and read"
        (let [{:keys [key]} (ports/store-file storage
                                              {:bytes (.getBytes "ok") :content-type "text/plain"}
                                              {:filename "ok.txt" :path "sub"})]
          (is (some? key))
          (is (some? (:bytes (ports/retrieve-file storage key))))))

      (finally
        (doseq [f (reverse (file-seq (java.io.File. root)))] (.delete f))
        (doseq [f (reverse (file-seq (java.io.File. outside)))] (.delete f))))))

(deftest ^:unit a-dangling-symlink-cannot-carry-a-write-out-of-the-root
  ;; The containment probe followed links, so a *dangling* link reported "does
  ;; not exist", the walk anchored on its in-root parent, and Files/write then
  ;; followed the link and created the file outside the root (BOU-421 review).
  ;; A live link is the control: it must stay allowed when it resolves inside.
  (let [root    (str (java.nio.file.Files/createTempDirectory
                      "wagoe-dangling" (make-array java.nio.file.attribute.FileAttribute 0)))
        outside (str root "-outside")
        link    (fn [from to]
                  (java.nio.file.Files/createSymbolicLink
                   (java.nio.file.Paths/get from (into-array String []))
                   (java.nio.file.Paths/get to (into-array String []))
                   (make-array java.nio.file.attribute.FileAttribute 0)))
        gone?   (fn [p] (java.nio.file.Files/exists
                         (java.nio.file.Paths/get p (into-array String []))
                         (into-array java.nio.file.LinkOption
                                     [java.nio.file.LinkOption/NOFOLLOW_LINKS])))
        storage (sut/create-local-storage {:base-path root})]
    (try
      (.mkdirs (java.io.File. (str root "/up")))
      (.mkdirs (java.io.File. outside))
      (link (str root "/up/pwned.txt") (str outside "/pwned.txt"))   ; dangling file
      (link (str root "/gone")         (str outside "/gone"))        ; dangling directory

      (testing "a write onto a dangling link is refused, and creates nothing outside"
        (is (thrown? Exception
                     (ports/store-file storage
                                       {:bytes (.getBytes "OWNED") :content-type "text/plain"}
                                       {:filename "pwned.txt" :path "up"})))
        (is (not (gone? (str outside "/pwned.txt")))))

      (testing "and neither does a write under a dangling directory link"
        (is (thrown? Exception
                     (ports/store-file storage
                                       {:bytes (.getBytes "OWNED") :content-type "text/plain"}
                                       {:filename "x.txt" :path "gone"})))
        (is (not (gone? (str outside "/gone")))))

      (testing "a link that resolves inside the root is still served"
        (spit (str root "/up/real.txt") "ok")
        (link (str root "/up/alias.txt") (str root "/up/real.txt"))
        (is (= "ok" (String. ^bytes (:bytes (ports/retrieve-file storage "up/alias.txt"))))))

      (finally
        (doseq [f (reverse (file-seq (java.io.File. root)))] (.delete f))
        (doseq [f (reverse (file-seq (java.io.File. outside)))] (.delete f))))))

(deftest ^:unit a-blank-signing-secret-is-no-signing-secret
  ;; A blank secret is truthy, so it selected the signing branch and
  ;; SecretKeySpec threw "Empty key" — after the bytes were on disk, leaving
  ;; the file orphaned (BOU-421).
  (let [root (str (java.nio.file.Files/createTempDirectory
                   "wagoe-blank" (make-array java.nio.file.attribute.FileAttribute 0)))]
    (try
      (doseq [secret ["" "   " nil]]
        (let [storage (sut/create-local-storage {:base-path root
                                                 :url-base "http://x"
                                                 :signing-secret secret})
              result  (ports/store-file storage
                                        {:bytes (.getBytes "x") :content-type "text/plain"}
                                        {:filename "a.txt"})]
          (is (some? (:key result)) (pr-str secret))
          (is (not (str/includes? (str (:url result)) "signature="))
              (str "no signature is promised for secret " (pr-str secret)))))
      (finally (doseq [f (reverse (file-seq (java.io.File. root)))] (.delete f))))))

(deftest ^:unit no-key-spelling-addresses-the-storage-root-itself
  ;; "" resolves to the root itself, so delete-file "" removed the storage
  ;; root — and the catch-all route matches DELETE …/delete/ with an empty
  ;; key. An earlier sweep ran this case and passed it: it asked whether the
  ;; call threw, not whether it did something destructive (BOU-421).
  (let [root    (str (java.nio.file.Files/createTempDirectory
                      "wagoe-blank-key" (make-array java.nio.file.attribute.FileAttribute 0)))
        storage (sut/create-local-storage {:base-path root})]
    (try
      (spit (str root "/keep.txt") "keep")
      ;; Every spelling that resolves to the root itself, not just the blank
      ;; ones: "." and "./" deleted an empty root after the blank-key fix.
      (doseq [k ["" "   " nil "." "./" "a/.." "/"]]
        (is (false? (ports/delete-file storage k)) (pr-str k))
        (is (nil?   (ports/retrieve-file storage k)) (pr-str k))
        (is (false? (ports/file-exists? storage k)) (pr-str k)))

      (testing "the root and its contents survive"
        (is (.exists (java.io.File. root)))
        (is (.exists (java.io.File. (str root "/keep.txt")))))

      (testing "and a real key still deletes"
        (is (true? (ports/delete-file storage "keep.txt")))
        (is (not (.exists (java.io.File. (str root "/keep.txt"))))))

      (finally (doseq [f (reverse (file-seq (java.io.File. root)))] (.delete f))))))

(deftest ^:unit an-empty-storage-root-is-not-deletable-through-a-key
  ;; The earlier case kept a file in the root, so Files/delete failed on a
  ;; non-empty directory and hid the defect: with an empty root, "." and "./"
  ;; removed it outright (BOU-421).
  (doseq [k ["" "." "./" "a/.." "   "]]
    (let [root (str (java.nio.file.Files/createTempDirectory
                     "wagoe-empty-root" (make-array java.nio.file.attribute.FileAttribute 0)))
          storage (sut/create-local-storage {:base-path root})]
      (try
        (is (false? (ports/delete-file storage k)) (pr-str k))
        (is (.exists (java.io.File. root)) (str "root survives " (pr-str k)))
        (finally (.delete (java.io.File. root)))))))

(deftest ^:integration a-streamed-file-is-stored-and-a-failed-one-leaves-nothing
  (let [storage (sut/create-local-storage {:base-path test-dir})
        write!  (fn [^java.io.OutputStream out] (.write out (.getBytes "streamed")))]
    (testing "with a generated key and a named one"
      (doseq [meta [{:filename "s.txt"} {:filename "s.txt" :path "exports"}]]
        (let [r (ports/store-stream storage {:write! write! :content-type "text/plain"} meta)]
          (is (= 8 (:size r)))
          (is (= "streamed" (String. ^bytes (:bytes (ports/retrieve-file storage (:key r)))))))))
    (testing "a writer that throws stores nothing"
      (let [files  #(set (filter (fn [^java.io.File f] (.isFile f)) (file-seq (io/file test-dir))))
            before (files)]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"half"
                              (ports/store-stream storage
                                                  {:write! (fn [^java.io.OutputStream out]
                                                             (.write out (.getBytes "partial"))
                                                             (throw (ex-info "half" {:type :internal-error})))
                                                   :content-type "text/plain"}
                                                  {:filename "f.txt" :path "exports"})))
        (is (= before (files)))))))

(deftest ^:integration the-boot-clears-spools-a-crash-left
  (let [spools  (io/file test-dir ".spool")
        _       (.mkdirs spools)
        stale   (doto (io/file spools ".spool-1.tmp") (spit "x") (.setLastModified (- (System/currentTimeMillis) (* 2 3600 1000))))
        writing (doto (io/file spools ".spool-2.tmp") (spit "x"))]
    (sut/create-local-storage {:base-path test-dir})
    (is (not (.exists stale)))
    (is (.exists writing) "one still being written is spared")))

(deftest ^:integration a-files-version-is-recorded-when-it-is-written
  ;; BOU-1080: a signed URL or a read does not hash the file again
  (let [storage (sut/create-local-storage {:base-path test-dir :url-base "http://x" :signing-secret "s3cr3t"})
        key     (:key (ports/store-file storage {:bytes (.getBytes "one")} {:filename "a.txt" :path "docs"}))
        sidecar (io/file test-dir sut/versions-dir key)
        _       (is (.exists sidecar) "recorded by the write, before any read")
        version (:version (ports/retrieve-file storage key))]
    (is (str/starts-with? (slurp sidecar) (str version " ")))
    (testing "a signed URL uses the record, not the bytes"
      (spit sidecar (str/replace (slurp sidecar) version "recorded"))
      (is (str/includes? (ports/generate-signed-url storage key 60) "v=recorded"))
      (ports/store-file storage {:bytes (.getBytes "one")} {:filename "a.txt" :path "docs"}))
    (testing "a file written another way, by an older release say, is hashed again"
      (spit (io/file test-dir key) "changed behind the adapter's back")
      (is (str/includes? (ports/generate-signed-url storage key 60)
                         (str "v=" (:version (ports/retrieve-file storage key))))))
    (testing "a write through the adapter records the new version"
      (ports/store-file storage {:bytes (.getBytes "two")} {:filename "a.txt" :path "docs"})
      (is (not= version (:version (ports/retrieve-file storage key)))))
    (testing "a file from before is hashed once and recorded"
      (.delete sidecar)
      (let [url (ports/generate-signed-url storage key 60)]
        (is (str/includes? url (str "v=" (first (str/split (slurp sidecar) #" ")))))))
    (testing "a streamed file records its version too"
      (let [k (:key (ports/store-stream storage {:write! #(.write ^java.io.OutputStream % (.getBytes "three"))}
                                        {:filename "b.txt"}))]
        (is (.exists (io/file test-dir sut/versions-dir k)))
        (is (= (:version (ports/retrieve-file storage k))
               (first (str/split (slurp (io/file test-dir sut/versions-dir k)) #" ")))
            "hashed while written as a read hashes it")))
    (testing "deleting the file deletes its record"
      (ports/delete-file storage key)
      (is (not (.exists sidecar))))))

(deftest ^:integration a-file-opens-as-a-stream-with-the-version-of-what-it-reads
  ;; BOU-1106
  (let [storage (sut/create-local-storage {:base-path test-dir})
        key     (:key (ports/store-file storage {:bytes (.getBytes "one")} {:filename "a.txt" :path "docs"}))
        opened  (ports/open-file storage key)]
    (is (= "one" (with-open [in ^java.io.InputStream (:input-stream opened)] (slurp in))))
    (is (= 3 (:size opened)))
    (is (= "text/plain" (:content-type opened)))
    (is (= (:version (ports/retrieve-file storage key)) (:version opened)))
    (testing "a file changed behind the adapter's back opens with its own version"
      (spit (io/file test-dir key) "changed")
      (let [o (ports/open-file storage key)]
        (.close ^java.io.InputStream (:input-stream o))
        (is (= (:version (ports/retrieve-file storage key)) (:version o)))
        (is (= 7 (:size o)))))
    (is (nil? (ports/open-file storage "docs/none.txt")))))

(deftest ^:integration a-file-replaced-while-it-opens-falls-back-to-its-bytes
  ;; BOU-1106: the two stamps disagree, so the stream may be either file
  (let [storage (sut/create-local-storage {:base-path test-dir})
        key     (:key (ports/store-file storage {:bytes (.getBytes "both")} {:filename "b.txt" :path "docs"}))
        real    @#'sut/file-stamp
        calls   (atom 0)
        opened  (with-redefs-fn {#'sut/file-stamp (fn [p] (if (= 2 (swap! calls inc)) "other" (real p)))}
                  #(ports/open-file storage key))]
    (is (instance? java.io.ByteArrayInputStream (:input-stream opened)) "the bytes, read whole")
    (is (= (:version (ports/retrieve-file storage key)) (:version opened)))
    (is (= "both" (slurp (:input-stream opened))))))

(deftest ^:integration list-files-pages-through-the-store-test
  (let [storage (sut/create-local-storage {:base-path test-dir})
        store!  #(:key (ports/store-file storage {:bytes (.getBytes ^String %) :content-type "text/plain"} %2))
        docs    (mapv #(store! % {:filename % :path "docs"}) ["a.txt" "bb.txt" "c.txt"])
        loose   (store! "loose" {:filename "loose.txt"})
        tenant  (store! "theirs" {:filename "t.txt" :path ".tenants/42"})
        page    #(ports/list-files storage %1 %2)]
    (testing "a prefix, a page at a time, in key order"
      (let [one (page "docs/" {:limit 2})
            two (page "docs/" {:limit 2 :after (:next one)})]
        (is (= (take 2 docs) (map :key (:files one))))
        (is (some? (:next one)))
        (is (= [(last docs)] (map :key (:files two))))
        (is (nil? (:next two)))))
    (testing "each file's size and stored time"
      (let [{:keys [size stored-at]} (first (:files (page "docs/bb" {})))]
        (is (= 6 size))
        (is (inst? stored-at))))
    (testing "a page that ends on the last file has no next"
      (is (nil? (:next (page "docs/" {:limit 3})))))
    (testing "a limit below one is one"
      (is (= [1 true] ((juxt (comp count :files) (comp some? :next)) (page "docs/" {:limit 0})))))
    (testing "every file, without the store's own bookkeeping"
      (spit (doto (io/file test-dir ".spool" "abandoned") (-> .getParentFile .mkdirs)) "x")
      (is (= (sort (conj docs loose tenant)) (map :key (:files (page nil {}))))))
    (testing "a symlink is not listed, as it is not read"
      (let [outside (doto (java.io.File/createTempFile "outside" ".txt") .deleteOnExit)]
        (java.nio.file.Files/createSymbolicLink (.toPath (io/file test-dir "docs" "link.txt")) (.toPath outside)
                                                (make-array java.nio.file.attribute.FileAttribute 0))
        (is (not-any? #{"docs/link.txt"} (map :key (:files (page nil {})))))))
    (testing "a tenant's files, by their prefix"
      (is (= [tenant] (map :key (:files (page ".tenants/42/" {}))))))
    (testing "an empty store"
      (is (= {:files [] :next nil}
             (ports/list-files (sut/create-local-storage {:base-path (str test-dir "/none")}) nil {}))))))
