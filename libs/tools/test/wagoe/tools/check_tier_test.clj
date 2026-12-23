(ns wagoe.tools.check-tier-test
  "Each rule of `bb check:tier`, on a small library on disk that meets them all
   until a test breaks one."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [wagoe.tools.check-tier :as sut]))

(def ^:private complete
  {"libs/box/deps.edn"  "{:deps {wagoe/core {:local/root \"../core\"}}}"
   "libs/box/AGENTS.md" "# box"
   "libs/box/src/wagoe/box/ports.clj"
   "(ns wagoe.box.ports) (defprotocol IBox (put! [this x]))"
   "libs/box/src/wagoe/box/schema.clj"
   "(ns wagoe.box.schema) (def Box [:map [:id :int]])"
   "libs/box/src/wagoe/box/shell/memory.clj"
   "(ns wagoe.box.shell.memory (:require [wagoe.box.ports :as ports])) (defrecord Memory [] ports/IBox (put! [_ x] x))"
   "libs/box/src/wagoe/box/shell/redis.clj"
   "(ns wagoe.box.shell.redis (:require [wagoe.box.ports :refer [IBox]])) (deftype Redis [] IBox (put! [_ x] x))"
   "libs/box/test/wagoe/box/adapter_contract_test.clj"
   "(ns wagoe.box.adapter-contract-test (:require [wagoe.box.ports :as p] [wagoe.box.shell.memory :as m] [wagoe.box.shell.redis :as r])) (p/put! (m/->Memory) 1)"
   "docs/modules/libraries/pages/box.adoc"
   "= box\n\n`com.wagoe/wagoe-box`, port `IBox`. Also :wagoe/lid.\n\n== Configuration\n\n[source,clojure]\n----\n:wagoe/box {:size 1}\n----\n"})

(def ^:private module
  {:name "box" :tier :stable :used-by ["An app"] :config-snippet "  :wagoe/box\n  {:size #env SIZE}\n"})

(defn- missing
  "`{rule #{item}}` for the complete library with `changes` to its files (nil
   deletes one) and `module`."
  [changes & {:as module-changes}]
  (let [root (str (fs/create-temp-dir))]
    (try
      (doseq [[path content] (merge complete changes) :when content]
        (fs/create-dirs (fs/parent (fs/path root path)))
        (spit (str (fs/path root path)) content))
      (-> (group-by :rule (sut/findings {:root      root
                                         :catalogue {:modules [(merge module module-changes)]}
                                         :tiers     {"box" :stable "core" :stable "lab" :incubating}
                                         :root-suites (sut/root-suites root)
                                         :planned   "### Deprecated\n- `planned` goes in 2.0\n"}
                                        "box"))
          (update-vals #(set (map :item %))))
      (finally (fs/delete-tree root)))))

(deftest ^:unit a-complete-library-misses-nothing
  (is (= {} (missing {}))))

(deftest ^:unit each-rule-finds-its-gap
  (testing "a deprecation with no removal announced, and one with"
    (is (= {:deprecated #{"wagoe.box.old/loose"}}
           (missing {"libs/box/src/wagoe/box/old.clj"
                     "(ns wagoe.box.old) (defn ^:deprecated loose []) (defn ^:deprecated planned [])"}))))
  (testing "no contract suite; one that misses an adapter"
    (is (= {:contract #{"IBox"}}
           (missing {"libs/box/test/wagoe/box/adapter_contract_test.clj" nil})))
    (is (= {:contract #{"IBox on wagoe.box.shell.redis"}}
           (missing {"libs/box/test/wagoe/box/adapter_contract_test.clj"
                     "(ns wagoe.box.adapter-contract-test (:require [wagoe.box.ports :as p] [wagoe.box.shell.memory :as m])) (p/put! (m/->Memory) 1)"}))))
  (testing "schema"
    (doseq [content [nil "(ns wagoe.box.schema) (def Id :int)" "(ns wagoe.box.schema) (def Sizes [:map-of :string :int])"]]
      (is (= {:schema #{"schema.clj"}} (missing {"libs/box/src/wagoe/box/schema.clj" content})) (pr-str content))))
  (testing "a config key only prose mentions"
    (doseq [snippet [:config-snippet :dev-config-snippet :test-config-snippet]]
      (is (= {:config #{":wagoe/lid"}} (missing {} snippet "  :wagoe/lid\n  {}\n")) (str snippet))))
  (testing "documentation"
    (is (= {:docs #{"AGENTS.md"}} (missing {"libs/box/AGENTS.md" nil})))
    (is (= {:docs #{"installation" "configuration" "example" "IBox"} :config #{":wagoe/box"}}
           (missing {"docs/modules/libraries/pages/box.adoc" "= box\n"})))
    (is (= {:docs #{"IBox"}}
           (missing {"docs/modules/libraries/pages/box.adoc"
                     (str/replace (complete "docs/modules/libraries/pages/box.adoc") "`IBox`" "`IBoxed`")})))
    (is (= #{"page"} (:docs (missing {"docs/modules/libraries/pages/box.adoc" nil})))))
  (testing "a dependency on an incubating library"
    (is (= {:stable-deps #{"lab"}}
           (missing {"libs/box/deps.edn" "{:deps {wagoe/lab {:local/root \"../lab\"}}}"}))))
  (testing "used by nobody we know"
    (is (= {:used-by #{":used-by"}} (missing {} :used-by nil)))))

(deftest ^:unit every-way-to-implement-a-port-counts
  (doseq [form ["(extend-type String p/IBox (put! [_ x] x))"
                "(extend-protocol p/IBox String (put! [_ x] x))"
                "(defn lid [] (reify p/IBox (put! [_ x] x)))"]]
    (is (= {:contract #{"IBox on wagoe.box.shell.lid"}}
           (missing {"libs/box/src/wagoe/box/shell/lid.clj"
                     (str "(ns wagoe.box.shell.lid (:require [wagoe.box.ports :as p])) " form)}))
        form)))

(deftest ^:unit any-one-suite-may-cover-the-adapters
  (testing "a second suite that covers what the first does not"
    (is (= {} (missing {"libs/box/test/wagoe/box/a_contract_test.clj"
                        "(ns wagoe.box.a-contract-test (:require [wagoe.box.ports :as p] [wagoe.box.shell.memory :as m])) (p/put! (m/->Memory) 1)"}))))
  (testing "a suite in the root test directory"
    (let [suite "libs/box/test/wagoe/box/adapter_contract_test.clj"]
      (is (= {} (missing {suite nil "test/wagoe/box_surface_test.clj" (complete suite)}))))))

(deftest ^:unit only-2-0-announces-the-removal
  (let [planned (#'sut/planned
                 "### Deprecated\n\n- `a` goes in 2.0.\n- `b` since 1.2.0\n- `c` since 1.12.0\n- `d` is old\n"
                 "`e`\n\n=== Deferred to 2.0\n\n| `f`\n\n=== Removed in 1.x\n\n`g`\n")]
    (is (= ["`f`" "`a`"] (re-seq #"`[a-g]`" planned)))))

(deftest ^:unit a-file-that-does-not-parse-is-named
  (doseq [path ["libs/box/src/wagoe/box/ports.clj" "libs/box/test/wagoe/box/adapter_contract_test.clj"]
          :let [found (missing {path "(ns wagoe.box.broken"})]]
    (is (= [:unreadable] (keys found)))
    (is (str/starts-with? (str (first (:unreadable found))) (str path " — ")))))

(deftest ^:unit an-unfinished-port-is-not-public-yet
  (is (= {} (missing {"libs/box/src/wagoe/box/ports/lid.clj"
                      "(ns ^:no-doc wagoe.box.ports.lid) (defprotocol ILid (shut! [this]))"}))))

(deftest ^:unit only-stable-libraries-fail
  (let [gap   {:lib "box" :rule :used-by :item ":used-by"}
        lab   (assoc gap :lib "lab")
        tiers {"box" :stable "lab" :incubating}]
    (is (= {:failing [gap] :stale [] :incubating [lab]} (sut/verdict [gap lab] tiers #{})))
    (is (= {:failing [] :stale [] :incubating nil} (sut/verdict [gap] tiers #{gap})))
    (testing "a library in no tier list counts as stable"
      (is (= [(assoc gap :lib "new")] (:failing (sut/verdict [(assoc gap :lib "new")] tiers #{})))))
    (testing "an exception for what is no longer missing is stale"
      (is (= [gap] (:stale (sut/verdict [] tiers #{gap})))))))

(deftest ^:unit an-exception-needs-a-reason
  (let [entry {:lib "box" :rule :used-by :items [":used-by"] :why "Unknown."}]
    (is (= #{{:lib "box" :rule :used-by :item ":used-by"}} (sut/exceptions {:allow [entry]})))
    (doseq [bad [(dissoc entry :why) (assoc entry :why " ") (assoc entry :rule :nope) (dissoc entry :items)]]
      (is (thrown? Exception (sut/exceptions {:allow [bad]})) (pr-str bad)))))
