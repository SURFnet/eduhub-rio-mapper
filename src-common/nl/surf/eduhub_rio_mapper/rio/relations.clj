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

(ns nl.surf.eduhub-rio-mapper.rio.relations
  (:require [clojure.set :as set]
            [clojure.spec.alpha :as s]
            [nl.surf.eduhub-rio-mapper.rio.relation-preconditions :as preconditions]
            [nl.surf.eduhub-rio-mapper.specs.relations :as relations]
            [nl.surf.eduhub-rio-mapper.specs.rio :as-alias rio]))

(defn targets
  "Check every intersection before pruning. The main RIO code may not exist yet."
  [primary-key entity direction related]
  (let [variant? (= direction :child)]
    (mapv (fn [other]
            (let [[parent child] (if variant? [other entity] [entity other])]
              (assoc (preconditions/relation-validity! primary-key parent child)
                     :related-code (::rio/opleidingscode other))))
          (if variant? [related] related))))

(defn differences
  "Complete validated relations with the confirmed RIO code and compare to RIO."
  [code targets actual]
  {:pre [code (s/valid? (s/nilable ::relations/relation-collection) actual)]
   :post [(s/valid? ::relations/relation-diff %)]}
  (let [expected (set (for [{:keys [related-code valid-from valid-to]} targets]
                        {:opleidingseenheidcodes (set [code related-code])
                         :valid-from valid-from
                         :valid-to valid-to}))
        actual (set actual)]
    {:missing (set/difference expected actual)
     :superfluous (set/difference actual expected)}))
