(ns nl.surf.eduhub-rio-mapper.specs.ooapi
  (:require [clojure.spec.alpha :as s]
            [nl.surf.eduhub-rio-mapper.re-spec :refer [re-spec]])
  (:import [java.time LocalDate]
           [java.time.format DateTimeFormatter DateTimeParseException]))

(def ^:private date-format (DateTimeFormatter/ofPattern "uuuu-MM-dd"))

(defn- valid-date? [date]
  (and (string? date)
       (try (let [d (LocalDate/parse date date-format)]
              ;; XSD schema does not accept "Year zero".
              (not (zero? (.getYear d))))
            (catch DateTimeParseException _ false))))

(s/def ::date
  (s/and (re-spec #"\d\d\d\d-[01]\d-[0123]\d")
         valid-date?))

(s/def ::id string?)
(s/def ::type
  #{"course"
    "education-specification"
    "program"
    "program-offerings"
    "course-offerings"})
