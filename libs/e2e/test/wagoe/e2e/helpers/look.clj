(ns wagoe.e2e.helpers.look
  "Look at pages of a running app: a picture, axe's serious violations, sideways
   scroll and errors of each, on a phone and a desktop, light and dark.

     WAGOE_E2E_URL=http://localhost:3150 java -cp \"$(clojure -Spath -M:test:e2e)\" \\
       clojure.main -m wagoe.e2e.helpers.look <out-dir> [--nl] /web/admin/users …

   It resets the app's database to the e2e seed (test profile only) and looks
   as the seeded admin. Dutch pictures go to <out-dir>/nl. `<user>` in a path is the seeded user's id."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [com.blockether.spel.core :as spel]
            [com.blockether.spel.locator :as loc]
            [com.blockether.spel.page :as page]
            [wagoe.e2e.fixtures :as fx]
            [wagoe.e2e.helpers.admin :as admin]
            [wagoe.e2e.helpers.reset :as reset]))

(def ^:private axe-pom "META-INF/maven/org.webjars.npm/axe-core/pom.properties")

(defn- resource!
  [path]
  (or (io/resource path)
      (throw (ex-info "axe-core is not on the classpath" {:type :wagoe.e2e/missing-axe :path path}))))

(def ^:private axe-source
  ;; The webjar path carries its version; read it so a deps upgrade cannot strand it.
  (delay (let [version (with-open [r (io/reader (resource! axe-pom))]
                         (.getProperty (doto (java.util.Properties.) (.load r)) "version"))]
           (slurp (resource! (str "META-INF/resources/webjars/axe-core/" version "/axe.min.js"))))))

(defn ok!
  "Throw when Spel answered with an anomaly map: it returns one where you would
   expect an exception, so a click that never landed looks like one that did
   nothing."
  [answer]
  (if-let [message (and (map? answer) (:com.blockether.anomaly.core/message answer))]
    (throw (ex-info message {:type :wagoe.e2e/page-refused}))
    answer))

(defn serious-violations
  "axe's serious and critical violations on the page, with the first few
   offending nodes of each. After the load transitions: mid-fade, axe measures
   colours nobody reads."
  [pg]
  ;; A theme switch starts its fades a frame later. Timed ones only: a
  ;; scroll-driven one, daisyUI's page-has-scroll while a modal is open, never
  ;; finishes. Nor does the promise of some that did, hence the limit.
  (page/evaluate pg "(async () => {
                       const frame = () => new Promise(r => requestAnimationFrame(r));
                       await frame(); await frame();
                       await Promise.race([
                         Promise.all(document.getAnimations()
                           .filter(a => a.timeline === document.timeline && a.effect.getComputedTiming().endTime !== Infinity)
                           .map(a => a.finished.catch(() => null))),
                         new Promise(r => setTimeout(r, 1000))]);
                       return null; })()")
  (when (page/evaluate pg "typeof axe === 'undefined'")
    (page/evaluate pg @axe-source))
  (page/evaluate pg "axe.run(document, {resultTypes: ['violations']}).then(r => r.violations
                       .filter(v => v.impact === 'serious' || v.impact === 'critical')
                       .map(v => v.id + ': ' + v.nodes.slice(0, 3).map(n => n.target.join(' ') + ' (' + n.failureSummary + ')').join(', ')))"))

(defn goto!
  "Open `url`; throws when it did not open, so nobody looks at the page before it."
  [pg url]
  (ok! (page/navigate pg url))
  (ok! (page/wait-for-load-state pg)))

(defn overflow
  "How far the page, or the content area that scrolls on its own on a phone,
   is wider than the screen; at most 0 when nothing scrolls sideways."
  [pg]
  (page/evaluate pg "(() => { const c = document.querySelector('.admin-content');
                      return Math.max(document.documentElement.scrollWidth - window.innerWidth,
                                      c ? c.scrollWidth - c.clientWidth : 0); })()"))

(defn settle!
  "Wait until no htmx request or swap is under way."
  [pg]
  (ok! (fx/wait-for-js pg "!document.querySelector('.htmx-request, .htmx-swapping, .htmx-settling')"
                       {:timeout 10000.0 :polling 50.0})))

(defn picture!
  "Write a picture of the whole page to `file`. The admin scrolls inside
   .admin-content, where a full-page picture stops at the window's edge, so the
   window grows for the picture and goes back to `width` by 844."
  [pg file width]
  (let [hidden (page/evaluate pg "(() => { const c = document.querySelector('.admin-content');
                                    return c ? Math.max(0, c.scrollHeight - c.clientHeight) : 0; })()")]
    (page/set-viewport-size! pg width (+ 844 (long hidden)))
    (ok! (page/screenshot pg {:path (str file) :full-page true}))
    (page/set-viewport-size! pg width 844)))

(defn speak-dutch!
  "Set the signed-in user's language to Dutch."
  [pg]
  (goto! pg (admin/app-url "/web/profile"))
  (ok! (loc/click (page/locator pg "[hx-get*='preferences']")))
  (ok! (page/wait-for-selector pg "#language"))
  (ok! (loc/select-option (page/locator pg "#language") "nl"))
  (admin/after-swap! pg "#preferences-card"
                     #(ok! (loc/click (page/locator pg "form:has(#language) button[type='submit']")))))

(defn look!
  "Look at `path` in one `width` and `scheme`: writes the picture to `out-dir`
   and returns what is wrong, as strings. `errors` is an atom the page's
   listeners add to."
  [pg errors out-dir path width scheme]
  (reset! errors [])
  (page/set-viewport-size! pg width 844)
  (page/emulate-media! pg {:color-scheme scheme})
  (goto! pg (admin/app-url path))
  (let [axe    (serious-violations pg)
        wide   (overflow pg)
        file   (io/file out-dir (str (str/replace path #"[^A-Za-z0-9]+" "_") "-" width "-" (name scheme) ".png"))]
    (picture! pg file width)
    (concat @errors
            (map #(str "axe " %) axe)
            (when (pos? wide) [(str "scrolls " wide "px sideways")]))))

(defn -main [out-dir & args]
  (let [dutch?  (some #{"--nl"} args)
        paths   (remove #{"--nl"} args)
        out-dir (if dutch? (str out-dir "/nl") out-dir)
        seed    (reset/reset-db!)]
    (.mkdirs (io/file out-dir))
    (spel/with-testing-page [pg]
      (page/set-default-timeout! pg 10000.0)
      (admin/login-as-admin! pg seed)
      (when-not (str/includes? (page/url pg) "/web/admin")
        (throw (ex-info (str "Sign-in failed, still on " (page/url pg)) {:type :wagoe.e2e/no-sign-in})))
      (when dutch? (speak-dutch! pg))
      (let [errors (atom [])]
        (page/on-console pg #(when (= "error" (.type ^com.microsoft.playwright.ConsoleMessage %))
                               (swap! errors conj (str "console " (.text ^com.microsoft.playwright.ConsoleMessage %)))))
        (page/on-page-error pg #(swap! errors conj (str "script " %)))
        (page/on-response pg #(when (<= 400 (.status ^com.microsoft.playwright.Response %))
                                (swap! errors conj (str (.status ^com.microsoft.playwright.Response %) " " (.url ^com.microsoft.playwright.Response %)))))
        (doseq [path   paths
                :let   [path (str/replace path "<user>" (str (-> seed :user :id)))]
                width  [390 1440]
                scheme [:light :dark]
                :let   [wrong (look! pg errors out-dir path width scheme)]]
          (println path width (name scheme) (if (seq wrong) "" "ok"))
          (run! #(println "  " %) wrong))))
    (println "Pictures in" out-dir)
    (System/exit 0)))
