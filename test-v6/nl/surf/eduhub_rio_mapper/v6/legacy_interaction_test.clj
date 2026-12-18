;; This file is part of eduhub-rio-mapper
;;
;; Copyright (C) 2022 SURFnet B.V.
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

;; The upsert/delete scenario uses fixed recordings. The lookup tests can also record.

(ns nl.surf.eduhub-rio-mapper.v6.legacy-interaction-test
  (:require
   [clojure.test :refer :all]
   [environ.core :refer [env]]
   [nl.surf.eduhub-rio-mapper.clients-info :as clients-info]
   [nl.surf.eduhub-rio-mapper.remote-entities-helper :refer [remote-entities-fixture]]
   [nl.surf.eduhub-rio-mapper.rio.helper :as rio.helper]
   [nl.surf.eduhub-rio-mapper.rio.loader :as rio.loader]
   [nl.surf.eduhub-rio-mapper.specs.ooapi :as ooapi]
   [nl.surf.eduhub-rio-mapper.specs.rio :as rio]
   [nl.surf.eduhub-rio-mapper.utils.http-utils :as http-utils]
   [nl.surf.eduhub-rio-mapper.v6.commands.processing :as processing]
   [nl.surf.eduhub-rio-mapper.v6.config :as config]
   [nl.surf.eduhub-rio-mapper.v6.job :as job]
   [nl.surf.eduhub-rio-mapper.v6.ooapi.loader :as ooapi.loader]
   [nl.surf.eduhub-rio-mapper.v6.test-helper :as helper]
   [nl.surf.eduhub-rio-mapper.vcr-helper :as vcr.helper])
  (:import [clojure.lang ExceptionInfo]
           [java.net URI]))

(when (= :record vcr.helper/vcr-mode)
  (use-fixtures :once remote-entities-fixture))

(defn- load-relations [getter client-info code]
  {:pre [(some? code)
         (string? code)]}
  (getter {::rio/type           "opleidingsrelatiesBijOpleidingseenheid"
           :institution-oin     (:institution-oin client-info)
           ::rio/opleidingscode code}))

(def name-of-ootype
  {:course  "course"
   :programme "programme"})

(defn- make-runner [handlers client-info config http-logging-enabled]
  (fn run [ootype id action]
    {:pre [id (not= "" id)]}
    ;; id is atom for relations, UUID otherwise

    (if (= ootype :relation)
      (do
        (assert @id)
        (load-relations (:getter handlers) client-info @id))

      (job/run! handlers
                (merge client-info
                       {::ooapi/id   (str id)
                        ::ooapi/type (name-of-ootype ootype)
                        ::ooapi/root-url (:gateway-root-url config)
                        :gateway-credentials (:gateway-credentials config)
                        :action      action})
                http-logging-enabled))))

(defn- entity-name-to-id [name]
  (vcr.helper/entity-name-to-id name :v6))

(deftest ooapi-v6-request-uses-accept-header-consumer
  (let [sent-request (atom nil)
        handler      (ooapi.loader/wrap-ooapi-request->ring-request
                      (fn [request]
                        (reset! sent-request request)
                        {:body :ok}))]
    (is (= :ok
           (handler {::ooapi/root-url (URI. "https://gateway.test/")
                     ::ooapi/type     "course-offerings"
                     ::ooapi/id       "course-id"
                     :institution-schac-home "demo.test"
                     :page 2})))
    (is (= "https://gateway.test/courses/course-id/course-offerings?pageSize=250&pageNumber=2"
           (:url @sent-request)))
    (is (= "application/vnd.oeapi+json;version=6.0;consumer=rio;consumer-version=6.0"
           (get-in @sent-request [:headers "Accept"])))))

;; The recorded lifecycle inserts an unlinked HoOpleiding.
(deftest ^:vcr interaction-test
  (is true) ;; deftest must contain at least 1 test.
  (when (and (= :playback vcr.helper/vcr-mode)
             (not (Boolean/parseBoolean (env :feature-block-hoopleiding-insert))))
    (let [vcr                  (vcr.helper/make-vcr)
          config               (assoc-in (helper/make-test-config) [:rio-config :rio-retry-attempts-seconds] [1 1 1 1])
          mapping              (rio.helper/edn-read-file "test-v6/fixtures/vcr/legacy-interaction/mapping.edn")
          client-info          (clients-info/client-info (:clients config) "rio-mapper-dev.jomco.nl")
          handlers             (processing/make-handlers config)
          prgspec-parent-id    (get mapping "programmes/specification-interaction-prgspec-parent")
          prgspec-child-id     (get mapping "programmes/specification-interaction-prgspec-child")
          program-id           (get mapping "programmes/interaction-programme-some")

          runner               (make-runner handlers client-info config false)
          code                 (atom nil) ; During the tests we'll learn which opleidingscode we should use.

          missing-parent? #(= (get-in % [:errors :message])
                              (str "No 'opleidingseenheid' found in RIO with eigensleutel: " prgspec-parent-id))
          commands [[1 "upsert" :programme :oe prgspec-parent-id :goedgekeurd]
                    [2 "upsert" :programme :oe prgspec-child-id :goedgekeurd]
                    [3 "get" :relation nil code identity]
                    [4 "delete" :programme :oe prgspec-child-id :goedgekeurd]
                    [5 "get" :relation nil code nil?]
                    [6 "upsert" :programme :ao program-id :goedgekeurd]
                    [7 "delete" :programme :ao program-id :goedgekeurd]
                    [8 "delete" :programme :oe prgspec-parent-id :goedgekeurd]
                    [9 "upsert" :programme :ao program-id missing-parent?]]]
      (doseq [[idx action ootype rio-type id pred?] commands]
        (testing (str "Command " idx " " action " " id)
          (binding [http-utils/*vcr* (vcr "test-v6/fixtures/vcr/legacy-interaction" idx (str action "-" (name ootype)))]
            (let [result (runner ootype id action)
                  oplcode (:opleidingscode result)]
              (when (and (= "upsert" action) (= :oe rio-type))
                (is (some? oplcode) (prn-str result)))
              (when oplcode
                (swap! code #(or % oplcode)))
              (is (nil? (:http-messages result)))
              (is (pred? result) (str action "-" (name ootype) " " idx)))))))))

;; This just does a lookup of an existing RIO opleidingseenheid
(deftest ^:vcr opleidingseenheid-finder-test
  (let [vcr                 (vcr.helper/make-vcr)
        config              (if (= vcr.helper/vcr-mode :record)
                              (config/make-config env)
                              (helper/make-test-config))
        client-info         (clients-info/client-info (:clients config) "rio-mapper-dev.jomco.nl")
        rio-config           (:rio-config config)
        handlers             (processing/make-handlers {:rio-config rio-config
                                                        :gateway-root-url (:gateway-root-url config)
                                                        :gateway-credentials (:gateway-credentials config)})]

    (binding [http-utils/*vcr* (vcr "test-v6/fixtures/vcr/opleenh-finder" 1 "finder")]
      (let [result (rio.loader/opleidingeenheid-exists? "1010O3664" (:getter handlers) (:institution-oin client-info))]
        (is (true? result))))))

(deftest ^:vcr aangeboden-finder-test
  (let [vcr                  (vcr.helper/make-vcr)
        config               (if (= vcr.helper/vcr-mode :record)
                               (config/make-config env)
                               (helper/make-test-config))
        client-info          (clients-info/client-info (:clients config) "rio-mapper-dev.jomco.nl")
        rio-config           (:rio-config config)
        handlers             (processing/make-handlers {:rio-config rio-config
                                                        :gateway-root-url (:gateway-root-url config)
                                                        :gateway-credentials (:gateway-credentials config)})
        getter (:getter handlers)]
    (testing "found aangeboden opleiding"
      (binding [http-utils/*vcr* (vcr "test-v6/fixtures/vcr/aangeboden-finder-test" 1 "finder")]
        (let [result (rio.loader/aangeboden-opleiding-exists? "bd6cb46b-3f4e-49c2-a1f7-e24ae82b0672" getter (:institution-oin client-info))]
          (is (true? result)))))
    (testing "did not find aangeboden opleiding"
      (binding [http-utils/*vcr* (vcr "test-v6/fixtures/vcr/aangeboden-finder-test" 2 "finder")]
        (let [result (rio.loader/aangeboden-opleiding-exists? "bbbbbbbb-3f4e-49c2-a1f7-e24ae82b0673" getter (:institution-oin client-info))]
          (is (false? result)))))))

(deftest ^:vcr test-ooapi-loader
  (let [vcr          (vcr.helper/make-vcr)
        config       (if (= vcr.helper/vcr-mode :record)
                       (config/make-config env)
                       (helper/make-test-config))
        client-info  (clients-info/client-info (:clients config) "rio-mapper-dev.jomco.nl")]
    (testing "programme"
      (let [request      {::ooapi/root-url (URI. "https://rio-mapper-dev.jomco.nl/")
                          ::ooapi/type     "programme"
                          ::ooapi/id       (entity-name-to-id "programmes/v5-program")
                          :gateway-credentials (:gateway-credentials config)}]
        (binding [http-utils/*vcr* (vcr "test-v6/fixtures/vcr/ooapi-loader" 2 "programme")]
          (let [ex (is (thrown? ExceptionInfo (ooapi.loader/ooapi-http-loader (merge request client-info {:config config}))))]
            (is (= {:issue "schema-validation-error"
                    :canonical-schema-path ["components" "schemas" "ProgrammeId" "required"]}
                   (select-keys (first (:issues (ex-data ex)))
                                [:issue :canonical-schema-path])))))))

    (testing "offerings"
      (let [request {::ooapi/root-url (URI. "https://rio-mapper-dev.jomco.nl/")
                     ::ooapi/type     "programme-offerings"
                     ::ooapi/id       (entity-name-to-id "programmes/interaction-programme-some")
                     :gateway-credentials (:gateway-credentials config)}]
        (binding [http-utils/*vcr* (vcr "test-v6/fixtures/vcr/ooapi-loader" 1 "offering")]
          (let [items (:items (ooapi.loader/ooapi-http-loader (merge request client-info {:config config})))]
            (is (= 3 (count items)))))))))
