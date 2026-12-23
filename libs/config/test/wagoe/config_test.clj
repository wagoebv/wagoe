(ns wagoe.config-test
  "Config accessors, tested against the library's own classpath.

   These lived in the application's test suite, where they passed because the
   whole monorepo was loaded. The point of BOU-306 is that published libraries
   read configuration through this namespace, so it has to work with nothing
   but its own dependencies."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [wagoe.config :as sut]
            [wagoe.config.secrets :as secrets]))

(deftest ^:unit the-active-adapter-decides-the-db-spec
  (testing "sqlite"
    (is (= {:adapter :sqlite :database-path "app.db"}
           (sut/db-spec {:active {:wagoe/sqlite {:db "app.db"}}}))
        "no :pool when none is set: `:pool nil` fails the db-config schema"))

  (testing "postgresql maps its own keys"
    (let [spec (sut/db-spec {:active {:wagoe/postgresql {:host "db" :port 5432
                                                         :dbname "app" :user "u"
                                                         :password "p"}}})]
      (is (= :postgresql (:adapter spec)))
      (is (= "db" (:host spec)))
      (is (= "app" (:name spec)) "dbname is exposed as :name")))

  (testing "postgresql session settings pass through (BOU-658)"
    (let [spec (sut/db-spec {:active {:wagoe/postgresql {:host "db" :port 5432 :dbname "app"
                                                         :application-name "billing"
                                                         :statement-timeout-ms 0}}})]
      (is (= "billing" (:application-name spec)))
      (is (= 0 (:statement-timeout-ms spec)) "0 disables the timeout, so it must survive")))

  (testing "no adapter at all is an error, not a default"
    ;; Falling back to something would boot an application against a database
    ;; nobody chose.
    (doseq [f [sut/db-adapter sut/db-spec]]
      (is (= :configuration-error
             (:type (ex-data (try (f {:active {}}) (catch clojure.lang.ExceptionInfo e e)))))))
    (is (= :configuration-error
           (:type (ex-data (try (sut/db-spec-for-adapter :oracle {}) (catch clojure.lang.ExceptionInfo e e)))))))

  (testing "h2, in memory or in a file"
    (is (= {:adapter :h2 :database-path "mem:wagoe;DB_CLOSE_DELAY=-1"}
           (sut/db-spec {:active {:wagoe/h2 {:memory true}}})))
    (is (= {:adapter :h2 :database-path "./app"} (sut/db-spec {:active {:wagoe/h2 {:db "./app"}}}))))

  (testing "mysql keeps an explicit nil :sql-mode, which turns strict mode off"
    (let [cfg {:host "db" :port 3306 :dbname "app" :user "u" :password "p"}]
      (is (not (contains? (sut/db-spec {:active {:wagoe/mysql cfg}}) :sql-mode)))
      (is (= {:adapter :mysql :host "db" :port 3306 :name "app" :username "u" :password "p" :sql-mode nil}
             (sut/db-spec {:active {:wagoe/mysql (assoc cfg :sql-mode nil)}})))
      (is (= {:sql-mode "ANSI" :connection-params {:useSSL true}}
             (select-keys (sut/db-spec {:active {:wagoe/mysql (assoc cfg :sql-mode "ANSI"
                                                                     :connection-params {:useSSL true})}})
                          [:sql-mode :connection-params])))))

  (testing "the pool and the boot migration switch pass through"
    (is (= {:adapter :sqlite :database-path "a.db" :pool {:maximum-pool-size 2} :migrate-on-start? true}
           (sut/db-spec {:active {:wagoe/sqlite {:db "a.db" :pool {:maximum-pool-size 2}
                                                 :migrate-on-start? true}}})))
    (is (= {:adapter :sqlite :database-path "a.db"}
           (sut/db-spec {:active {:wagoe/sqlite {:db "a.db" :migrate-on-start? false}}})))))

(deftest ^:unit optional-sections-default-rather-than-throw
  ;; Read on every boot, and absent in most configs. Throwing here would make
  ;; every optional feature mandatory.
  (doseq [f [sut/logging-config sut/metrics-config sut/tracing-config sut/error-reporting-config]]
    (is (= {:provider :no-op} (f {:active {}}))))
  (is (= {} (sut/app-config {:active {}}) (sut/user-validation-config {:active {}})))
  (is (nil? (sut/default-tenant-id {:active {}}))))

(deftest ^:unit accessors-return-their-section
  (doseq [[f k] {sut/logging-config         :wagoe/logging
                 sut/metrics-config         :wagoe/metrics
                 sut/tracing-config         :wagoe/tracing
                 sut/error-reporting-config :wagoe/error-reporting}]
    (is (= {:provider :x} (f {:active {k {:provider :x}}})) (str k)))
  (let [settings {:name "app" :default-tenant-id "t-1" :user-validation {:password-policy {:min-length 12}}}
        config   {:active {:wagoe/settings settings}}]
    (is (= settings (sut/app-config config)))
    (is (= "t-1" (sut/default-tenant-id config)))
    (is (= {:password-policy {:min-length 12}} (sut/user-validation-config config)))))

(deftest ^:unit http-config-defaults-and-explicit-nils
  (is (= {:port 3000 :host "0.0.0.0" :join? false :port-range nil :drain-timeout-ms 30000 :virtual-threads? false}
         (sut/http-config {:active {}})))
  (testing "every setting is read back"
    (let [http {:port 8080 :host "127.0.0.1" :join? true :port-range {:start 8080 :end 8090}
                :drain-timeout-ms 5 :virtual-threads? true :max-request-body 1024 :max-virtual-threads 8}]
      (is (= http (sut/http-config {:active {:wagoe/http http}})))))
  (testing "an explicit nil differs from an absent key"
    (is (= {:drain-timeout-ms nil :max-request-body nil :max-virtual-threads 8}
           (select-keys (sut/http-config {:active {:wagoe/http {:drain-timeout-ms nil :max-request-body nil
                                                                :max-virtual-threads 8}}})
                        [:drain-timeout-ms :max-request-body :max-virtual-threads])))))

;; =============================================================================
;; #include inside a jar (BOU-563)
;; =============================================================================

(defn- temp-jar
  "A jar holding `entries` {path content}."
  ^java.io.File [entries]
  (let [f (java.io.File/createTempFile "wagoe-config" ".jar")]
    (.deleteOnExit f)
    (with-open [out (java.util.jar.JarOutputStream. (java.io.FileOutputStream. f))]
      (doseq [[path ^String content] entries]
        (.putNextEntry out (java.util.jar.JarEntry. ^String path))
        (.write out (.getBytes content "UTF-8"))
        (.closeEntry out)))
    f))

(defn- jar-url [^java.io.File jar path]
  (java.net.URL. (str "jar:" (.toURI jar) "!/" path)))

(deftest ^:unit an-include-resolves-next-to-its-config-inside-a-jar
  ;; Aero resolved a relative #include against a file only, so from the
  ;; uberjar every include came back as {:aero/missing-include ...} and the
  ;; admin started without its entities (BOU-563).
  (let [jar (temp-jar {"conf/test/config.edn"      "{:entities #merge [#include \"admin/users.edn\"]}"
                       "conf/test/admin/users.edn" "{:users {:label \"Users\" :nested #include \"more.edn\"}}"
                       "conf/test/admin/more.edn"  "{:ok true}"})]
    (is (= {:entities {:users {:label "Users" :nested {:ok true}}}}
           (sut/read-config-resource (jar-url jar "conf/test/config.edn") :test)))))

(deftest ^:unit a-missing-include-fails-and-names-the-file
  (let [jar (temp-jar {"conf/test/config.edn" "{:entities #merge [#include \"admin/gone.edn\"]}"})
        e   (try (sut/read-config-resource (jar-url jar "conf/test/config.edn") :test) nil
                 (catch clojure.lang.ExceptionInfo e e))]
    (is (= :configuration-error (:type (ex-data e))))
    (is (re-find #"admin/gone\.edn" (str (ex-message e))))
    (is (re-find #"conf/test/config\.edn" (str (ex-message e))))))

(defn- with-classpath
  "Call `f` with only `urls` on the context classpath."
  [urls f]
  (let [t   (Thread/currentThread)
        old (.getContextClassLoader t)]
    (try (.setContextClassLoader t (java.net.URLClassLoader. (into-array java.net.URL urls) nil))
         (f)
         (finally (.setContextClassLoader t old)))))

(defn- jar-classpath [entries]
  [(.toURL (.toURI (temp-jar entries)))])

(deftest ^:unit load-config-reads-the-file-of-the-profile
  (let [cp (jar-classpath
            {"conf/prod/config.edn" "{:from \"prod\" :level #profile {:prod :warn :default :debug}}"
             "conf/test/config.edn" "{:from \"test\" :level #profile {:prod :warn :default :debug}}"})]
    (with-classpath cp
      (fn []
        (doseq [p [:prod "prod" :production " Production "]]
          (is (= {:from "prod" :level :warn :wagoe/profile :prod} (sut/load-config {:profile p}))
              (pr-str p)))
        (is (= {:from "test" :level :debug :wagoe/profile :test} (sut/load-config {:profile :testing})))
        (testing "no profile, nil or a blank one means the active profile"
          (with-redefs [sut/active-profile (fn [] :prod)]
            (doseq [opts [{} {:profile nil} {:profile " "}]]
              (is (= :prod (:wagoe/profile (sut/load-config opts))) (pr-str opts)))))))))

(deftest ^:unit load-config-passes-its-secret-options-on
  (let [cp     (jar-classpath {"conf/test/config.edn" "{:named #secret [:mine \"a\"] :bare #secret \"b\"}"})
        source (reify secrets/ISecretSource (fetch-secret [_ n] (str "secret-" n)))]
    (is (= {:named "secret-a" :bare "secret-b"}
           (select-keys (with-classpath cp #(sut/load-config {:profile               :test
                                                              :secret-sources        {:mine source}
                                                              :default-secret-source :mine}))
                        [:named :bare])))))

(deftest ^:integration wag-env-is-read-from-the-environment
  ;; A JVM cannot change its own environment, so ask one started with it set.
  (let [java (str (io/file (System/getProperty "java.home") "bin" "java"))
        pb   (ProcessBuilder. ^java.util.List
              [java "-cp" (System/getProperty "java.class.path") "clojure.main" "-e"
               "(require 'wagoe.config) (print (str \"profile=\" (wagoe.config/active-profile)))"])
        _    (.put (.environment pb) "WAG_ENV" "acceptance")
        p    (.start pb)]
    (is (str/includes? (slurp (.getInputStream p)) "profile=:acc"))
    (is (zero? (.waitFor p)))))

(deftest ^:unit the-documented-tags-read
  ;; The tags the config page lists. Dropping one breaks every config that uses it.
  (let [cp (jar-classpath
            {"conf/test/config.edn"
             "{:env #env PATH :or #or [#env WAGOE_TEST_NEVER_SET \"x\"] :long #long \"5\" :double #double \"0.5\"
               :boolean #boolean \"true\" :keyword #keyword \"a\" :join #join [\"a\" \"b\"]
               :profile #profile {:test 1 :default 2} :merge #merge [{:a 1} #include \"more.edn\"]
               :ref #ref [:join] :secret #secret {:name \"WAGOE_TEST_NEVER_SET\" :default \"s\"}}"
             "conf/test/more.edn" "{:b 2}"})]
    (is (= {:env (System/getenv "PATH") :or "x" :long 5 :double 0.5 :boolean true :keyword :a
            :join "ab" :profile 1 :merge {:a 1 :b 2} :ref "ab" :secret "s"}
           (dissoc (with-classpath cp #(sut/load-config {:profile :test})) :wagoe/profile)))))

(deftest ^:unit a-missing-profile-names-the-ones-on-the-classpath
  ;; It said [:dev :test :prod] whatever there was, acc included (BOU-820).
  (let [dir (doto (.toFile (java.nio.file.Files/createTempDirectory "wagoe-conf" (make-array java.nio.file.attribute.FileAttribute 0)))
              (.deleteOnExit))
        _   (doseq [p ["acc" "dev"]]
              (io/make-parents (io/file dir "conf" p "config.edn"))
              (spit (io/file dir "conf" p "config.edn") "{}"))
        _   (.mkdirs (io/file dir "conf" "notes"))
        jar (temp-jar {"conf/" "" "conf/prod/config.edn" "{}" "conf/prod/admin/users.edn" "{}"})
        e   (try (with-classpath [(.toURL (.toURI dir)) (.toURL (.toURI jar))]
                   #(sut/load-config {:profile :staging}))
                 nil
                 (catch clojure.lang.ExceptionInfo e e))]
    (is (= {:type :configuration-error :profile :staging :path "conf/staging/config.edn"
            :available-profiles [:acc :dev :prod]}
           (ex-data e)))))

(deftest ^:unit wag-env-names-the-active-profile
  (is (= :dev (sut/active-profile nil)))
  (is (= :dev (sut/active-profile "development")))
  (is (= :prod (sut/active-profile "production")))
  (is (= :acc (sut/active-profile "acceptance")))
  (is (= :test (sut/active-profile " TEST ")))
  (testing "a blank WAG_ENV is unset (BOU-686)"
    (is (= :dev (sut/active-profile "")))
    (is (= :dev (sut/active-profile "  ")))
    (is (nil? (sut/named-profile "  ")) "and names no profile")))

(deftest ^:unit dev-like-profiles
  (doseq [p [:dev :test :local "development" "testing"]]
    (is (sut/dev-like? p) (str p)))
  (doseq [p [:prod :acc "production"]]
    (is (not (sut/dev-like? p)) (str p)))
  (with-redefs [sut/active-profile (constantly :prod)]
    (is (not (sut/dev-like? "  ")) "blank asks the active profile"))
  (with-redefs [sut/active-profile (constantly :dev)]
    (is (sut/dev-like? "  "))))

(deftest ^:unit resolve-symbol-returns-the-value-or-a-configuration-error
  (is (= sut/normalize-env (sut/resolve-symbol 'wagoe.config/normalize-env)))
  (doseq [sym ['wagoe.config/missing 'no.such.ns/thing]]
    (is (= {:type :configuration-error :symbol sym}
           (ex-data (try (sut/resolve-symbol sym) (catch clojure.lang.ExceptionInfo e e))))
        (pr-str sym))))
