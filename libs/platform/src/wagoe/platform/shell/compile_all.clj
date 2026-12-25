(ns wagoe.platform.shell.compile-all
  "For `build.clj` only: name this next to the main namespace in `:ns-compile`
   and the jar holds every namespace of the app and of Wagoe compiled.

   Modules load by name at start-up, so compiling the main namespace misses
   them and each start compiles them again. Loading them here, while Clojure
   compiles this file, compiles them too. A running app never loads this."
  (:require [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.io File PushbackReader)
           (java.util.jar JarEntry JarFile)))

(defn- path->ns [path]
  (-> path
      (str/replace #"\.cljc?$" "")
      (str/replace File/separator "/")
      (str/replace "/" ".")
      (str/replace "_" "-")
      symbol))

(defn- declares?
  "Whether the file declares the namespace its path promises. A template or a
   data file ending in .clj does not."
  [ns-sym ^File file]
  (try
    (with-open [r (PushbackReader. (io/reader file))]
      (let [form (binding [*read-eval* false] (read {:read-cond :allow :eof nil} r))]
        (and (seq? form) (= 'ns (first form)) (= ns-sym (second form)))))
    (catch Exception _ false)))

(defn- dir-namespaces [^File dir]
  (for [^File f (file-seq dir)
        :when   (and (.isFile f) (re-find #"\.cljc?$" (.getName f)))
        :let    [ns-sym (path->ns (str (.relativize (.toPath dir) (.toPath f))))]
        :when   (declares? ns-sym f)]
    ns-sym))

(defn- jar-namespaces
  "Only Wagoe's own: another library in a jar is compiled as far as it is used."
  [^File jar]
  (with-open [j (JarFile. jar)]
    (->> (enumeration-seq (.entries j))
         (map #(.getName ^JarEntry %))
         (filter #(re-find #"^wagoe/.*\.cljc?$" %))
         (mapv path->ns))))

(defn namespaces
  "The namespaces to compile on `classpath`: everything in its directories
   (the app, and libraries it takes from a directory or git), and Wagoe's in
   its jars."
  [classpath]
  (->> (str/split classpath (re-pattern File/pathSeparator))
       (map io/file)
       (mapcat (fn [^File f]
                 (cond (.isDirectory f)                   (dir-namespaces f)
                       (str/ends-with? (.getName f) ".jar") (when (.exists f) (jar-namespaces f)))))
       distinct
       sort))

(defn- load-error
  "Why `ns-sym` does not load, or nil. Clojure takes a second `require` of a
   namespace that failed for done, so look whether it is there."
  [ns-sym]
  (try
    (require ns-sym)
    (when-not (find-ns ns-sym) "failed when another namespace required it")
    ;; Throwable: a missing class is an Error.
    (catch Throwable e
      (str/join " " (keep ex-message (take-while some? (iterate ex-cause e)))))))

(defn load-all!
  "Load each namespace. One that does not load, such as an adapter whose driver
   the app left out, is named and stays source. Returns those."
  [ns-syms]
  (vec (for [ns-sym ns-syms
             :let   [error (load-error ns-sym)]
             :when  error]
         (do (println "Not compiled, loads from source:" ns-sym "-" error)
             ns-sym))))

(when *compile-files*
  (load-all! (remove #{'wagoe.platform.shell.compile-all}
                     (namespaces (System/getProperty "java.class.path")))))
