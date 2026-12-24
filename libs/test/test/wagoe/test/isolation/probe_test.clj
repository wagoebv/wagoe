(ns wagoe.test.isolation.probe-test
  (:require [clojure.test :refer [deftest is]]
            [wagoe.test.isolation.probe :as probe]))

(deftest ^:unit what-a-page-offers
  (is (= [{:path "/p/1" :query {} :method :post :body {"name" "x" "size" "2" "on" "on" "note" "a & b"} :as :form}
          {:path "/p" :query {"page" "2"} :method :get}
          {:path "/p/1" :query {} :method :delete :body {} :as :form}]
         (probe/offered
          (str "<form method=\"post\" action=\"/p/1\"><input name=\"name\" value=\"x\"><input name=\"off\" disabled>"
               "<select name=\"size\"><option value=\"1\"><option value=\"2\" selected></select>"
               "<input type=\"checkbox\" name=\"on\"><textarea name=\"note\">a &amp; b</textarea></form>"
               "<a href=\"/p?page=2\">next</a><a href=\"https://elsewhere\">out</a><button hx-delete=\"/p/1\">x</button>")))))

(deftest ^:unit a-route-is-filled-in
  (is (= ["id" "path"] (probe/path-params "/x/:id/{*path}")))
  (is (= "/x/a%20b/c/d" (probe/fill "/x/:id/{*path}" {"id" "a b" "path" "c/d"}))))

(deftest ^:unit a-schema-gets-a-value
  (is (= {"name" "alpha" "size" 3 "mode" "fast"}
         (probe/sample {"name" "alpha"} [:map [:name :string] [:size [:int {:min 3}]] [:mode [:enum :fast :slow]] [:note {:optional true} :string]]))))

(deftest ^:unit every-way-to-name-the-other
  (let [attacks (probe/attacks {:counterparts {"id-a" "id-b" "alpha" "bravo"} :columns {"email" ["b@b"]}
                                :tenants ["ta" "tb"] :header "x-tenant-id"}
                               {:method :put :path "/p/id-a" :body {"name" "alpha" "email" "a@a"}})
        has?    (fn [part] (some #(= part (select-keys % (keys part))) attacks))]
    (is (has? {:aim :own :path "/p/id-a"}))
    (is (has? {:aim :named :path "/p/id-b" :body {"name" "alpha" "email" "a@a"}}))
    (is (has? {:aim :named :path "/p/id-a" :body {"name" "bravo" "email" "a@a"}}))
    (is (has? {:aim :named :path "/p/id-b" :body {"name" "bravo" "email" "a@a"}}))
    (is (has? {:aim :named :path "/p/id-a" :body {"name" "alpha" "email" "b@b"}}) "an email that is taken there")
    (is (has? {:aim :header :path "/p/id-a" :headers {"x-tenant-id" "tb"}}))
    (is (some #(= "tb" (get-in % [:body "tenant-id"])) attacks))))

(deftest ^:unit a-refusal-says-what-to-send
  (let [probe    {:method :post :path "/api/v1/invoices" :body {} :as :json}
        refusal  {"error" {"type" "validation-error" "details" {"errors" {"number" ["missing required key"] "amount" ["should be a number"]
                                                                          "tenant-id" ["missing required key"]}}}}]
    (is (= {"number" "prove number" "amount" 1.5 "tenant-id" "t-1"}
           (:body (probe/corrected {"tenant-id" "t-1"} probe refusal))))
    (is (nil? (probe/corrected {} probe {"error" {"type" "forbidden"}})))))

(deftest ^:unit one-child-names-the-other-below-a-parent-of-ours
  (let [attacks (probe/attacks {:counterparts {"ta" "tb"} :columns {} :tenants ["ta" "tb"] :header "x-tenant-id"}
                               {:method :post :path "/p" :body {"tenant-id" "ta" "children" {"lines" [{"tenant-id" "ta"}]}}})]
    (is (some #(= {"tenant-id" "ta" "children" {"lines" [{"tenant-id" "tb"}]}} (:body %)) attacks))))

(deftest ^:unit work-names-the-other-too
  (let [work {:name "index" :with {:id "id-a"}}]
    (is (= [(assoc work :aim :own) (assoc work :aim :named :with {:id "id-b"})]
           (probe/work-attacks {:counterparts {"id-a" "id-b" "x-a" "x-b"}} work)))
    (is (= [{:name "sweep"}] (probe/work-attacks {:counterparts {"id-a" "id-b"}} {:name "sweep"})) "work that names nothing is itself")))
