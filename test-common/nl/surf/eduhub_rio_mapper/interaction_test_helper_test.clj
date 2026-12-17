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

(ns nl.surf.eduhub-rio-mapper.interaction-test-helper-test
  (:require [clojure.test :refer [deftest is testing]]
            [nl.surf.eduhub-rio-mapper.interaction-test-helper :as interaction]
            [nl.surf.eduhub-rio-mapper.rio.loader :as loader]
            [nl.surf.eduhub-rio-mapper.rio.mutator :as mutator]
            [nl.surf.eduhub-rio-mapper.specs.ooapi :as-alias ooapi]
            [nl.surf.eduhub-rio-mapper.specs.rio :as-alias rio]
            [nl.surf.eduhub-rio-mapper.utils.xml-utils :as xml]
            [nl.surf.eduhub-rio-mapper.vcr-helper :as vcr]))

(deftest recording-uses-explicit-rio-config-for-existing-relations
  (let [relation {:opleidingseenheidcodes #{"1001O3338" "1234O5678"} :valid-from "2018-01-01"}
        cleared (.getDocumentElement (xml/str->dom "<response/>"))
        getter (fn [{:keys [response-type]}] (if (= :dom response-type) cleared [relation]))
        rio-config {:recipient-oin "recipient" :update-url "https://example.invalid/"}
        context {:handlers {:getter getter} :rio-config rio-config
                 :institution-oin "sender" :parent-code "1001O3338"}
        writes (atom [])]
    (with-redefs [vcr/vcr-mode :record
                  interaction/verify-parent (constantly {:accredited #{}})
                  interaction/with-parent-key! (fn [_ _ _ f] (f "key"))
                  interaction/record-scenario! (fn [_ _ _ f] (f))
                  mutator/mutate! (fn [mutation config]
                                    (swap! writes conj [mutation config])
                                    {:goedgekeurd true})]
      (interaction/with-variant-scenario "v6" "parent" (constantly context) vector
        #(is (= [[[:delete "sender" relation] rio-config]] @writes))))))

(deftest recording-leaves-parent-unlinked
  (doseq [initial [nil (str (random-uuid))]
          fail? [false true]]
    (testing (str "initial key " initial ", scenario fails " fail?)
      (let [code "1001O3338"
            active (atom initial)
            writes (atom [])
            resolutions (atom [])
            handlers {:link! (fn [{::ooapi/keys [id] ::rio/keys [opleidingscode]}]
                               (is (= code opleidingscode))
                               (swap! writes conj id)
                               (reset! active id)
                               {:success true})
                      :resolver (fn [_ id _]
                                  (swap! resolutions conj @active)
                                  (when (= id @active) code))}
            run (partial #'interaction/with-parent-key! handlers "oin" code
                         (fn [id]
                           (is (parse-uuid id))
                           (is (= id @active))
                           (when fail?
                             (throw (ex-info "scenario failed" {})))))]
        (with-redefs [loader/find-eigen-opleidingseenheid-sleutel (fn [& _] @active)]
          (if fail?
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"scenario failed" (run)))
            (run)))
        (is (nil? @active))
        (is (= (if initial [nil] [(first @resolutions) nil]) @writes))
        (is (= [(or initial (first @writes)) nil] @resolutions))))))

(deftest recording-refuses-to-unlink-a-replacement-key
  (let [active (atom (str (random-uuid)))
        handlers {:resolver (constantly "1001O3338")
                  :link! (fn [_] (is false "Must not remove another recording's key"))}]
    (with-redefs [loader/find-eigen-opleidingseenheid-sleutel (fn [& _] @active)]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"parent key changed"
                            (#'interaction/with-parent-key! handlers "oin" "1001O3338"
                              (fn [_] (reset! active (str (random-uuid))))))))))
