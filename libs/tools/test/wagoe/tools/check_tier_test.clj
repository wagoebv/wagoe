(ns wagoe.tools.check-tier-test
  "Each rule of `bb check:tier`, on a small library on disk that meets them all
   until a test breaks one."
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is testing]]
            [wagoe.tools.check-tier :as sut]))

(def ^:private complete
  {"libs/box/deps.edn"  "{:deps {wagoe/core {:local/root \"../core\"}}}"
   "libs/box/AGENTS.md" "# box"
   "libs/box/src/wagoe/box/ports.clj"
   "(ns wagoe.box.ports) (defprotocol IBox (put! [this x]))"
   "libs/box/src/wagoe/box/schema.clj"
   "(ns wagoe.box.schema) (def Box [:map [:id :int]])"
   "libs/box/src/wagoe/box/core/box.clj"
   "(ns wagoe.box.core.box)"
   "libs/box/src/wagoe/box/shell/memory.clj"
   "(ns wagoe.box.shell.memory (:require [wagoe.box.ports :as ports])) (defrecord Memory [] ports/IBox (put! [_ x] x))"
   "libs/box/src/wagoe/box/shell/redis.clj"
   "(ns wagoe.box.shell.redis (:require [wagoe.box.ports :refer [IBox]])) (deftype Redis [] IBox (put! [_ x] x))"
   "libs/box/test/wagoe/box/adapter_contract_test.clj"
   "(ns wagoe.box.adapter-contract-test (:require [wagoe.box.ports :as p] [wagoe.box.shell.memory :as m] [wagoe.box.shell.redis :as r])) (p/put! (m/->Memory) 1)"
   "docs/modules/libraries/pages/box.adoc"
   "= box\n\n`com.wagoe/wagoe-box`, port `IBox`.\n\n== Configuration\n\n[source,clojure]\n----\n:wagoe/box {:size 1}\n----\n"})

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
                                         :fcis      {:allow-sql []}
                                         :planned   "### Deprecated\n- `planned` goes in 2.0\n"}
                                        "box"))
          (update-vals #(set (map :item %))))
      (finally (fs/delete-tree root)))))

(deftest ^:unit a-complete-library-misses-nothing
  (is (= {} (missing {}))))

(deftest ^:unit each-rule-finds-its-gap
  (testing "SQL in core and in a port"
    (is (= {:no-sql #{"wagoe.box.core.box honey.sql"}}
           (missing {"libs/box/src/wagoe/box/core/box.clj" "(ns wagoe.box.core.box (:require [honey.sql :as sql]))"})))
    (is (contains? (missing {"libs/box/src/wagoe/box/ports.clj"
                             "(ns wagoe.box.ports (:require [next.jdbc])) (defprotocol IBox (put! [this x]))"})
                   :no-sql)))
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
    (is (= {:schema #{"schema.clj"}} (missing {"libs/box/src/wagoe/box/schema.clj" nil}))))
  (testing "a config key only prose mentions"
    (is (= {:config #{":wagoe/lid"}} (missing {} :config-snippet "  :wagoe/lid\n  {}\n"))))
  (testing "documentation"
    (is (= {:docs #{"AGENTS.md"}} (missing {"libs/box/AGENTS.md" nil})))
    (is (= {:docs #{"installation" "configuration" "example" "IBox"} :config #{":wagoe/box"}}
           (missing {"docs/modules/libraries/pages/box.adoc" "= box\n"})))
    (is (= #{"page"} (:docs (missing {"docs/modules/libraries/pages/box.adoc" nil})))))
  (testing "a dependency on an incubating library"
    (is (= {:stable-deps #{"lab"}}
           (missing {"libs/box/deps.edn" "{:deps {wagoe/lab {:local/root \"../lab\"}}}"}))))
  (testing "used by nobody we know"
    (is (= {:used-by #{":used-by"}} (missing {} :used-by nil)))))

(deftest ^:unit an-unfinished-port-is-not-public-yet
  (is (= {} (missing {"libs/box/src/wagoe/box/ports/lid.clj"
                      "(ns ^:no-doc wagoe.box.ports.lid) (defprotocol ILid (shut! [this]))"}))))

(deftest ^:unit only-stable-libraries-fail
  (let [gap   {:lib "box" :rule :used-by :item ":used-by"}
        lab   (assoc gap :lib "lab")
        tiers {"box" :stable "lab" :incubating}]
    (is (= {:failing [gap] :stale [] :incubating [lab]} (sut/verdict [gap lab] tiers #{})))
    (is (= {:failing [] :stale [] :incubating nil} (sut/verdict [gap] tiers #{gap})))
    (testing "an exception for what is no longer missing is stale"
      (is (= [gap] (:stale (sut/verdict [] tiers #{gap})))))))

(deftest ^:unit an-exception-needs-a-reason
  (let [entry {:lib "box" :rule :used-by :items [":used-by"] :why "Unknown."}]
    (is (= #{{:lib "box" :rule :used-by :item ":used-by"}} (sut/exceptions {:allow [entry]})))
    (doseq [bad [(dissoc entry :why) (assoc entry :why " ") (assoc entry :rule :nope) (dissoc entry :items)]]
      (is (thrown? Exception (sut/exceptions {:allow [bad]})) (pr-str bad)))))
