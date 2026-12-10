(ns wagoe.storage.shell.adapters.gcs-test
  "GCS adapter exercised against the in-memory LocalStorageHelper fake (no
   network / real project needed). Signing is not covered — LocalStorageHelper
   does not implement signUrl."
  (:require [clojure.test :refer [deftest is testing]]
            [wagoe.storage.shell.adapters.gcs :as sut]
            [wagoe.storage.ports :as ports])
  (:import [com.google.api.gax.paging Page]
           [com.google.cloud.storage BlobInfo Storage Storage$BlobListOption Storage$BlobTargetOption]
           [com.google.cloud.storage.contrib.nio.testing LocalStorageHelper]))

(defn- fake-storage []
  (.getService (LocalStorageHelper/getOptions)))

(defn- adapter [& {:keys [public-read?] :or {public-read? true}}]
  (sut/map->GCSFileStorage {:bucket       "test-bucket"
                            :prefix       nil
                            :public-read? public-read?
                            :storage      (fake-storage)
                            :logger       nil}))

(deftest ^:integration gcs-store-retrieve-delete-roundtrip
  (let [a   (adapter)
        res (ports/store-file a {:bytes (.getBytes "hello gcs") :content-type "text/plain"}
                              {:filename "greeting.txt"})
        k   (:key res)]
    (testing "store returns the port's result shape"
      (is (string? k))
      (is (= 9 (:size res)))
      (is (= "text/plain" (:content-type res)))
      (is (inst? (:stored-at res))))
    (testing "public URL points at the bucket"
      (is (= (str "https://storage.googleapis.com/test-bucket/" k) (:url res))))
    (testing "exists + retrieve"
      (is (true? (ports/file-exists? a k)))
      (is (= "hello gcs" (String. (:bytes (ports/retrieve-file a k))))))
    (testing "delete removes it"
      (is (true? (ports/delete-file a k)))
      (is (false? (ports/file-exists? a k)))
      (is (nil? (ports/retrieve-file a k))))))

(deftest ^:integration gcs-private-bucket-has-no-public-url
  (let [a   (adapter :public-read? false)
        res (ports/store-file a {:bytes (.getBytes "x") :content-type "text/plain"}
                              {:filename "p.txt"})]
    (is (nil? (:url res)) "private objects expose no direct public URL")))

(deftest ^:integration gcs-stores-a-streamed-file
  (let [a   (adapter)
        res (ports/store-stream a {:write!       (fn [^java.io.OutputStream out] (.write out (.getBytes "streamed")))
                                   :content-type "application/zip"}
                                {:filename "e.zip" :path "data-exports"})]
    (is (= 8 (:size res)))
    (is (= "streamed" (String. ^bytes (:bytes (ports/retrieve-file a (:key res))))))))

(deftest ^:integration gcs-list-files-lists-a-prefix
  ;; LocalStorageHelper pages in hash order and sets no create time, so paging
  ;; is checked below against a stub, and stored-at is left out here.
  (let [a      (assoc (adapter) :prefix "app")
        store! #(:key (ports/store-file a {:bytes (.getBytes ^String %) :content-type "text/plain"} %2))
        names  ["a.txt" "bb.txt" "c.txt"]
        sizes  (zipmap (mapv #(store! % {:filename % :path "docs"}) names) (map count names))
        mine   (store! "mine" {:filename "mine.txt"})
        {:keys [files next]} (ports/list-files a "docs/" {})]
    (testing "each file under the prefix with its size"
      (is (= sizes (zipmap (map :key files) (map :size files))))
      (is (nil? next)))
    (testing "no prefix lists under the store's own"
      (is (= [mine] (map :key (:files (ports/list-files a nil {}))))))))

(deftest ^:unit gcs-list-files-passes-the-page-token-through
  (let [asked (atom nil)
        fake  (fake-storage)
        blob  (.create ^Storage fake (.build (BlobInfo/newBuilder "b" "app/x.txt")) (.getBytes "abc")
                       (make-array Storage$BlobTargetOption 0))
        store (reify Storage
                (^Page list [_ ^String _bucket ^"[Lcom.google.cloud.storage.Storage$BlobListOption;" opts]
                  (reset! asked (vec opts))
                  (reify Page
                    (getValues [_] [blob])
                    (getNextPageToken [_] "token-2"))))
        a     (sut/map->GCSFileStorage {:bucket "b" :prefix "app" :storage store})]
    (is (= [["app/x.txt"] "token-2"]
           ((juxt #(map :key (:files %)) :next) (ports/list-files a nil {:limit 5 :after "token-1"}))))
    (is (= #{(Storage$BlobListOption/pageSize 5) (Storage$BlobListOption/prefix "app/")
             (Storage$BlobListOption/pageToken "token-1")}
           (set @asked)))
    (testing "the first page, a store prefix with its slash, no limit"
      (ports/list-files (assoc a :prefix "app/") nil {})
      (is (= #{(Storage$BlobListOption/pageSize 1000) (Storage$BlobListOption/prefix "app/")}
             (set @asked))))))
