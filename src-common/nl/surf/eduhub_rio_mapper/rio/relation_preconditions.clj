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

(ns nl.surf.eduhub-rio-mapper.rio.relation-preconditions
  (:require [nl.surf.eduhub-rio-mapper.specs.rio :as-alias rio])
  (:import [java.time LocalDate OffsetDateTime]
           [java.time.format DateTimeParseException]))

(defn- invalid-validity! [message data]
  (throw (ex-info (str "Cannot reconcile relations: " message)
                  (assoc data :error :invalid-relation-validity :retryable? false))))

(defn- invalid-date! [id field]
  (invalid-validity! (str "invalid " (name field) " for " id)
                     {:entity-id id :field field}))

(defn- rio-date! [primary-key entity field]
  (let [value (field entity)
        date (when (string? value)
               (try
                 ;; RIO uses the local calendar date, even for v6 timestamps.
                 (cond
                   (= 10 (count value)) (LocalDate/parse value)
                   (= :programmeId primary-key) (.toLocalDate (OffsetDateTime/parse value)))
                 (catch DateTimeParseException _ nil)))]
    (when-not (and date (<= 1 (.getYear date) 9999))
      (invalid-date! (primary-key entity) field))
    (str date)))

(defn validity! [primary-key entity]
  (let [start (rio-date! primary-key entity :validFrom)
        end (when (some? (:validTo entity)) (rio-date! primary-key entity :validTo))]
    ;; PeriodeEinddatum-v01 is exclusive in RIO.
    (when (and end (not (neg? (compare start end))))
      (invalid-validity! (str "validTo must be after validFrom for " (primary-key entity))
                         {:entity-id (primary-key entity) :valid-from start :valid-to end}))
    {:valid-from start :valid-to end}))

(defn within-validity?
  "Whether an existing RIO relation fits entirely inside the new entity dates."
  [{start :valid-from end :valid-to} {:keys [valid-from valid-to]}]
  (and (not (neg? (compare valid-from start)))
       (or (nil? end)
           (and (some? valid-to) (not (pos? (compare valid-to end)))))))

(defn relation-validity! [primary-key parent child]
  (let [ranges [(validity! primary-key parent) (validity! primary-key child)]
        start (last (sort (map :valid-from ranges)))
        end (first (sort (keep :valid-to ranges)))]
    (when (and end (not (neg? (compare start end))))
      (invalid-validity! (str "validity periods of parent " (primary-key parent)
                              " and variant " (primary-key child) " do not overlap")
                         {:parent-id (primary-key parent) :child-id (primary-key child)
                          :valid-from start :valid-to end}))
    {:valid-from start :valid-to end}))

(defn- unavailable! [parent-id institution-oin reason retryable? cause]
  (throw (ex-info (str "Cannot reconcile variant relations: parent " parent-id
                       " is unavailable (" (name reason) ")")
                  {:error :relation-parent-unavailable :reason reason
                   :parent-id parent-id :institution-oin institution-oin
                   :retryable? retryable?}
                  cause)))

(defn- parent-read [parent-id institution-oin stage f]
  (try
    (f)
    (catch Exception ex
      (if (= :relation-parent-unavailable (:error (ex-data ex)))
        (throw ex)
        (let [data (ex-data ex)
              status (or (:status data) (get-in data [:response :status]))]
          ;; The v6 schema validator can reject non-string dates before we see the parent.
          (when (= stage :ooapi)
            (when-let [field (some (comp {[:response :body "validFrom"] :validFrom
                                          [:response :body "validTo"] :validTo} :path)
                                   (:issues data))]
              (invalid-date! parent-id field)))
          (unavailable! parent-id institution-oin
                        (if (and (= :ooapi stage) (= 404 status)) :missing-ooapi-parent :parent-read-failed)
                        (and (not (#{401 403 404} status))
                             (not= false (:retryable? data)))
                        ex))))))

(defn parent-reference! [parent-id institution-oin]
  (when-not parent-id
    (unavailable! parent-id institution-oin :unresolved-parent false nil))
  parent-id)

(defn resolve-parent! [parent-id institution-oin resolver]
  (parent-reference! parent-id institution-oin)
  (parent-read parent-id institution-oin :resolve
               #(let [code (resolver :oe parent-id institution-oin)]
                  (when-not code
                    (unavailable! parent-id institution-oin :unresolved-parent false nil))
                  (when-not (and (string? code) (seq code))
                    (unavailable! parent-id institution-oin :parent-read-failed true nil))
                  code)))

(defn require-parent! [parent-id institution-oin primary-key load-parent add-rio-code]
  (let [entity (parent-read parent-id institution-oin :ooapi #(load-parent parent-id))]
    (when-not entity
      (unavailable! parent-id institution-oin :missing-ooapi-parent false nil))
    (when-not (and (map? entity) (= parent-id (primary-key entity)))
      (unavailable! parent-id institution-oin :parent-read-failed true nil))
    (validity! primary-key entity)
    (let [parent (parent-read parent-id institution-oin :resolve #(add-rio-code entity))
          code (::rio/opleidingscode parent)]
      (when-not code
        (unavailable! parent-id institution-oin :unresolved-parent false nil))
      (when-not (and (string? code) (seq code))
        (unavailable! parent-id institution-oin :parent-read-failed true nil))
      parent)))
