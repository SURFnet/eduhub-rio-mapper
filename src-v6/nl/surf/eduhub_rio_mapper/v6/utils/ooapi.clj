(ns nl.surf.eduhub-rio-mapper.v6.utils.ooapi
  (:require [clojure.string :as str])
  (:import [java.time LocalDate]
           [java.time.format DateTimeFormatter]
           [java.util UUID]))

(def date-format (DateTimeFormatter/ofPattern "uuuu-MM-dd"))

(defn valid-uuid? [uuid]
  (try (UUID/fromString uuid)
       true
       (catch IllegalArgumentException _ false)))

(defn get-localized-value-exclusive
  "Get localized value from LanguageTypedString.

  The provided locales are tried in order. There is no fallback"
  [attr & [locales]]
  (->> locales
       (keep (fn [locale]
               (some #(when (str/starts-with? (% :language) locale)
                        (% :value))
                     attr)))
       first))

(defn get-localized-value
  "Get localized value from LanguageTypedString.

  The provided locales are tried in order. If none found, fall back to
  English (international).  If still none found take the first."
  [attr & [locales]]
  (or
   (get-localized-value-exclusive attr (concat locales ["en"]))
   (-> attr first :value)))

(defn ooapi-to-periods [{:keys [timelineOverrides] :as ooapi} entity-key]
  (as-> timelineOverrides $
    (map
     #(assoc (entity-key %)
             :validFrom (:validFrom %)
             :validTo (:validTo %))
     $)
    (conj $ ooapi)))

(defn current-period [periods attr-key]
  (let [current-date (.format date-format (LocalDate/now))]
    (->> periods
         (filter #(neg? (compare (attr-key %) current-date)))
         (sort-by attr-key)
         last)))
