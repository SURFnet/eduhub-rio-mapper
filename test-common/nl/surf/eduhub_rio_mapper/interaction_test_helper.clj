;; This file is part of eduhub-rio-mapper
;;
;; Copyright (C) 2026 SURFnet B.V.
;;
;; This program is free software: you can redistribute it and/or
;; modify it under the terms of the GNU Affero General Public License
;; as published by the Free Software Foundation, either version 3 of
;; the License, or (at your option) any later version.
;;
;; This program is distributed in the hope that it will be useful, but
;; WITHOUT ANY WARRANTY; without even the implied warranty of
;; MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the GNU
;; Affero General Public License for more details.
;;
;; You should have received a copy of the GNU Affero General Public
;; License along with this program.  If not, see
;; <https://www.gnu.org/licenses/>.

(ns nl.surf.eduhub-rio-mapper.interaction-test-helper
  (:require [clj-http.client :as http]
            [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [is]]
            [nl.surf.eduhub-rio-mapper.remote-entities-helper :as remote]
            [nl.surf.eduhub-rio-mapper.rio.helper :as rio-helper]
            [nl.surf.eduhub-rio-mapper.rio.loader :as loader]
            [nl.surf.eduhub-rio-mapper.rio.mutator :as mutator]
            [nl.surf.eduhub-rio-mapper.specs.ooapi :as-alias ooapi]
            [nl.surf.eduhub-rio-mapper.specs.rio :as-alias rio]
            [nl.surf.eduhub-rio-mapper.utils.http-utils :as http-utils]
            [nl.surf.eduhub-rio-mapper.utils.xml-utils :as xml]
            [nl.surf.eduhub-rio-mapper.vcr-helper :as vcr])
  (:import [java.net URI]
           [org.w3c.dom Element]))

;;; VCR configuration

(defn- recording?
  "Return whether VCR is recording live traffic."
  []
  (= :record vcr/vcr-mode))

(defn- without-vcr
  "Turn off vcr and call the supplied function."
  [f]
  (binding [http-utils/*vcr* (fn [handler request] (handler request))]
    (f)))

;;; RIO relation reads

(defn- relation-snapshot
  "Read an education unit's accredited and mapper-managed RIO relations as separate sets."
  [getter institution-oin code]
  ;; The DOM response includes AFGELEID_VAN relations and rejects denied reads.
  (let [response (getter (assoc (loader/rio-relation-request code institution-oin) :response-type :dom))
        rows (xml/dom-descendants response loader/schema "gerelateerdeOpleidingseenheid")
        row (fn [node] (mapv (partial xml/dom-child-text node)
                             ["opleidingseenheidcode" "opleidingsrelatieBegindatum" "opleidingsrelatieEinddatum"]))
        {accredited true managed false} (group-by #(= "AFGELEID_VAN" (xml/dom-child-text % "opleidingsrelatiesoort")) rows)]
    {:accredited (set (map row accredited)) :managed (set (map row managed))}))

;;; Accredited parent preflight

(defn- unmet!
  "Throw an exception describing an unmet HoOpleiding prerequisite."
  [description data]
  (throw (ex-info (str "HoOpleiding prerequisite unmet: " description) data)))

(defn- await!
  "Try a function repeatedly until there is a truthy result. Fail after twenty attempts."
  [description predicate]
  (or (rio-helper/blocking-retry
       predicate
       {:rio-retry-attempts-seconds (repeat 19 1)}
       description)
      (unmet! description {})))

(defn- verify-parent
  "Verify that the institution can read an accredited, non-variant HoOpleiding and return its dates and relations."
  [getter institution-oin code]
  (when (str/blank? code)
    (unmet! "set HO_VARIANT_PARENT_CODE to an accredited RIO test parent" {}))
  (let [response (getter (loader/rio-entity-request :oe code institution-oin :dom))
        parent (first (xml/dom-child-elements response "hoOpleiding"))
        accredited (:accredited (relation-snapshot getter institution-oin code))
        valid-from (xml/dom-child-text parent "begindatum")]
    (when-not (and parent (= code (xml/dom-child-text parent "opleidingseenheidcode"))
                   (= "OPLEIDING" (xml/kenmerk-value parent loader/schema "soort" "kenmerkwaardeEnumeratiewaarde"))
                   (seq accredited) valid-from)
      (unmet! "selected code must be an accredited, non-variant HoOpleiding accessible to the test institution"
              {:parent-code code}))
    {:parent {:code code :valid-from valid-from :valid-to (xml/dom-child-text parent "einddatum")}
     :accredited accredited}))

(defn- with-parent-key!
  "Run f with a resolvable OOAPI UUID. Leave the test parent unlinked, even if it started linked."
  [{:keys [getter resolver link!]} institution-oin code f]
  (let [read-key #(loader/find-eigen-opleidingseenheid-sleutel code getter institution-oin)
        set-key! (fn [id]
                   ;; Both mapper versions implement unlink as a link with a nil ID.
                   (let [result (link! {::ooapi/type "education-specification" ::ooapi/id id
                                        ::rio/opleidingscode code :institution-oin institution-oin})]
                     (when-not (:success result)
                       (unmet! "changing the parent key failed" {:parent-code code :result result}))))
        existing (read-key)
        key (or existing (str (random-uuid)))]
    ;; OOAPI identities must be UUIDs; fail instead of replacing an existing key.
    (when-not (= key (some-> key parse-uuid str))
      (unmet! "existing key must be a lowercase OOAPI UUID; select another parent"
              {:parent-code code :key key}))
    (try
      (when-not existing
        (set-key! key))
      (await! "external key does not resolve to selected parent"
              #(and (= key (read-key)) (= code (resolver :oe key institution-oin))))
      (f key)
      (finally
        (when-let [current (read-key)]
          (when-not (= key current)
            (unmet! "parent key changed during recording; refusing to unlink it" {:parent-code code}))
          (set-key! nil))
        (await! "parent is still linked after recording"
                #(and (nil? (read-key)) (nil? (resolver :oe key institution-oin))))))))

(defn- remove-managed-relations!
  "Remove mapper-managed relations from the parent and verify that its accredited relations are preserved."
  [getter rio-config institution-oin code relation-mutation accredited]
  ;; The production getter excludes AFGELEID_VAN, so only mapper relations are removed.
  (doseq [relation (loader/load-relation-data getter code institution-oin)]
    (when-not (:goedgekeurd (mutator/mutate! (relation-mutation :delete institution-oin relation) rio-config))
      (unmet! "deleting a mapper relation failed" {:relation relation})))
  (await! "mapper relations remain on selected parent"
          #(empty? (:managed (relation-snapshot getter institution-oin code))))
  (when-not (= accredited (:accredited (relation-snapshot getter institution-oin code)))
    (unmet! "AFGELEID_VAN relations changed" {:parent-code code})))

;;; Scenario fixture and recording files

(defn- recordings-dir
  "Return the HoOpleiding variant cassette directory for the OOAPI version."
  [version]
  (str "test-" version "/fixtures/vcr/interaction"))

(defn- ooapi-entity-path
  "Build an OOAPI entity path from the fixture's collection name and mapped ID."
  [entity-name id]
  (str (first (str/split entity-name #"/" 2)) "/" id))

(defn- replace-validity-dates
  "Replace the validity fields in an OOAPI body, omitting dates supplied as nil."
  [body dates]
  (merge (dissoc body :validFrom :validTo) (into {} (remove (comp nil? val)) dates)))

(defn- update-json
  "Build a raw JSON body transform from a function on the parsed body."
  [f & args]
  (fn [raw]
    (json/write-str (apply f (json/read-str raw :key-fn keyword) args))))

(defn- reset-recordings!
  "Remove the existing cassette directory and its contents before recording."
  [directory]
  ;; Polling counts can differ between recordings, so remove old numbered files.
  (doseq [file (reverse (file-seq (io/file directory)))
          :when (.exists file)]
    (io/delete-file file)))

(defn- record-scenario! [version parent-name parent test-fn]
  (let [parent-path (ooapi-entity-path parent-name (:key parent))
        update-parent-dates (update-json replace-validity-dates
                                         {:validFrom (:valid-from parent)
                                          :validTo (:valid-to parent)})
        directory (recordings-dir version)
        parent-file (io/file directory "parent.edn")]
    (binding [remote/*identity-overrides* {parent-name (:key parent)}
              remote/*mapping-file* (str (io/file directory "mapping.edn"))
              remote/*object-transform*
              (fn [object]
                (if (= parent-path (:path object))
                  (update object :body update-parent-dates)
                  object))]
      (reset-recordings! directory)
      (io/make-parents parent-file)
      (spit parent-file (prn-str parent))
      (remote/remote-entities-fixture test-fn))))

(defn with-variant-scenario
  "Prepare the live recording fixture or run playback with network access disabled."
  [version parent-name make-live-context relation-mutation test-fn]
  (if (recording?)
    (without-vcr
      (fn []
        (let [{:keys [handlers rio-config institution-oin parent-code]} (make-live-context)
              getter (:getter handlers)
              {:keys [parent accredited]} (verify-parent getter institution-oin parent-code)]
          (with-parent-key! handlers institution-oin parent-code
            (fn [key]
              (remove-managed-relations! getter rio-config institution-oin parent-code relation-mutation accredited)
              (record-scenario! version parent-name (assoc parent :key key) test-fn))))))
    ;; All playback HTTP, including accidental calls outside the cassette, is forbidden.
    (with-redefs [http/request (fn [& _] (throw (ex-info "Network forbidden during Ho variant playback" {})))]
      (test-fn))))

;;; OOAPI entity updates

(defn- modify-ooapi-remote-entities!
  "During recording, transform raw OOAPI fixture bodies or delete their objects outside VCR, since the remote entities recordings are static."
  [mapping transformations]
  (when (recording?)
    (without-vcr
      #(let [objects (into {} (map (juxt :path identity)) (remote/remote-objects mapping))
             {:keys [container-name] :as config} (remote/config)
             info (remote/swift-auth-info config)]
         (doseq [[entity-name transform] transformations]
           (let [path (ooapi-entity-path entity-name (get mapping entity-name))
                 object (get objects path)]
             (when-not object
               (throw (ex-info "OOAPI entity fixture missing for update" {:path path})))
             (if (= :delete transform)
               (remote/os-delete-object info container-name object)
               (remote/os-put-object info container-name (update object :body transform)))))))))

(defn- set-ooapi-valid-date-range!
  "Replace OOAPI entity validity dates. An absent validTo removes the end date."
  [mapping updates]
  (modify-ooapi-remote-entities! mapping
                                 (update-vals updates #(update-json replace-validity-dates %))))

;;; Scenario setup

(defn- validate-scenario-identities!
  "Require distinct scenario IDs and a parent ID matching the prepared RIO key."
  [parent-key parent-id child-id child-program-id]
  (let [ids [parent-id child-id child-program-id]
        problem (cond
                  (not= parent-key parent-id) "Parent identity must match prepared key"
                  (not-every? seq ids) "Scenario identities must be present"
                  (not (apply distinct? ids)) "Scenario identities must be distinct")]
    (when problem
      (throw (ex-info problem {:parent-key parent-key
                               :parent-id parent-id
                               :child-id child-id
                               :child-program-id child-program-id})))))

(defn- run-delete-with-retry!
  "Retry a deletion up to five attempts while RIO reports that references remain."
  [run-once!]
  ;; P01810 means RIO still sees references to the education unit being deleted.
  ;; Earlier deletions can take time to appear in RIO.
  (loop [remaining 5]
    (let [result (run-once!)]
      (if (and (> remaining 1)
               (str/includes? (or (get-in result [:errors :message]) "") "P01810"))
        (do
          (when (recording?) (Thread/sleep 1000))
          (recur (dec remaining)))
        result))))

(defn- prepare-scenario
  "Assemble the fixture IDs, cassette steps, and RIO operations for the variant scenario."
  [{:keys [version job-runner parent-name child-name child-program-name oe-type
           load-ooapi relation-mutations]
    {:keys [getter resolver] :as handlers} :handlers
    {:keys [institution-oin institution-schac-home] :as client} :client
    {:keys [gateway-root-url gateway-credentials] :as config} :config
    :as options}]
  (let [directory (recordings-dir version)
        parent (rio-helper/edn-read-file (io/file directory "parent.edn"))
        mapping (rio-helper/edn-read-file (io/file directory "mapping.edn"))
        parent-id (get mapping parent-name)
        child-id (get mapping child-name)
        child-program-id (get mapping child-program-name)
        ;; Playback looks up step directories by name because an earlier failure
        ;; can give a cleanup step a lower number than it had during recording.
        cassette (vcr/make-vcr {:match-step-name? true})
        step-number (volatile! 0)
        created (atom #{})]
    (validate-scenario-identities! (:key parent) parent-id child-id child-program-id)
    (letfn [(relation-diff [id known-code]
              (let [entity (load-ooapi {::ooapi/type oe-type
                                        ::ooapi/id id
                                        :institution-schac-home institution-schac-home
                                        :config config})
                    entity (cond-> entity known-code (assoc ::rio/opleidingscode known-code))]
                (relation-mutations entity client handlers)))
            (run-job-once! [type id action]
              (job-runner handlers
                          (merge client
                                 {::ooapi/id id
                                  ::ooapi/type type
                                  ::ooapi/root-url gateway-root-url
                                  :gateway-credentials gateway-credentials
                                  :action action})
                          true))
            (require-successful-job! [type id action]
              (let [result (if (= "delete" action)
                             (run-delete-with-retry! #(run-job-once! type id action))
                             (run-job-once! type id action))]
                (when-not (:goedgekeurd result)
                  (throw (ex-info "Ho variant scenario job failed" {:result (dissoc result :http-messages) :id id :action action})))
                (swap! created (if (= "upsert" action) conj disj) id)
                result))
            (step [step-name f]
              (binding [http-utils/*vcr* (cassette directory (vswap! step-number inc) step-name)]
                (f)))
            (load! [type code]
              (getter (loader/rio-entity-request type code institution-oin :dom)))
            (load-ho-opleiding [code]
              (first (xml/dom-child-elements (load! :oe code) "hoOpleiding")))
            (load-offered-programme [code]
              (first (xml/dom-child-elements (load! :ao code) "aangebodenHOOpleiding")))
            (resolve-variant-code []
              (resolver :oe child-id institution-oin))
            (resolve-offered-code []
              (resolver :ao child-program-id institution-oin))
            (find-variant-key [code]
              (loader/find-eigen-opleidingseenheid-sleutel code getter institution-oin))
            (variant-relations [code]
              (loader/load-relation-data getter code institution-oin))
            (upsert-variant! []
              (require-successful-job! oe-type child-id "upsert"))]
      (merge options
             {:parent parent
              :mapping mapping
              :child-id child-id
              :child-program-id child-program-id
              :institution-oin institution-oin
              :institution-schac-home institution-schac-home
              :created created
              :relation-diff relation-diff
              :run-job-once! run-job-once!
              :require-successful-job! require-successful-job!
              :step step
              :load-ho-opleiding load-ho-opleiding
              :load-offered-programme load-offered-programme
              :resolve-variant-code resolve-variant-code
              :resolve-offered-code resolve-offered-code
              :find-variant-key find-variant-key
              :variant-relations variant-relations
              :upsert-variant! upsert-variant!}))))

;;; HTTP capture and SOAP inspection

(defn- xml-text
  "Read the text of the first matching SOAP descendant in any namespace."
  [element tag]
  (some-> (xml/get-in-dom element "*" [tag]) .getTextContent))

(defn- relation-write
  "Extract the action, endpoints, and validity dates from a RIO relation mutation."
  [{request :req}]
  (let [action (vcr/soap-action request)]
    (when (#{"aanleveren_opleidingsrelatie" "verwijderen_opleidingsrelatie"} action)
      (let [element (.getDocumentElement (xml/str->dom (:body request)))]
        {:action action
         :opleidingseenheidcodes (into #{} (map #(.getTextContent ^Element %))
                                      (xml/dom-descendants element "*" "opleidingseenheidcode"))
         :valid-from (xml-text element "begindatum")
         :valid-to (xml-text element "einddatum")}))))

(defn- rio-write-action
  "Return the SOAP action for a RIO submission or deletion."
  [{request :req}]
  (when-let [action (vcr/soap-action request)]
    (when (or (str/starts-with? action "aanleveren_")
              (str/starts-with? action "verwijderen_"))
      action)))

(defn- xml-response-identity
  "Extract the sender, external key, and education unit code from a SOAP body."
  [body]
  (let [element (.getDocumentElement (xml/str->dom body))]
    {:sender (xml-text element "verzendendeInstantie")
     :key (xml-text element "eigenOpleidingseenheidSleutel")
     :code (xml-text element "opleidingseenheidcode")}))

(defn- parent-loading-exchange
  "Summarize an OOAPI read or RIO SOAP exchange for parent-loading assertions."
  [{request :req response :res}]
  (if (= :get (:method request))
    {:operation :ooapi
     :path (.getPath (URI. (:url request)))
     :route (get-in request [:headers "X-Route"])}
    (let [action (vcr/soap-action request)
          {:keys [sender key code]} (xml-response-identity (:body request))]
      (case action
        "opvragen_rioIdentificatiecode"
        {:operation :resolve :sender sender :key key :resolved-code (some-> response :body xml-response-identity :code)}
        "opvragen_opleidingsrelatiesBijOpleidingseenheid"
        {:operation :relations :sender sender :code code}
        {:operation action}))))

;;; Variant and offering assertions

;; Keep these dates in sync with validFrom and validTo in the v5 ho-variant-child.json
;; and v6 specification-ho-variant-child.json fixtures.
(def ^:private initial-variant-dates {:validFrom "2016-12-16" :validTo "2025-04-25"})
(def ^:private changed-variant-dates {:validFrom "2017-01-01" :validTo "2024-04-25"})

(defn- expected-variant-relation
  "Build the expected parent relation using the intersection of the parent and variant validity dates."
  [parent code {:keys [validFrom validTo]}]
  {:opleidingseenheidcodes #{(:code parent) code}
   :valid-from (last (sort [(:valid-from parent) validFrom]))
   :valid-to (first (sort (keep identity [(:valid-to parent) validTo])))})

(defn- assert-initial-variant
  "Verify the inserted variant's identity and relation, then return its code and relations."
  [{:keys [parent child-id load-ho-opleiding resolve-variant-code find-variant-key variant-relations]}]
  (let [code (resolve-variant-code)
        entity (load-ho-opleiding code)
        actual-relations (variant-relations code)]
    (is (some? entity))
    (is (= code (xml/dom-child-text entity "opleidingseenheidcode")))
    (is (= "VARIANT" (xml/kenmerk-value entity loader/schema "soort" "kenmerkwaardeEnumeratiewaarde")))
    (is (= child-id (find-variant-key code)))
    (is (= [(expected-variant-relation parent code initial-variant-dates)]
           actual-relations))
    {:variant-code code :initial-relations actual-relations}))

(defn- assert-unchanged-variant-upsert!
  "Verify that upserting an unchanged variant retains its code and issues no relation writes."
  [{:keys [variant-code upsert-variant!]}]
  (let [{:keys [opleidingscode http-messages]} (upsert-variant!)
        writes (into [] (keep relation-write) http-messages)]
    (is (= variant-code opleidingscode))
    (is (empty? writes)
        (str "Unchanged variant must not insert or delete relations: " writes))))

(defn- assert-changed-validity-upsert!
  "Verify that a validity change deletes the old relation before inserting the expected replacement."
  [{:keys [variant-code initial-relations upsert-variant!]} expected-relation]
  (let [{:keys [opleidingscode http-messages]} (upsert-variant!)
        writes (into [] (keep relation-write) http-messages)]
    (is (= variant-code opleidingscode))
    (is (= [(assoc (first initial-relations)
                   :action "verwijderen_opleidingsrelatie" :valid-to nil)
            (assoc expected-relation :action "aanleveren_opleidingsrelatie")]
           writes)
        "Delete the old relation before inserting its replacement, with exact endpoints and dates")))

(defn- assert-variant-validity
  "Verify the variant's RIO code, validity dates, and sole parent relation."
  [{:keys [variant-code load-ho-opleiding resolve-variant-code variant-relations]}
   {:keys [validFrom validTo]} expected-relation relation-message]
  (let [code (resolve-variant-code)
        entity (load-ho-opleiding code)]
    (is (= variant-code code))
    (is (= validFrom (xml/dom-child-text entity "begindatum")))
    (is (= validTo (xml/dom-child-text entity "einddatum")))
    (is (= [expected-relation] (variant-relations code)) relation-message)))

(defn- assert-offered
  "Verify that the offered programme resolves and references the variant's education unit code."
  [{:keys [variant-code resolve-offered-code load-offered-programme]}]
  (let [code (resolve-offered-code)
        entity (load-offered-programme code)]
    (is (some? entity))
    (is (= code (xml/dom-child-text entity "aangebodenOpleidingCode")))
    (is (= variant-code (xml/dom-child-text entity "opleidingseenheidcode")))))

;;; Validity intersection cases

(def ^:private validity-intersection-cases
  [{:name "parent-bounds"
    :parent {:validFrom "2018-01-01" :validTo "2023-12-31"}
    :child {:validFrom "2017-01-01" :validTo "2024-04-25"}
    :expected {:valid-from "2018-01-01" :valid-to "2023-12-31"}}
   {:name "child-bounds"
    :parent {:validFrom "2018-01-01" :validTo "2023-12-31"}
    :child {:validFrom "2018-06-01" :validTo "2022-12-31"}
    :expected {:valid-from "2018-06-01" :valid-to "2022-12-31"}}
   {:name "child-open-end"
    :parent {:validFrom "2018-01-01" :validTo "2023-12-31"}
    :child {:validFrom "2018-06-01"}
    :expected {:valid-from "2018-06-01" :valid-to "2023-12-31"}}
   {:name "parent-open-end"
    :parent {:validFrom "2018-01-01"}
    :child {:validFrom "2018-06-01" :validTo "2022-12-31"}
    :expected {:valid-from "2018-06-01" :valid-to "2022-12-31"}}
   {:name "both-open-end"
    :parent {:validFrom "2018-01-01"}
    :child {:validFrom "2018-06-01"}
    :check-parent-dates? true
    :expected {:valid-from "2018-06-01" :valid-to nil}}])

(defn- run-validity-intersections!
  "Exercise bounded and open-ended validity intersections between the parent and variant."
  [{:keys [parent parent-name child-name mapping variant-code step
           load-ho-opleiding upsert-variant! ooapi-date]
    :as scenario}]
  (let [input-dates #(update-vals % ooapi-date)]
    (doseq [{:keys [expected check-parent-dates?] case-name :name :as intersection} validity-intersection-cases]
      (let [child-dates (:child intersection)
            expected-relation (assoc expected :opleidingseenheidcodes #{(:code parent) variant-code})]
        ;; Only the OOAPI representation is narrowed; never upsert the accredited parent.
        (set-ooapi-valid-date-range! mapping {parent-name (input-dates (:parent intersection))
                                      child-name (input-dates child-dates)})
        (step (str "upsert-intersection-" case-name)
              #(is (= variant-code (:opleidingscode (upsert-variant!)))))
        (step (str "assert-intersection-" case-name)
              #(do
                 (assert-variant-validity scenario child-dates expected-relation
                                          (str case-name ": exactly one relation with the expected validity intersection"))
                 (when check-parent-dates?
                   (let [accredited (load-ho-opleiding (:code parent))]
                     (is (= (:valid-from parent) (xml/dom-child-text accredited "begindatum")))
                     (is (= (:valid-to parent) (xml/dom-child-text accredited "einddatum")))))))))))

;;; Parent loading and failure cases

(defn- run-parent-loading!
  "Verify parent loading through the production relation handler with and without a known child RIO code."
  [{:keys [parent parent-name child-name child-id variant-code institution-oin
           institution-schac-home relation-diff step]}]
  (let [ooapi-read (fn [entity-name id]
                     {:operation :ooapi
                      :path (str "/" (ooapi-entity-path entity-name id))
                      :route (str "endpoint=" institution-schac-home)})
        child-resolution {:operation :resolve :sender institution-oin :key child-id :resolved-code variant-code}
        parent-resolution {:operation :resolve :sender institution-oin :key (:key parent) :resolved-code (:code parent)}
        relation-read {:operation :relations :sender institution-oin :code variant-code}]
    (doseq [[step-name known-code] [["load-and-resolve-parent" nil]
                                   ["reuse-known-child-code" variant-code]]]
      (step step-name
            (fn []
              (binding [http-utils/*http-messages* (atom [])]
                (is (= {:missing #{} :superfluous #{}} (relation-diff child-id known-code))
                    "Loaded parent resolves to the existing relation's exact endpoint")
                (is (= (cond-> [(ooapi-read child-name child-id)]
                         (nil? known-code) (conj child-resolution)
                         :always (into [relation-read (ooapi-read parent-name (:key parent)) parent-resolution]))
                       (mapv parent-loading-exchange @http-utils/*http-messages*))
                    (str step-name ": exact OOAPI identities, institution context and resolution calls"))))))))

(defn- unavailable-parent-cases
  "Define fixture changes and expected errors for missing, unresolved, and unreadable parents."
  [parent-id unresolved-id reset-parent-dates]
  [{:name "missing-parent-ooapi" :variant-of parent-id :parent-transform :delete
    :reason "missing-ooapi-parent" :phase :prune-relations :retryable? false}
   {:name "unresolved-parent" :variant-of unresolved-id :parent-transform reset-parent-dates
    :reason "unresolved-parent" :phase :resolving :retryable? false}
   {:name "failed-parent-read" :variant-of parent-id :parent-transform (constantly "not-json")
    :reason "parent-read-failed" :phase :prune-relations :retryable? true}])

(defn- child-body-transform
  "Build a raw JSON transform that changes the variant's parent and validity dates."
  [set-variant-parent variant-of dates]
  (update-json #(set-variant-parent (replace-validity-dates % dates) variant-of)))

(defn- variant-snapshot
  "Read the current variant validity dates and relations for comparison after an upsert."
  [{:keys [variant-code load-ho-opleiding variant-relations]}]
  (let [entity (load-ho-opleiding variant-code)]
    {:valid-from (xml/dom-child-text entity "begindatum")
     :valid-to (xml/dom-child-text entity "einddatum")
     :relations (variant-relations variant-code)}))

(defn- assert-parent-rejection!
  "Verify that an unavailable parent produces the expected error and leaves RIO untouched."
  [{:keys [oe-type child-id run-job-once!] :as scenario} before
   {:keys [variant-of reason phase retryable?]}]
  (let [{:keys [errors http-messages]} (run-job-once! oe-type child-id "upsert")
        writes (into [] (keep rio-write-action) http-messages)]
    (is (= (str "Cannot reconcile variant relations: parent " variant-of " is unavailable (" reason ")")
           (:message errors)))
    (is (= phase (:phase errors)))
    (is (= retryable? (:retryable? errors)))
    (is (empty? writes) (str "Unavailable parent must cause no RIO mutations: " writes))
    (is (= before (variant-snapshot scenario))
        "Failed reconciliation preserves the variant and its exact existing relation")))

(defn- run-unavailable-parent!
  "Exercise unavailable-parent cases and restore the OOAPI fixtures afterward."
  [{:keys [parent parent-name child-name unresolved-parent-name mapping set-variant-parent step] :as scenario}]
  (let [parent-id (:key parent)
        unresolved-id (get mapping unresolved-parent-name)
        {parent-dates :parent child-dates :child} (peek validity-intersection-cases)
        reset-parent-dates (update-json replace-validity-dates parent-dates)
        cases (unavailable-parent-cases parent-id unresolved-id reset-parent-dates)
        before (step "snapshot-before-unavailable-parent" #(variant-snapshot scenario))]
    (try
      (doseq [{:keys [variant-of parent-transform] case-name :name :as failure} cases]
        ;; These dates require pruning the old relation if parent validation is bypassed.
        (modify-ooapi-remote-entities! mapping
                              {parent-name parent-transform
                               child-name (child-body-transform set-variant-parent variant-of
                                                                {:validFrom "2019-01-01" :validTo "2021-12-31"})})
        (step (str "reject-" case-name) #(assert-parent-rejection! scenario before failure)))
      (finally
        (modify-ooapi-remote-entities! mapping
                              {parent-name reset-parent-dates
                               child-name (child-body-transform set-variant-parent parent-id child-dates)})))))

(defn- check-invalid-parent-dates!
  "Replay an upsert with only the parent's dates changed, without touching live fixtures."
  [{:keys [parent institution-schac-home oe-type child-id step run-job-once!]}]
  (doseq [[step-name dates message]
          [["upsert-changed-validity" {:validFrom "not-a-date"} "invalid validFrom"]
           ["upsert-changed-validity" {:validFrom "2002-09-01" :validTo 42} "invalid validTo"]
           ["upsert-changed-validity" {:validFrom "2002-09-01" :validTo "2023-02-29"} "invalid validTo"]
           ["upsert-changed-validity" {:validFrom "2024-04-25"} "do not overlap"]
           ["upsert-unchanged-variant" {:validFrom "2026-01-01"} "do not overlap"]
           ["insert-variant" {:validFrom "2026-01-01"} "do not overlap"]]]
    (step step-name
          (fn []
            (let [play http-utils/*vcr*
                  alter-parent (update-json update-in [:responses (keyword institution-schac-home)]
                                            replace-validity-dates dates)
                  {:keys [errors http-messages]}
                  (binding [http-utils/*vcr*
                            (fn [handler request]
                              (let [response (play handler request)]
                                (if (and (= :get (:method request))
                                         (str/includes? (:url request) (:key parent)))
                                  (update response :body alter-parent)
                                  response)))]
                    (run-job-once! oe-type child-id "upsert"))]
              (is (= :prune-relations (:phase errors)))
              (is (false? (:retryable? errors)))
              (is (str/includes? (or (:message errors) "") message) (str errors))
              (is (empty? (keep rio-write-action http-messages))))))))

;;; Scenario execution and cleanup

(defn- run-scenario-steps!
  "Run the recorded steps for variant creation, relation reconciliation, and offering creation."
  [{:keys [parent mapping child-name child-program-id ao-type require-successful-job! step
           upsert-variant! resolve-variant-code variant-relations]
    :as scenario}]
  (step "insert-variant" #(is (:opleidingscode (upsert-variant!))))
  (let [{:keys [variant-code initial-relations] :as initial-variant}
        (step "assert-variant" #(assert-initial-variant scenario))
        scenario (merge scenario initial-variant)
        expected-relation (expected-variant-relation parent variant-code changed-variant-dates)]
    (step "upsert-unchanged-variant" #(assert-unchanged-variant-upsert! scenario))
    (step "assert-unchanged-variant"
          #(do
             (is (= variant-code (resolve-variant-code)))
             (is (= initial-relations (variant-relations variant-code))
                 "Unchanged variant retains exactly the same parent relation and validity dates")))

    ;; ObjectStore setup is unrecorded and skipped entirely during playback.
    (set-ooapi-valid-date-range! mapping {child-name changed-variant-dates})
    (is (not= (:valid-from (first initial-relations)) (:valid-from expected-relation))
        "Selected parent must allow the variant relation's start date to change")
    (is (not= (:valid-to (first initial-relations)) (:valid-to expected-relation))
        "Selected parent must allow the variant relation's end date to change")
    (step "upsert-changed-validity" #(assert-changed-validity-upsert! scenario expected-relation))
    (step "assert-changed-validity"
          #(assert-variant-validity scenario changed-variant-dates expected-relation
                                    "Exactly one relation remains, with the updated validity dates"))

    (run-validity-intersections! scenario)
    (run-parent-loading! scenario)
    (run-unavailable-parent! scenario)
    (step "insert-offered" #(require-successful-job! ao-type child-program-id "upsert"))
    (step "assert-offered" #(assert-offered scenario))))

(defn- cleanup-scenario!
  "Delete the scenario's created offering before deleting its variant."
  [{:keys [created child-program-id child-id ao-type oe-type require-successful-job! step]}]
  ;; The outer recording fixture unlinks the accredited parent after these deletes.
  (try
    (when (@created child-program-id)
      (step "delete-offered" #(require-successful-job! ao-type child-program-id "delete")))
    (finally
      (when (@created child-id)
        (step "delete-variant" #(require-successful-job! oe-type child-id "delete"))))))

(defn run-scenario!
  "Set up and execute the accredited-parent variant scenario and clean up its created entities."
  [options]
  (let [scenario (prepare-scenario options)]
    (when-not (recording?)
      (check-invalid-parent-dates! scenario))
    (try
      (run-scenario-steps! scenario)
      (finally
        (cleanup-scenario! scenario)))))
