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

(ns nl.surf.eduhub-rio-mapper.ho-opleiding-lookup-helper
  (:require
   [clj-http.client :as http]
   [clojure.string :as str]
   [clojure.test :refer [is]]
   [nl.surf.eduhub-rio-mapper.clients-info :as clients-info]
   [nl.surf.eduhub-rio-mapper.ho-opleiding-lookup-vcr-helper :as vcr]
   [nl.surf.eduhub-rio-mapper.rio.loader :as loader]
   [nl.surf.eduhub-rio-mapper.specs.rio :as-alias rio]
   [nl.surf.eduhub-rio-mapper.utils.http-utils :as http-utils]
   [nl.surf.eduhub-rio-mapper.utils.keystore :as keystore]
   [nl.surf.eduhub-rio-mapper.utils.xml-utils :as xml])
  (:import [org.w3c.dom Element]))

(def rio-code "1001O3338")
(def read-url "https://vt-webservice.duo.nl:6977/RIO/services/raadplegen4.0")
(def recipient-oin "00000001800866472000")

(defn lookup-config
  "Only Raadplegen configuration: no gateway, authentication server or ObjectStore.
  Playback deliberately ignores the environment and uses the public test keystore."
  [record? environment]
  (let [required ["KEYSTORE" "KEYSTORE_PASSWORD" "KEYSTORE_ALIAS"
                  "RIO_READ_URL" "RIO_RECIPIENT_OIN" "CLIENTS_INFO_PATH"]
        _ (when record?
            (when-let [missing (seq (filter #(str/blank? (get environment %)) required))]
              (throw (ex-info "Missing live RIO lookup configuration" {:missing missing}))))
        settings (if record?
                   environment
                   {"KEYSTORE" "test/keystore.jks"
                    "KEYSTORE_PASSWORD" "xxxxxx"
                    "KEYSTORE_ALIAS" "test-surf"
                    "RIO_READ_URL" read-url
                    "RIO_RECIPIENT_OIN" recipient-oin
                    "CLIENTS_INFO_PATH" "test/test-clients.json"})
        client (clients-info/client-info
                (clients-info/read-clients-data {:path (get settings "CLIENTS_INFO_PATH")})
                "rio-mapper-dev.jomco.nl")]
    (when-not (:institution-oin client)
      (throw (ex-info "Missing test client institution OIN" {})))
    {:institution-oin (:institution-oin client)
     :rio-config {:read-url (get settings "RIO_READ_URL")
                  :recipient-oin (get settings "RIO_RECIPIENT_OIN")
                  :credentials (keystore/credentials (get settings "KEYSTORE")
                                                     (get settings "KEYSTORE_PASSWORD")
                                                     (get settings "KEYSTORE_ALIAS"))}}))

(defn assert-request!
  [request {:keys [institution-oin rio-config]}]
  (let [envelope (.getDocumentElement (xml/str->dom (:body request)))
        header (first (xml/dom-child-elements envelope "Header"))
        body (first (xml/dom-child-elements envelope "Body"))
        operation (first (xml/dom-child-elements body "opvragen_opleidingseenheid_request"))]
    ;; Fail before sending any unexpected operation, including resolves or mutations.
    (when-not (and (is (= :post (:method request)))
                   (is (= (:read-url rio-config) (:url request)))
                   (is (= (str loader/contract "/opvragen_opleidingseenheid")
                          (get-in request [:headers "SOAPAction"])))
                   (is (some? operation) "Request body contains opvragen_opleidingseenheid_request")
                   (is (= rio-code (xml/dom-child-text operation "opleidingseenheidcode")))
                   (is (= institution-oin (xml/dom-child-text operation "verzendendeInstantie")))
                   (is (= (:recipient-oin rio-config) (xml/dom-child-text operation "ontvangendeInstantie")))
                   (is (= (str "http://www.w3.org/2005/08/addressing/anonymous?oin=" institution-oin)
                          (some-> header (xml/dom-child-elements "From") first (xml/dom-child-text "Address"))))
                   (is (empty? (xml/dom-child-elements operation "eigenOpleidingseenheidSleutel"))))
      (throw (ex-info "Unexpected Raadplegen request" {})))))

(defn assert-entity! [response]
  (let [entities (xml/dom-child-elements response "hoOpleiding")]
    (is (= 1 (count entities)) "Returned entity is a hoOpleiding")
    (when-let [^Element entity (first entities)]
      (let [periods (xml/dom-child-elements entity "hoOpleidingPeriode")
            by-start (into {} (map (juxt #(xml/dom-child-text % "begindatum") identity) periods))
            kenmerken (xml/dom-descendants entity loader/schema "kenmerknaam")]
        (is (= rio-code (xml/dom-child-text entity "opleidingseenheidcode")))
        (is (= "2002-09-01" (xml/dom-child-text entity "begindatum")) "Entity start")
        (is (empty? (xml/dom-child-elements entity "einddatum")))
        (is (= 2 (count periods)))
        (is (= #{"2002-09-01" "2009-09-01"} (set (keys by-start))) "Period starts")
        (doseq [period periods]
          (is (= "Chemie" (xml/dom-child-text period "naamLang"))))
        (when-let [later (get by-start "2009-09-01")]
          (is (= "Chemistry" (xml/dom-child-text later "internationaleNaam"))))
        (is (not-any? #(= "eigenOpleidingseenheidSleutel" (.getTextContent ^Element %))
                      kenmerken)
            "RIO code lookup needs no external key")))))

(defn run-lookup! [version]
  (let [record? (= :record vcr/vcr-mode)
        config (lookup-config record? (System/getenv))
        getter (loader/make-getter (:rio-config config))
        cassette ((vcr/make-vcr) (str "test-" version "/fixtures/ho-opleiding-lookup")
                  1 "chemie")
        calls (atom 0)
        transport http/request]
    (with-redefs [http/request (if record? transport
                                (fn [& _] (throw (ex-info "Network forbidden during playback" {}))))]
      (binding [http-utils/*vcr* (fn [handler request]
                                  (assert-request! request config)
                                  (when-not (is (= 1 (swap! calls inc)) "Exactly one Raadplegen request")
                                    (throw (ex-info "Repeated Raadplegen request" {})))
                                  (cassette handler request))]
        (assert-entity!
         (getter {::rio/type "opleidingseenheid"
                  ::rio/opleidingscode rio-code
                  :institution-oin (:institution-oin config)
                  :response-type :dom}))))
    (is (= 1 @calls))))
