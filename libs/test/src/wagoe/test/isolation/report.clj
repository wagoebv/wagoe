(ns wagoe.test.isolation.report
  "What `wagoe.test.isolation/prove` found, for the terminal and as a page to
   hand to a buyer or a pentester. Pure."
  (:require [clojure.string :as str]
            [hiccup.util :as util]
            [hiccup2.core :as h]))

(def kinds
  "What each kind of finding means, in a buyer's words."
  {:shows      "An answer held data only the other tenant has."
   :exists     "The answer depended on data the other tenant has: it can be guessed at."
   :differs    "The answer changed with the other tenant's data."
   :writes     "The other tenant's data was changed."
   :points     "A record of one tenant now refers to a record of the other."
   :copies     "The other tenant's data was copied into a record of this one."
   :opens      "After one call, another showed the other tenant's data."
   :everyone   "A record that every tenant shares was changed."
   :files      "The other tenant's file was changed or removed."
   :tells      "A message reached the wrong tenant."
   :rank       "Someone with a high role in another tenant could do more here than their role here allows."
   :takes-over "One tenant could change how a person who also works for another signs in."})

(defn- where [{:keys [probe]}]
  (if (:route probe) (str (str/upper-case (name (:method probe))) " " (:route probe)) (:name probe)))

(def ^:private people
  {:admin "an administrator" :member "an ordinary member" :visitor "a member who is administrator of the other tenant"
   :platform "the platform's own administrator" :tenant "background work" :tenant-without-schema "background work of a half-created tenant"})

(defn grouped
  "One entry per place and kind, with how often and one example."
  [found]
  (->> (group-by (juxt where :kind) found)
       (sort-by (comp str key))
       (mapv (fn [[[place kind] fs]] {:place place :kind kind :times (count fs) :as (distinct (map :as fs)) :example (first fs)}))))

(defn text
  "The result for a terminal."
  [{:keys [leaks allowed look unproven counts]}]
  (let [found (grouped leaks)]
    (str/join
     "\n"
     (concat
      [(format "%s requests on %s of %s routes, %s seconds." (:requests counts) (:proven counts) (:routes counts) (:seconds counts))
       (if (empty? found)
         "Nothing one tenant did showed it, or changed, the other tenant's data."
         (str (count found) (if (= 1 (count found)) " leak:" " leaks:")))]
      (for [{:keys [place kind as example]} found]
        (str "  " place "  " (kind kinds) "\n      as " (str/join ", " (map #(people % %) as)) ": "
             (pr-str (select-keys (:probe example) [:method :path :query :body :headers])) "\n      " (pr-str (:what example))))
      (when (seq allowed) [(str (count (grouped allowed)) " accepted on purpose, each with its reason in the report.")])
      (when (seq look)
        [(str (count (grouped look)) " pages showed an administrator of the other tenant something else than a member here; worth a look: "
              (str/join ", " (map :place (grouped look))))])
      (when (seq (:routes unproven))
        [(str (count (:routes unproven)) " routes not proven: no request that works was found. Add one under :hints.")])
      (for [[place what] (:work unproven)] (str "Failed, so not proven: " (if (string? place) place (str/join " " (map #(if (keyword? %) (str/upper-case (name %)) %) place))) ": " (first what)))
      (when (seq (:tables unproven))
        [(str "Tables without a row of the other tenant: " (str/join ", " (:tables unproven)))])))))

(def ^:private css
  "body{font:16px/1.55 system-ui,sans-serif;color:#1c1d22;background:#fff;max-width:1000px;margin:0 auto;padding:48px 20px}
   h1{font-size:30px;line-height:1.2;margin:0 0 8px}h2{font-size:20px;margin:44px 0 10px}p{margin:0 0 12px}
   .muted{color:#5c5f6b}.big{display:flex;flex-wrap:wrap;gap:28px;margin:28px 0}.big div{flex:1 1 200px}.big b{display:block;line-height:1.3;font-size:30px}
   .verdict{border-left:6px solid #1d7f4e;padding:12px 18px;background:#eef8f2;font-size:18px}.bad{border-color:#b3261e;background:#fcefee}
   table{border-collapse:collapse;width:100%;font-size:14px}td,th{border-top:1px solid #dcdde3;padding:9px 12px 9px 0;text-align:left;vertical-align:top}
   code{font:13px ui-monospace,monospace;overflow-wrap:anywhere}details{margin:10px 0}summary{cursor:pointer}
   .scroll{overflow-x:auto}td:first-child{min-width:210px}td:last-child{min-width:200px}
   @media print{body{padding:0}details{display:block}}")

(defn- table [heads rows]
  [:div.scroll [:table [:tr (for [x heads] [:th x])] (for [r rows] [:tr (for [c r] [:td c])])]])

(defn html
  "A page of its own, nothing loaded from elsewhere. `about` is {:app :version :at :command}."
  [{:keys [leaks allowed look unproven counts]} {:keys [app version at command]}]
  (let [found (grouped leaks)]
    (str
     (h/html
      (util/raw-string "<!DOCTYPE html>")
      [:html {:lang "en"}
       [:head [:meta {:charset "utf-8"}] [:meta {:name "viewport" :content "width=device-width,initial-scale=1"}]
        [:title (str app ": tenant isolation report")] [:style (util/raw-string css)]]
       [:body
        [:h1 (str app ": can one customer see another's data?")]
        [:p.muted (str/join " · " (remove str/blank? [at (when version (str "version " version))]))]
        [:p {:class (if (seq found) "verdict bad" "verdict")}
         (if (empty? found)
           (str "No, not on the " (:proven counts) " of " (:routes counts) " routes covered: nothing one tenant did showed it, or changed, the other tenant's data.")
           (str "Yes, in " (count found) (if (= 1 (count found)) " place." " places.") " They are listed below."))]
        [:div.big
         (for [[n label] [[(:requests counts) "different requests, each tried by several users"]
                          [(str (:proven counts) " of " (:routes counts)) (str "routes that need a login covered" (when (pos? (or (:platform-only counts) 0)) (str "; " (:platform-only counts) " are refused to every tenant")))]
                          [(:marks counts) "values only the other tenant had, looked for in every answer"]]]
           [:div [:b (str n)] [:span.muted label]])]
        (when (seq found)
          (list [:h2 "What leaked"]
                (table ["Where" "What" "As" "Example"]
                       (for [{:keys [place kind as example]} found]
                         [[:code place] (kinds kind) (str/join ", " (map #(people % (name %)) as))
                          [:code (pr-str (select-keys (:probe example) [:path :query :body]) (:what example))]]))))
        [:h2 "How it was tested"]
        [:p "The application ran as two copies on PostgreSQL. Both held tenant A. Only the first held the data of tenant B. Every request that works for tenant A was sent again to both copies, naming tenant B's records, names, files and tenant id in turn, by an administrator of A, an ordinary member of A, and a member of A who is administrator of B."]
        [:p "Tenant A must not be able to tell the copies apart. A different answer, a value only B has, a changed record of B's or a message to B counts as a leak. The database was put back after every request. Background jobs, events, live messages and stored files were followed the same way."]
        [:h2 "Accepted on purpose"]
        (if (seq allowed)
          (table ["Where" "What" "Why this is accepted"]
                 (for [{:keys [place kind example]} (grouped allowed)] [[:code place] (kinds kind) (:why example)]))
          [:p "Nothing."])
        (when (seq look)
          [:details [:summary (str (count (grouped look)) " pages that showed a member who is administrator of the other tenant something else than another member")]
           [:p "Often their own account. No data of the other tenant was in them."]
           (table ["Page" "Where they part"] (for [{:keys [place example]} (grouped look)] [[:code place] [:code (str (first (:what example)))]]))])
        [:h2 "Not covered"]
        (if (seq (:routes unproven))
          [:details [:summary (str (count (:routes unproven)) " routes, because no request that works for tenant A was found")]
           (table ["Route" "Nearest answer"] (for [[m p status] (:routes unproven)] [[:code (str (str/upper-case (name m)) " " p)] (str status)]))]
          [:p "Every route that needs a login was covered."])
        (when (seq (:work unproven))
          (table ["Work that failed" "Why"] (for [[place what] (:work unproven)] [[:code (if (string? place) place (str/join " " (map #(if (keyword? %) (str/upper-case (name %)) %) place)))] (str (first what))])))
        (when (seq (:tables unproven))
          [:p "Tables where tenant B had no data to leak: " [:code (str/join ", " (:tables unproven))]])
        [:h2 "What this does and does not say"]
        [:p "The result is complete for the requests that were tried. It is not a mathematical proof and it does not replace a penetration test: it did not test sign-in, the network, the servers or the browser, nor how long an answer took. It does give a tester a head start, and it can be repeated on every change."]
        (when command [:p "Repeat it with " [:code command] "."])]]))))
