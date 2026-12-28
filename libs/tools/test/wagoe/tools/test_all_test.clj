(ns wagoe.tools.test-all-test
  "Guards the surface registry itself.

   `bb test:all` is only worth trusting if its list of surfaces keeps up with the
   repo. A standalone library added later, with its own deps.edn `:test` alias
   and no kaocha suite in tests.edn, would otherwise be invisible to both
   `clojure -M:test` AND `bb test:all` — the same silent gap the task was
   created to close, one level up (BOU-246 / BOU-250)."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [wagoe.tools.ci-changes :as ci-changes]
            [wagoe.tools.test-all :as test-all]))

(defn- repo-root
  "bb test:tools runs from the repo root; a standalone run inside libs/tools does
   not — try both, then fail rather than silently skipping."
  []
  (let [cwd (System/getProperty "user.dir")]
    (or (first (filter #(.isDirectory (io/file % "libs"))
                       [cwd (str cwd "/../..")]))
        (throw (ex-info "cannot locate repo root (no libs/ dir)" {:cwd cwd})))))

(defn- lib-dirs []
  (->> (.listFiles (io/file (repo-root) "libs"))
       (filter #(.isDirectory ^java.io.File %))
       (map #(.getName ^java.io.File %))
       sort))

(defn- has-own-test-alias?
  "True when libs/<lib>/deps.edn declares a :test alias — i.e. the lib can be
   tested standalone, independently of the app classpath."
  [lib]
  (let [f (io/file (repo-root) "libs" lib "deps.edn")]
    (and (.exists f) (str/includes? (slurp f) ":test"))))

(defn- tests-edn-suites []
  (let [f (io/file (repo-root) "tests.edn")]
    (->> (re-seq #":id\s+:([a-z0-9-]+)" (slurp f))
         (map second)
         set)))

(deftest ^:unit surfaces-are-well-formed
  (testing "every surface has an id, label, dir and command"
    (is (seq test-all/surfaces))
    (doseq [{:keys [id label dir cmd]} test-all/surfaces]
      (is (keyword? id))
      (is (string? label))
      (is (string? dir))
      (is (vector? cmd) (str id " :cmd must be a vector"))
      (is (seq cmd)))))

(deftest ^:unit surface-directories-exist
  (testing "no surface points at a directory that is not there"
    (doseq [{:keys [id dir]} test-all/surfaces]
      (is (.isDirectory (io/file (repo-root) dir))
          (str "surface " id " points at a missing dir: " dir)))))

(deftest ^:unit every-standalone-lib-is-covered-or-explicitly-excluded
  (testing "a lib with its own :test alias and no tests.edn suite must be a surface"
    ;; This is the actual guard. Such a lib is invisible to the main suite, so if
    ;; it is not a surface here it is tested nowhere.
    (let [suites    (tests-edn-suites)
          covered   (->> test-all/surfaces
                         (map :dir)
                         (map #(last (str/split % #"/")))
                         set)
          excluded  (->> test-all/excluded (map :id) (map name) set)
          orphaned  (for [lib  (lib-dirs)
                          :when (and (has-own-test-alias? lib)
                                     (not (contains? suites lib))
                                     (not (contains? covered lib))
                                     (not (contains? excluded lib)))]
                      lib)]
      (is (empty? orphaned)
          (str "these libs are tested by neither tests.edn nor bb test:all: "
               (str/join ", " orphaned)
               " — add a surface in wagoe.tools.test-all, or an entry in its"
               " `excluded` list saying why not")))))

(deftest ^:unit exclusions-carry-a-reason
  (testing "anything deliberately skipped says why, so it is a decision not an oversight"
    (doseq [{:keys [id label reason]} test-all/excluded]
      (is (keyword? id))
      (is (string? label))
      (is (and (string? reason) (seq reason))
          (str "excluded surface " id " needs a :reason")))))

(deftest ^:unit every-library-has-a-surface-for-bb-check
  ;; `bb test:changed` maps a changed library to its tests.edn suite or its
  ;; standalone surface; a library with neither would get only :app (BOU-1024).
  (let [suites (#'test-all/lib-suites)]
    (is (= "user" (get suites "user")) "lib-suites no longer reads tests.edn")
    (doseq [lib (keys (ci-changes/dependency-graph "."))]
      (is (or (contains? suites lib) (contains? @#'test-all/standalone lib) (= "e2e" lib))
          (str lib " has no suite and no standalone surface for bb check")))))

(deftest ^:unit local-libs-test
  (testing "nothing changed, or only docs: no tests"
    (is (nil? (test-all/local-libs [])))
    (is (nil? (test-all/local-libs ["CHANGELOG.md"]))))
  (testing "a change outside libs/ selects no library"
    (is (= #{} (test-all/local-libs ["bb.edn"]))))
  (testing "a library change selects that library only, not the ones that load it"
    (is (= #{"user"} (test-all/local-libs ["libs/user/src/wagoe/user/x.clj"])))
    (is (= #{"user"} (test-all/local-libs ["bb.edn" "libs/user/src/x.clj" "CHANGELOG.md"]))))
  (testing "a hook change runs the tools tests, which test the hooks"
    (is (= #{"tools"} (test-all/local-libs [".githooks/pre-commit"])))))

(deftest ^:unit split-main-runs-every-suite-once
  (let [suites   (tests-edn-suites)
        suites-of (fn [groups] (mapcat #(map (fn [s] (subs s 1)) (drop 2 (:cmd %))) groups))]
    (testing "every suite of tests.edn is in exactly one group"
      (is (= (sort suites) (sort (suites-of (test-all/split-main suites))))))
    (testing "a suite nobody put in a group still runs"
      (is (some #{"brand-new"} (suites-of (test-all/split-main (conj suites "brand-new"))))))
    (testing "a named suite that is gone is left out, and no group is without suites"
      ;; kaocha without a suite runs all of them
      (is (= ["core"] (suites-of (test-all/split-main ["core"]))))
      (is (= 1 (count (test-all/split-main ["core"])))))))

(deftest ^:unit main-jvms-fit-the-machine
  (doseq [[cores gb override jvms] [[10 24 nil 4] [64 256 nil 4] [4 16 nil 2] [10 8 nil 2]
                                    [2 4 nil 1] [1 1 nil 1] [10 nil nil 4] [10 24 "1" 1] [2 4 "3" 3] [10 24 "0" 1]]]
    (is (= jvms (test-all/main-jvms cores gb override)) (pr-str cores gb override))))

(deftest ^:unit side-by-side-reports-each-group
  (let [sh      (fn [id script] {:id id :label (name id) :dir "." :cmd ["sh" "-c" script]})
        results (atom nil)
        out     (with-out-str
                  (reset! results (test-all/run-side-by-side
                                   2 [(sh :green "echo noise; echo '3 tests, 4 assertions, 0 failures.'")
                                      (sh :red "echo 'FAIL in the-test'; echo to-stderr >&2; exit 2")
                                      (sh :third "echo '1 tests, 1 assertions, 0 failures.'")])))]
    (testing "results come back in order, more groups than JVMs too"
      (is (= [[:green 0] [:red 2] [:third 0]] (map (juxt :id :exit) @results))))
    (testing "a red group shows all it printed, a green one its counts"
      (is (str/includes? out "FAIL in the-test"))
      (is (str/includes? out "to-stderr"))
      (is (str/includes? out "3 tests, 4 assertions, 0 failures."))
      (is (not (str/includes? out "noise"))))))
