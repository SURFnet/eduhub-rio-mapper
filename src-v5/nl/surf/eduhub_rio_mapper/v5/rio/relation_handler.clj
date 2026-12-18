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

(ns nl.surf.eduhub-rio-mapper.v5.rio.relation-handler
  (:require [clojure.spec.alpha :as s]
            [nl.surf.eduhub-rio-mapper.rio.loader :as loader]
            [nl.surf.eduhub-rio-mapper.rio.mutator :as mutator]
            [nl.surf.eduhub-rio-mapper.rio.relation-preconditions :as preconditions]
            [nl.surf.eduhub-rio-mapper.rio.relations :as relations]
            [nl.surf.eduhub-rio-mapper.specs.mutation :as-alias mutation]
            [nl.surf.eduhub-rio-mapper.specs.ooapi :as ooapi]
            [nl.surf.eduhub-rio-mapper.specs.rio :as rio]
            [nl.surf.eduhub-rio-mapper.v5.specs.relations :as v5-relations]
            [nl.surf.eduhub-rio-mapper.v5.utils.ooapi :as ooapi-utils]))

(defn relation-differences [entity direction related actual]
  (relations/differences (::rio/opleidingscode entity)
                         (relations/targets :educationSpecificationId entity direction related)
                         actual))

(defn parse-opleidingseenheidcodes [opleidingseenheidcodes]
  (let [[code-1 code-2] (seq opleidingseenheidcodes)]
    (s/assert ::rio/opleidingscode code-1)
    (s/assert ::rio/opleidingscode code-2)
    [code-1 code-2]))

(defn relation-mutation
  "Returns the request data needed to perform a mutation (either an insertion or a deletion)."
  [mutate-type institution-oin {:keys [opleidingseenheidcodes valid-from valid-to]}]
  {:pre [institution-oin (seq opleidingseenheidcodes)]
   :post [(s/valid? ::mutation/mutation-response %)]}
  (let [[code-1 code-2] (parse-opleidingseenheidcodes opleidingseenheidcodes)
        rio-sexp (case mutate-type
                   :insert `[[:duo:opleidingsrelatie
                              [:duo:begindatum ~valid-from]
                              ~@(when valid-to
                                  [[:duo:einddatum valid-to]])
                              [:duo:opleidingseenheidcode ~code-1]
                              [:duo:opleidingseenheidcode ~code-2]]]
                   :delete [[:duo:opleidingseenheidcode code-1]
                            [:duo:opleidingseenheidcode code-2]
                            [:duo:begindatum valid-from]])]
    {:action     (case mutate-type :insert "aanleveren_opleidingsrelatie"
                                   :delete "verwijderen_opleidingsrelatie")
     :sender-oin institution-oin
     :rio-sexp   rio-sexp}))

(defn delete-relations [opleidingscode type institution-oin {:keys [rio-config getter]}]
  {:pre [(s/valid? ::rio/opleidingscode opleidingscode)]}
  (when (= type "education-specification")
    (doseq [rel (loader/load-relation-data getter opleidingscode institution-oin)]
      (-> (relation-mutation :delete institution-oin rel)
          (mutator/mutate! rio-config)))))

(defn load-required-parent! [parent-id {:keys [institution-oin institution-schac-home]} {:keys [ooapi-loader resolver]}]
  (preconditions/require-parent!
   parent-id institution-oin :educationSpecificationId
   (fn [id] (ooapi-loader {::ooapi/type "education-specification" ::ooapi/id id
                           :institution-schac-home institution-schac-home}))
   (fn [entity]
     (if (::rio/opleidingscode entity)
       entity
       (when-let [code (resolver :oe (:educationSpecificationId entity) institution-oin)]
         (assoc entity ::rio/opleidingscode code))))))

(defn- parent-id [entity job]
  (let [consumer (ooapi-utils/extract-rio-consumer (:consumers entity))]
    (when (= "variant" (:educationSpecificationSubType consumer))
      (preconditions/parent-reference! (:parent entity) (:institution-oin job)))))

(defn prepare-relations!
  "Load the related entities and check their validity before the first RIO write."
  ([entity job handlers]
   (prepare-relations! entity :educationSpecificationId (parent-id entity job) (:children entity) job handlers))
  ([entity primary-key variant-of variants
    {:keys [institution-oin institution-schac-home] :as job}
    {:keys [resolver ooapi-loader] :as handlers}]
   (if variant-of
     (relations/targets primary-key entity :child (load-required-parent! variant-of job handlers))
     (let [load-child (fn [id]
                        (when-let [child (ooapi-loader {::ooapi/type "education-specification" ::ooapi/id id
                                                       :institution-schac-home institution-schac-home})]
                          (if (::rio/opleidingscode child)
                            child
                            (when-let [code (resolver :oe (primary-key child) institution-oin)]
                              (assoc child ::rio/opleidingscode code)))))]
       (relations/targets primary-key entity :parent (filter #(s/valid? ::v5-relations/child %) (keep load-child variants)))))))

(defn relation-mutations
  ([entity job handlers]
   (relation-mutations entity :educationSpecificationId (parent-id entity job) (:children entity) job handlers))
  ([entity primary-key variant-of variants
    {:keys [institution-oin] :as job} {:keys [getter resolver] :as handlers}]
   (let [code (or (::rio/opleidingscode entity) (resolver :oe (primary-key entity) institution-oin))
         actual (loader/load-relation-data getter code institution-oin)
         targets (or (::targets job)
                     (prepare-relations! entity primary-key variant-of variants job handlers))]
     (relations/differences code targets actual))))

(defn mutate-relations!
  [{:keys [missing superfluous] :as diff} {:keys [institution-oin] :as _job} {:keys [rio-config] :as _handlers}]
  {:pre [institution-oin (:recipient-oin rio-config)]}
  (let [mutator (fn [rel op] (-> (relation-mutation op institution-oin rel)
                                 (mutator/mutate! rio-config)))]
    ;; There may already be a relation between these two entities (but with a different start date),
    ;; and RIO allows only one relation, so insert first would cause an RIO API error.
    ;; Therefore we delete any existing relations before we insert new ones.
    (doseq [rel superfluous] (mutator rel :delete))
    (doseq [rel missing]     (mutator rel :insert)))
  diff)

(defn update-relations
  "Bring the relations of the education specification in sync.

   First calculates which relations are missing or superfluous, then creates the delete and insert mutations, and executes them."
  [eduspec job handlers]
  (when eduspec
    (-> eduspec
        (relation-mutations job handlers)
        (mutate-relations! job handlers))))
