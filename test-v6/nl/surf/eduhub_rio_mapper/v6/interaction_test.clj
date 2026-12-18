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

(ns nl.surf.eduhub-rio-mapper.v6.interaction-test
  (:require [clojure.test :refer [deftest use-fixtures]]
            [environ.core :refer [env]]
            [nl.surf.eduhub-rio-mapper.clients-info :as clients-info]
            [nl.surf.eduhub-rio-mapper.interaction-test-helper :as interaction-helper]
            [nl.surf.eduhub-rio-mapper.v6.commands.processing :as processing]
            [nl.surf.eduhub-rio-mapper.v6.config :as config]
            [nl.surf.eduhub-rio-mapper.v6.job :as job]
            [nl.surf.eduhub-rio-mapper.v6.ooapi.loader :as ooapi-loader]
            [nl.surf.eduhub-rio-mapper.v6.rio.relation-handler :as relation-handler]
            [nl.surf.eduhub-rio-mapper.v6.test-helper :as helper]
            [nl.surf.eduhub-rio-mapper.vcr-helper :as vcr]))

(use-fixtures :once
  (partial interaction-helper/with-variant-scenario "v6" "programmes/specification-ho-variant-parent"
           (fn []
             (let [config (config/make-config env)
                   client (clients-info/client-info (:clients config) "rio-mapper-dev.jomco.nl")]
               {:handlers (processing/make-handlers config)
                :rio-config (:rio-config config)
                :institution-oin (:institution-oin client)
                :parent-code (:ho-variant-parent-code env)}))
           relation-handler/relation-mutation))

;; This is a recordable tests which tests the entire interaction from within the JVM (i.e. it's not calling the API).
;; It uses a specified rio code for the accredited HoOpleiding, which is used as a base to create variants of.
;; The tests inserts variants, including programmes (aangeboden opleidingen), and tests specifically if the relations
;; are handled correctly, as the normal e2e tests don't use HoOpleiding, but particuliere opleidingen, which don't support relations.
(deftest ^{:vcr true
           :doc "Verify RIO variant relations and offering creation against an accredited parent."}
  accredited-parent-variant-test
  (let [config (if (= :record vcr/vcr-mode)
                 (config/make-config env)
                 ;; Playback signs with the test keystore and never waits between RIO retries.
                 (assoc-in (helper/make-test-config) [:rio-config :rio-retry-attempts-seconds] [0 0 0 0]))
        client (clients-info/client-info (:clients config) "rio-mapper-dev.jomco.nl")
        handlers (processing/make-handlers config)]
    (interaction-helper/run-scenario!
     {:version "v6"
      :handlers handlers
      :client client
      :config config
      :job-runner job/run!
      :parent-name "programmes/specification-ho-variant-parent"
      :unresolved-parent-name "programmes/ho-unresolved-parent"
      :child-name "programmes/specification-ho-variant-child"
      :child-program-name "programmes/ho-variant"
      :oe-type "programme"
      :ao-type "programme"
      :ooapi-date #(str % "T09:30:00+01:00")
      :set-variant-parent #(assoc-in %1 [:consumer :variantOf] %2)
      :load-ooapi ooapi-loader/ooapi-http-loader
      :relation-mutations (fn [entity client handlers]
                            (relation-handler/relation-mutations entity client handlers config))})))
