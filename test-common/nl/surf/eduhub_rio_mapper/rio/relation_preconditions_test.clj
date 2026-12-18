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

(ns nl.surf.eduhub-rio-mapper.rio.relation-preconditions-test
  (:require [clojure.test :refer [deftest is testing]]
            [nl.surf.eduhub-rio-mapper.rio.relation-preconditions :as preconditions]))

(deftest parent-read-http-errors
  (doseq [[status retryable?] [[401 false] [403 false] [404 false] [503 true]]
          data [{:status status} {:response {:status status}}]
          stage [:ooapi :resolve]]
    (testing (str stage " " data)
      (let [cause (ex-info "HTTP request failed" data)
            fail (fn [& _] (throw cause))
            result (try
                     (case stage
                       :ooapi (preconditions/require-parent! "parent" "oin" :id fail identity)
                       :resolve (preconditions/resolve-parent! "parent" "oin" fail))
                     (catch clojure.lang.ExceptionInfo ex (ex-data ex)))]
        (is (= retryable? (:retryable? result)))
        (is (= (if (and (= :ooapi stage) (= 404 status))
                 :missing-ooapi-parent
                 :parent-read-failed)
               (:reason result)))))))

(deftest invalid-parent-validity
  (doseq [dates [{}
                 {:validFrom "2023-02-29"}
                 {:validFrom "0000-01-01"}
                 {:validFrom "2024-01-01T10:00:00Z"}
                 {:validFrom "2024-01-01" :validTo false}
                 {:validFrom "2024-01-01" :validTo "2024-04-31"}
                 {:validFrom "2024-01-01" :validTo "2023-12-31"}
                 {:validFrom "2024-01-01" :validTo "2024-01-01"}]]
    (testing (str dates)
      (let [error (is (thrown? clojure.lang.ExceptionInfo
                               (preconditions/require-parent!
                                "parent" "oin" :educationSpecificationId
                                (constantly (assoc dates :educationSpecificationId "parent"))
                                (fn [_] (is false "Invalid dates must fail before resolving the parent")))))]
        (is (= :invalid-relation-validity (:error (ex-data error))))
        (is (false? (:retryable? (ex-data error))))))))

(deftest relation-validity
  (let [parent {:programmeId "parent" :validFrom "2024-02-29T00:15:00+02:00"}
        child {:programmeId "child" :validFrom "2024-02-01"}]
    (testing "v6 keeps the local calendar day and accepts open ends"
      (is (= {:valid-from "2024-02-29" :valid-to nil}
             (preconditions/relation-validity! :programmeId parent child)))
      (is (= {:valid-from "2024-02-29" :valid-to "2024-03-01"}
             (preconditions/relation-validity! :programmeId parent
                                                (assoc child :validTo "2024-03-01T23:30:00-03:00")))))
    (testing "the full timestamp must be valid"
      (is (thrown? clojure.lang.ExceptionInfo
                   (preconditions/validity! :programmeId (assoc parent :validFrom "2024-02-29T25:00:00Z")))))
    (testing "the exclusive end must be later than the start at RIO date precision"
      (doseq [end ["2024-02-28" "2024-02-29T23:59:59Z"]]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"do not overlap"
                              (preconditions/relation-validity! :programmeId parent (assoc child :validTo end))))))))
