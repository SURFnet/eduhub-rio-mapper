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

;;
;; INTERACTION TESTS - RECORD MODE
;;
;; These tests use remote-entities-fixture to load OOAPI entities from ObjectStore
;; via the gateway, similar to e2e tests.
;;
;; PLAYBACK MODE (default):
;; - Uses pre-recorded VCR cassettes from test-common/fixtures/interaction/
;; - No network calls are made
;; - Tests run quickly and don't require external services
;;
;; RECORD MODE:
;; - Makes real HTTP calls to gateway and ObjectStore
;; - Records new VCR cassettes for later playback
;; - Requires environment variables (same as e2e tests):
;;
;;   # Gateway credentials
;;   GATEWAY_ROOT_URL=<url>
;;   GATEWAY_USER=<username>
;;   GATEWAY_PASSWORD=<password>
;;
;;   # ObjectStore credentials (for uploading fixtures)
;;   OS_AUTH_URL=<openstack-keystone-url>
;;   OS_USERNAME=<username>
;;   OS_PASSWORD=<password>
;;   OS_PROJECT_NAME=<project>
;;   OS_CONTAINER_NAME=rio-mapper-test-suite
;;
;; To run in RECORD mode:
;; 1. Set environment variables (see above)
;; 2. Modify helper/make-vcr call in tests from :playback to :record
;; 3. Run the tests - new VCR cassettes will be recorded
;; 4. Restore :playback mode for normal test runs
;;
;; The remote entities are defined in:
;;   test-common/fixtures/remote-entities/interaction/
;;
;;

(ns nl.surf.eduhub-rio-mapper.v6.interaction-test
  (:require
   [clojure.test :refer :all]
   [environ.core :refer [env]]
   [nl.surf.eduhub-rio-mapper.clients-info :as clients-info]
   [nl.surf.eduhub-rio-mapper.remote-entities-helper :as remote-entities :refer [remote-entities-fixture]]
   [nl.surf.eduhub-rio-mapper.rio.loader :as rio.loader]
   [nl.surf.eduhub-rio-mapper.specs.ooapi :as ooapi]
   [nl.surf.eduhub-rio-mapper.utils.http-utils :as http-utils]
   [nl.surf.eduhub-rio-mapper.v6.commands.processing :as processing]
   [nl.surf.eduhub-rio-mapper.v6.config :as config]
   [nl.surf.eduhub-rio-mapper.v6.ooapi.loader :as ooapi.loader]
   [nl.surf.eduhub-rio-mapper.v6.test-helper :as helper]
   [nl.surf.eduhub-rio-mapper.vcr-helper :as vcr.helper])
  (:import [clojure.lang ExceptionInfo]
           [java.net URI]))

(when (= :record vcr.helper/vcr-mode)
  (use-fixtures :once remote-entities-fixture))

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
