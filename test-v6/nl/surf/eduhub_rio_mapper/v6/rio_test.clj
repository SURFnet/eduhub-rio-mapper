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

(ns nl.surf.eduhub-rio-mapper.v6.rio-test
  (:require [clojure.data :as data]
            [clojure.data.xml :as xml]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.test :refer [are deftest is testing]]
            [environ.core :as environ]
            [nl.surf.eduhub-rio-mapper.rio.loader :as rio.loader]
            [nl.surf.eduhub-rio-mapper.rio.mutator :as mutator]
            [nl.surf.eduhub-rio-mapper.specs.ooapi :as ooapi]
            [nl.surf.eduhub-rio-mapper.utils.keystore :as keystore]
            [nl.surf.eduhub-rio-mapper.utils.soap :as soap]
            [nl.surf.eduhub-rio-mapper.utils.xml-utils :as xml-utils]
            [nl.surf.eduhub-rio-mapper.v6.ooapi.loader :as ooapi.loader]
            [nl.surf.eduhub-rio-mapper.v6.rio.aangeboden-opleiding :as aangeboden-opl]
            [nl.surf.eduhub-rio-mapper.v6.rio.helper :as rio-helper-v6]
            [nl.surf.eduhub-rio-mapper.v6.rio.opleidingseenheid :as opl-eenh]
            [nl.surf.eduhub-rio-mapper.v6.specs.ooapi :as ooapi-v6]
            [nl.surf.eduhub-rio-mapper.v6.test-helper :as helper])
  (:import java.io.PushbackReader))

(deftest canonicalization-and-digestion
  (let [canonicalizer (fn [id] (str "<wsa:Action "
                                    (soap/xmlns [["duo"  rio.loader/schema]
                                                 ["soapenv" soap/soap-envelope]
                                                 ["wsa" soap/ws-addressing]
                                                 ["wsu" soap/wsu-schema]])
                                    " wsu:Id=\""
                                    id
                                    "\">"
                                    rio.loader/contract
                                    "/opvragen_aangebodenOpleidingenVanOrganisatie</wsa:Action>"))

        expected-digest "u95macy7enN9aTCyQKuQqTIsYj/8G9vv8o6EBV1OZjs="]
    (is (= expected-digest (soap/digest-sha256 (canonicalizer "id-629A9B11E252AF76D61657184053301145"))))))

(defn prep-body
  [{:keys [action rio-sexp]}]
  (soap/request-body action rio-sexp "http://duo.nl/schema/DUO_RIO_Beheren_OnderwijsOrganisatie_V4"
                     "1234" "12345"))

(defn test-resolver [ootype]
  (if (= :oe ootype)
    "1009O1234"
    "12345678-9abc-def0-1234-56789abcdef0"))

(deftest test-and-validate-entities
  (helper/with-ooapi-loader ooapi.loader/ooapi-file-loader
    (are [updated]
         (is (-> updated
                 (helper/test-handler test-resolver)
                 (prep-body)
                 (soap/guard-valid-sexp mutator/validator)))

      {::ooapi/id "10010000-0000-0000-0000-000000000000"
       ::ooapi/type "programme"
       :rio-type :oe
       :client-id "rio-mapper-dev.jomco.nl"}
      {::ooapi/id "10020000-0000-0000-0000-000000000000"
       ::ooapi/type "programme"
       :rio-type :oe
       :client-id "rio-mapper-dev.jomco.nl"}
      {::ooapi/id "10030000-0000-0000-0000-000000000000"
       ::ooapi/type "programme"
       :rio-type :oe
       :client-id "rio-mapper-dev.jomco.nl"}
      {::ooapi/id "10040000-0000-0000-0000-000000000000"
       ::ooapi/type "programme"
       :rio-type :oe
       :client-id "rio-mapper-dev.jomco.nl"}
      {::ooapi/id "20010000-0000-0000-0000-000000000000"
       ::ooapi/type "programme"
       :rio-type :ao
       :client-id "rio-mapper-dev.jomco.nl"}
      {::ooapi/id "20020000-0000-0000-0000-000000000000"
       ::ooapi/type "programme"
       :rio-type :ao
       :client-id "rio-mapper-dev.jomco.nl"}
      {::ooapi/id "20030000-0000-0000-0000-000000000000"
       ::ooapi/type "programme"
       :rio-type :ao
       :client-id "rio-mapper-dev.jomco.nl"}
      {::ooapi/id "20030000-0000-0000-0000-000000000000"
       ::ooapi/type "programme"
       :rio-type :ao
       :client-id "rio-mapper-dev.jomco.nl"}
      {::ooapi/id "30010000-0000-0000-0000-000000000000"
       ::ooapi/type "course"
       :rio-type :ao
       :client-id "rio-mapper-dev.jomco.nl"})))

;; eigenNaamInternationaal is over 225 chars, which is > max-length
;; but no exception, since fields gets truncated.
(deftest test-and-validate-program-4-valid
  (helper/with-ooapi-loader ooapi.loader/ooapi-file-loader
    (let [request (helper/test-handler {::ooapi/id "29990000-0000-0000-0000-000000000000"
                                        ::ooapi/type "programme"
                                        :client-id "rio-mapper-dev.jomco.nl"}
                                       test-resolver)]
      (is (= :duo:aanleveren_aangebodenOpleiding_request
             (first (-> request
                        prep-body
                        (soap/guard-valid-sexp mutator/validator))))
          "guard throws an exception if XML invalid according to XSD"))))

(defn collect-paths
  "If leaf-node, add current path (and node if include-leaves is true) to acc.
   Otherwise, call recursively for each child with name of child appended to the path."
  [node acc path include-leaves]
  {:pre [(or (not (map? node))
             (every? keyword? (keys node)))]}
  (cond (map? node)
        (reduce (fn [a k] (collect-paths (k node) a (conj path k) include-leaves)) acc (keys node))

        (coll? node)
        (reduce (fn [a n] (collect-paths (nth node n) a (conj path n) include-leaves)) acc (range (count node)))

        :else
        (conj acc (if include-leaves [path node] path))))

(def volatile-paths [[:Envelope :Body :opvragen_aangebodenOpleidingenVanOrganisatie_request :datumTijdBedrijfsdocument]
                     [:Envelope :Body :opvragen_aangebodenOpleidingenVanOrganisatie_request :identificatiecodeBedrijfsdocument]
                     [:Envelope :Header :Security :Timestamp :Expires]
                     [:Envelope :Header :Security :Timestamp :Created]
                     [:Envelope :Header :Security :Signature :KeyInfo :SecurityTokenReference :ReferenceAttrs :URI]
                     [:Envelope :Header :Security :Signature :SignatureValue]
                     [:Envelope :Header :Security :Signature :SignedInfo 0]
                     [:Envelope :Header :Security :Signature :SignedInfo 1]
                     [:Envelope :Header :Security :Signature :SignedInfo 2]
                     [:Envelope :Header :Security :Signature :SignedInfo 3]
                     [:Envelope :Header :Security :Signature :SignedInfo 4]
                     [:Envelope :Header :Security :Signature :SignedInfo 5 :Reference :DigestValue]
                     [:Envelope :Header :Security :Signature :SignedInfo 6 :Reference :DigestValue]
                     [:Envelope :Header :Security :Signature :SignedInfo 7 :Reference :DigestValue]
                     [:Envelope :Header :Security :BinarySecurityTokenAttrs :wsu/Id]
                     [:Envelope :Header :MessageID]])

(def program-period-1
  [:duo:aangebodenHOOpleidingPeriode
   [:duo:begindatum "2019-08-24"]
   [:duo:eigenNaamAangebodenOpleiding "Biology"]
   [:duo:eigenNaamInternationaal "Biology"]
   [:duo:eigenOmschrijving "The study of life"]
   [:duo:kenmerken [:duo:kenmerknaam "samenwerkendeOnderwijsaanbiedercode"] [:duo:kenmerkwaardeTekst "122A113"]]
   [:duo:kenmerken [:duo:kenmerknaam "deficientie"] [:duo:kenmerkwaardeEnumeratiewaarde "DEFICIENTIES"]]
   [:duo:kenmerken [:duo:kenmerknaam "versneldTraject"] [:duo:kenmerkwaardeEnumeratiewaarde "VERSNELD_TRAJECT"]]
   [:duo:kenmerken [:duo:kenmerknaam "eigenNaamKort"] [:duo:kenmerkwaardeTekst "BIO"]]
   [:duo:kenmerken [:duo:kenmerknaam "propedeutischeFase"] [:duo:kenmerkwaardeEnumeratiewaarde "GEEN_PROPEDEUTISCHE_FASE"]]
   [:duo:kenmerken [:duo:kenmerknaam "eisenWerkzaamheden"] [:duo:kenmerkwaardeEnumeratiewaarde "EISEN"]]
   [:duo:kenmerken [:duo:kenmerknaam "buitenlandsePartner"] [:duo:kenmerkwaardeTekst "Harvard University"]]
   [:duo:kenmerken [:duo:kenmerknaam "studiekeuzecheck"] [:duo:kenmerkwaardeEnumeratiewaarde "GEEN_STUDIEKEUZE_CHECK"]]
   [:duo:kenmerken [:duo:kenmerknaam "website"] [:duo:kenmerkwaardeTekst "https://bijvak.nl"]]])

(def program-period-2
  [:duo:aangebodenHOOpleidingPeriode
   [:duo:begindatum "2021-09-01"]
   [:duo:eigenNaamAangebodenOpleiding "OVERRIDE Biology"]
   [:duo:eigenOmschrijving "The study of life"]
   [:duo:kenmerken [:duo:kenmerknaam "samenwerkendeOnderwijsaanbiedercode"] [:duo:kenmerkwaardeTekst "122A113"]]
   [:duo:kenmerken [:duo:kenmerknaam "deficientie"] [:duo:kenmerkwaardeEnumeratiewaarde "DEFICIENTIES"]]
   [:duo:kenmerken [:duo:kenmerknaam "versneldTraject"] [:duo:kenmerkwaardeEnumeratiewaarde "VERSNELD_TRAJECT"]]
   [:duo:kenmerken [:duo:kenmerknaam "eigenNaamKort"] [:duo:kenmerkwaardeTekst "BIO"]]
   [:duo:kenmerken [:duo:kenmerknaam "propedeutischeFase"] [:duo:kenmerkwaardeEnumeratiewaarde "GEEN_PROPEDEUTISCHE_FASE"]]
   [:duo:kenmerken [:duo:kenmerknaam "eisenWerkzaamheden"] [:duo:kenmerkwaardeEnumeratiewaarde "EISEN"]]
   [:duo:kenmerken [:duo:kenmerknaam "buitenlandsePartner"] [:duo:kenmerkwaardeTekst "Harvard University"]]
   [:duo:kenmerken [:duo:kenmerknaam "studiekeuzecheck"] [:duo:kenmerkwaardeEnumeratiewaarde "GEEN_STUDIEKEUZE_CHECK"]]
   [:duo:kenmerken [:duo:kenmerknaam "website"] [:duo:kenmerkwaardeTekst "https://bijvak.nl"]]])

(def program-cohort-1
  [:duo:aangebodenHOOpleidingCohort
   [:duo:cohortcode "1234qwe12"]
   [:duo:cohortstatus "O"]
   [:duo:kenmerken
    [:duo:kenmerknaam "deelnemersplaatsen"]
    [:duo:kenmerkwaardeGetal 200]]
   [:duo:kenmerken
    [:duo:kenmerknaam "opleidingsvorm"]
    [:duo:kenmerkwaardeEnumeratiewaarde "COACHING"]]
   [:duo:beginAanmeldperiode "2019-05-01"]
   [:duo:flexibeleInstroom
    [:duo:beginInstroomperiode "2019-08-24"]
    [:duo:eindeInstroomperiode "2019-08-24"]]
   [:duo:eindeAanmeldperiode "2019-08-01"]
   [:duo:toestemmingVereistVoorAanmelding "JA"]
   [:duo:einddatum "2023-06-15"]
   [:duo:prijs
    [:duo:soort "TOTALE_VERPLICHTE_KOSTEN"]
    [:duo:bedrag "340.84"]]])

(def course-period-1
  [:duo:aangebodenHOOpleidingsonderdeelPeriode
   [:duo:begindatum "2019-08-24"]
   [:duo:eigenNaamAangebodenOpleiding "Academic and Professional Writing"]
   [:duo:eigenNaamInternationaal "Academic and Professional Writing"]
   [:duo:eigenOmschrijving
    "As with all empirical sciences, to assure valid outcomes, HCI studies heavily rely on research methods and statistics. This holds for the design of user interfaces, personalized recommender systems, and interaction paradigms for the internet of things. This course prepares you to do so by learning you to collect data, design experiments, and analyze the results. By the end of the course, you will have a detailed understanding of how to select and apply quantitative research methods and analysis to address virtually all HCI challenges. Quantitative research and data analysis will be taught in the context of state-of-the-art HCI challenges. Lectures will be alternated with hands-on learning, including work with predefined datasets (e.g., addressing facial features, cognitive load, and emotion). Additionally, students will set up their own research (e.g., using eye tracking). Data processing and analysis will be executed using R."]
   [:duo:kenmerken [:duo:kenmerknaam "samenwerkendeOnderwijsaanbiedercode"] [:duo:kenmerkwaardeTekst "123A123"]]
   [:duo:kenmerken [:duo:kenmerknaam "eigenNaamKort"] [:duo:kenmerkwaardeTekst "INFOMQNM"]]
   [:duo:kenmerken [:duo:kenmerknaam "buitenlandsePartner"] [:duo:kenmerkwaardeTekst "Harvard University"]]
   [:duo:kenmerken [:duo:kenmerknaam "website"] [:duo:kenmerkwaardeTekst "https://osiris.uu.nl/osiris_student_uuprd/OnderwijsCatalogusZoekCursus.do#submitForm?cursuscode=INFOMQNM"]]])

(def course-period-2
  [:duo:aangebodenHOOpleidingsonderdeelPeriode
   [:duo:begindatum "2021-09-01"]
   [:duo:eigenNaamAangebodenOpleiding "OVERRIDE Academic and Professional Writing"]
   [:duo:eigenNaamInternationaal "OVERRIDE Academic and Professional Writing"]
   [:duo:eigenOmschrijving
    "As with all empirical sciences, to assure valid outcomes, HCI studies heavily rely on research methods and statistics. This holds for the design of user interfaces, personalized recommender systems, and interaction paradigms for the internet of things. This course prepares you to do so by learning you to collect data, design experiments, and analyze the results. By the end of the course, you will have a detailed understanding of how to select and apply quantitative research methods and analysis to address virtually all HCI challenges. Quantitative research and data analysis will be taught in the context of state-of-the-art HCI challenges. Lectures will be alternated with hands-on learning, including work with predefined datasets (e.g., addressing facial features, cognitive load, and emotion). Additionally, students will set up their own research (e.g., using eye tracking). Data processing and analysis will be executed using R."]
   [:duo:kenmerken [:duo:kenmerknaam "samenwerkendeOnderwijsaanbiedercode"] [:duo:kenmerkwaardeTekst "999A123"]]
   [:duo:kenmerken [:duo:kenmerknaam "eigenNaamKort"] [:duo:kenmerkwaardeTekst "INFOMQNM"]]
   [:duo:kenmerken [:duo:kenmerknaam "buitenlandsePartner"] [:duo:kenmerkwaardeTekst "Harvard University"]]
   [:duo:kenmerken [:duo:kenmerknaam "website"] [:duo:kenmerkwaardeTekst "https://osiris.uu.nl/osiris_student_uuprd/OnderwijsCatalogusZoekCursus.do#submitForm?cursuscode=INFOMQNM"]]])

(def course-period-2-no-timeline-consumer
  [:duo:aangebodenHOOpleidingsonderdeelPeriode
   [:duo:begindatum "2021-09-01"]
   [:duo:eigenNaamAangebodenOpleiding "OVERRIDE Academic and Professional Writing"]
   [:duo:eigenNaamInternationaal "OVERRIDE Academic and Professional Writing"]
   [:duo:eigenOmschrijving
    "As with all empirical sciences, to assure valid outcomes, HCI studies heavily rely on research methods and statistics. This holds for the design of user interfaces, personalized recommender systems, and interaction paradigms for the internet of things. This course prepares you to do so by learning you to collect data, design experiments, and analyze the results. By the end of the course, you will have a detailed understanding of how to select and apply quantitative research methods and analysis to address virtually all HCI challenges. Quantitative research and data analysis will be taught in the context of state-of-the-art HCI challenges. Lectures will be alternated with hands-on learning, including work with predefined datasets (e.g., addressing facial features, cognitive load, and emotion). Additionally, students will set up their own research (e.g., using eye tracking). Data processing and analysis will be executed using R."]
   [:duo:kenmerken [:duo:kenmerknaam "eigenNaamKort"] [:duo:kenmerkwaardeTekst "INFOMQNM"]]
   [:duo:kenmerken [:duo:kenmerknaam "website"] [:duo:kenmerkwaardeTekst "https://osiris.uu.nl/osiris_student_uuprd/OnderwijsCatalogusZoekCursus.do#submitForm?cursuscode=INFOMQNM"]]])

;; Differences between two consecutive signings of identical requests should be in timestamps, uuids and digests.
(deftest only-differences-between-signed-requests-are-in-given-paths
  (let [credentials (keystore/credentials "test/keystore.jks" "xxxxxx" "test-surf")
        rio-sexp [[:duo:onderwijsaanbiedercode "110A133"]
                  [:duo:peildatum "2022-06-22"]
                  [:duo:pagina "0"]]
        volatile-paths-set (set volatile-paths)
        datamap (rio.loader/make-datamap "0000000700025BE00000" "00000001800866472000")
        xml (soap/prepare-soap-call "opvragen_aangebodenOpleidingenVanOrganisatie" rio-sexp datamap credentials)]
    ;; Are the non-volatile parts of the request unchanged?
    (is (= (vec
            (filter
             (fn [[path _]] (not (volatile-paths-set path)))
             (collect-paths (xml-utils/xml-event-tree->edn (xml/parse-str xml)) [] [] true)))
           (edn/read (PushbackReader. (io/reader (io/file "test-v6/fixtures/rio/soap.edn"))))))
    ;; Do the two requests still differ in the same places?
    (let [[differences _ _] (data/diff (xml-utils/xml-event-tree->edn (xml/parse-str xml))
                                       (xml-utils/xml-event-tree->edn (xml/parse-str (soap/prepare-soap-call "opvragen_aangebodenOpleidingenVanOrganisatie" rio-sexp datamap credentials))))]
      (is (= (collect-paths differences [] [] false)
             volatile-paths)))))

(defn- test-loader [id ooapi-type]
  (helper/with-ooapi-loader ooapi.loader/ooapi-file-loader
    (->> {::ooapi/id id ::ooapi/type ooapi-type}
         (ooapi.loader/load-entities)
         ::ooapi/entity)))

(deftest block-hoopleiding-insert
  (let [id "10010000-0000-0000-0000-000000000000"
        variant (ooapi.loader/ooapi-file-loader {::ooapi/id id ::ooapi/type "programme"})
        programme (assoc-in variant [:consumer :specificationType] "programme")
        convert opl-eenh/education-specification->opleidingseenheid]
    (doseq [env [{} {:feature-block-hoopleiding-insert "false"}]]
      (with-redefs [environ/env env]
        (is (= :duo:hoOpleiding (first (convert programme))))))
    (with-redefs [environ/env {:feature-block-hoopleiding-insert "true"}]
      (let [error (try
                    (convert programme)
                    nil
                    (catch clojure.lang.ExceptionInfo ex ex))]
        (is (= (str "Unable to find HoOpleiding linked to " id
                    " in RIO. The link step is required before updating this object in RIO.")
               (ex-message error)))
        (is (false? (:retryable? (ex-data error)))))
      (is (= :duo:hoOpleiding (first (convert (assoc programme :rioCode "1234O1234")))))
      (is (= :duo:hoOpleiding (first (convert variant)))))))

(deftest to-rio-obj
  (testing "prgspec"
    (is (= [:duo:hoOpleiding
            [:duo:begindatum "2019-08-24"]
            [:duo:einddatum "2022-08-29"]
            [:duo:kenmerken [:duo:kenmerknaam "eigenOpleidingseenheidSleutel"] [:duo:kenmerkwaardeTekst "10010000-0000-0000-0000-000000000000"]]
            [:duo:kenmerken [:duo:kenmerknaam "soort"] [:duo:kenmerkwaardeEnumeratiewaarde "VARIANT"]]
            [:duo:hoOpleidingPeriode [:duo:begindatum "2019-08-24"] [:duo:naamLang "Bachelor Petrochemische technologie"] [:duo:naamKort "B Petrochem Tech"] [:duo:internationaleNaam "Bachelor Petrochemical technology"] [:duo:omschrijving "program that is a place holder for all courses that are made available for student mobility"] [:duo:studielasteenheid "ECTS_PUNT"]]
            [:duo:hoOpleidingPeriode [:duo:begindatum "2020-08-25"] [:duo:naamLang "OVERRIDE Bachelor Petrochemical technology"] [:duo:internationaleNaam "OVERRIDE Bachelor Petrochemical technology"]]
            [:duo:waardedocumentsoort "DIPLOMA"]
            [:duo:niveau "WO-MA"]
            [:duo:ISCED "073"]]

           (-> {::ooapi/id "10010000-0000-0000-0000-000000000000" ::ooapi/type "programme" :rio-test :oe}
               ooapi.loader/ooapi-file-loader
               opl-eenh/education-specification->opleidingseenheid))))

  (testing "course"
    (is (= [:duo:aangebodenHOOpleidingsonderdeel
            [:duo:aangebodenOpleidingCode "30010000-0000-0000-0000-000000000000"]
            [:duo:onderwijsaanbiedercode "123A321"]
            [:duo:onderwijslocatiecode "334X123"]
            [:duo:begindatum "2019-08-24"]
            [:duo:eersteInstroomDatum "2019-08-24"]
            [:duo:einddatum "2024-08-24"]
            [:duo:opleidingseenheidSleutel "1234O1234"]
            course-period-1
            course-period-2-no-timeline-consumer
            [:duo:aangebodenHOOpleidingsonderdeelPeriode
             [:duo:begindatum "2022-09-01"]]
            [:duo:kenmerken [:duo:kenmerknaam "eigenAangebodenOpleidingSleutel"] [:duo:kenmerkwaardeTekst "30010000-0000-0000-0000-000000000000"]]
            [:duo:kenmerken [:duo:kenmerknaam "voertaal"] [:duo:kenmerkwaardeEnumeratiewaarde "NLD"]]]

           (-> {::ooapi/id "30010000-0000-0000-0000-000000000000" ::ooapi/type "course"}
               ooapi.loader/ooapi-file-loader
               (aangeboden-opl/->aangeboden-opleiding :course "1234O1234" {::ooapi-v6/specification-type "course"})))))

  (testing "course"
    (is (= [:duo:aangebodenHOOpleidingsonderdeel
            [:duo:aangebodenOpleidingCode "30010000-0000-0000-0000-000000000001"]
            [:duo:onderwijsaanbiedercode "123A321"]
            [:duo:onderwijslocatiecode "334X123"]
            [:duo:begindatum "2019-08-24"]
            [:duo:eersteInstroomDatum "2019-08-24"]
            [:duo:einddatum "2024-08-24"]
            [:duo:opleidingseenheidSleutel "1234O1234"]
            course-period-1
            course-period-2
            [:duo:aangebodenHOOpleidingsonderdeelPeriode
             [:duo:begindatum "2022-09-01"]]
            [:duo:kenmerken [:duo:kenmerknaam "eigenAangebodenOpleidingSleutel"] [:duo:kenmerkwaardeTekst "30010000-0000-0000-0000-000000000001"]]
            [:duo:kenmerken [:duo:kenmerknaam "voertaal"] [:duo:kenmerkwaardeEnumeratiewaarde "NLD"]]
            [:duo:kenmerken [:duo:kenmerknaam "voertaal"] [:duo:kenmerkwaardeEnumeratiewaarde "ENG"]]]

           (-> {::ooapi/id "30010000-0000-0000-0000-000000000001" ::ooapi/type "course"}
               ooapi.loader/ooapi-file-loader
               (aangeboden-opl/->aangeboden-opleiding :course "1234O1234" {::ooapi-v6/specification-type "course"})))))

  (testing "programme"
    (is (= [:duo:aangebodenHOOpleiding
            [:duo:aangebodenOpleidingCode "20010000-0000-0000-0000-000000000000"]
            [:duo:onderwijsaanbiedercode "110A133"]
            [:duo:onderwijslocatiecode "123X122"]
            [:duo:begindatum "2019-08-24"]
            [:duo:eersteInstroomDatum "2019-08-24"]
            [:duo:einddatum "2022-08-31"]
            [:duo:opleidingseenheidSleutel "1234O1234"]
            program-period-1
            program-period-2
            [:duo:aangebodenHOOpleidingCohort
             [:duo:cohortcode "1234qwe12"]
             [:duo:cohortstatus "O"]
             [:duo:kenmerken
              [:duo:kenmerknaam "deelnemersplaatsen"]
              [:duo:kenmerkwaardeGetal 200]]
             [:duo:kenmerken
              [:duo:kenmerknaam "opleidingsvorm"]
              [:duo:kenmerkwaardeEnumeratiewaarde "KLASSIKAAL"]]
             [:duo:beginAanmeldperiode "2019-05-01"]
             [:duo:flexibeleInstroom
              [:duo:beginInstroomperiode "2019-08-24"]
              [:duo:eindeInstroomperiode "2019-08-24"]]
             [:duo:eindeAanmeldperiode "2019-08-01"]
             [:duo:toestemmingVereistVoorAanmelding "JA"]
             [:duo:einddatum "2023-06-15"]
             [:duo:prijs
              [:duo:soort "TOTALE_VERPLICHTE_KOSTEN"]
              [:duo:bedrag "340.84"]]]
            [:duo:kenmerken [:duo:kenmerknaam "eigenAangebodenOpleidingSleutel"] [:duo:kenmerkwaardeTekst "20010000-0000-0000-0000-000000000000"]]
            [:duo:kenmerken [:duo:kenmerknaam "laatsteInstroomdatum"] [:duo:kenmerkwaardeDatum "2022-08-24"]]
            [:duo:kenmerken [:duo:kenmerknaam "vorm"] [:duo:kenmerkwaardeEnumeratiewaarde "VOLTIJD"]]
            [:duo:kenmerken [:duo:kenmerknaam "voertaal"] [:duo:kenmerkwaardeEnumeratiewaarde "NLD"]]]

           (-> (test-loader "20010000-0000-0000-0000-000000000000" "programme")
               (assoc-in [:consumer :lastStartDate] "2022-08-24")
               (aangeboden-opl/->aangeboden-opleiding :programme "1234O1234" {::ooapi-v6/specification-type "programme"})))))

  (testing "program with laatsteInstroomdatum and multiple teaching languages"
    (is (= [:duo:aangebodenHOOpleiding
            [:duo:aangebodenOpleidingCode "20010000-0000-0000-0000-000000000000"]
            [:duo:onderwijsaanbiedercode "110A133"]
            [:duo:onderwijslocatiecode "123X122"]
            [:duo:begindatum "2019-08-24"]
            [:duo:eersteInstroomDatum "2019-08-24"]
            [:duo:einddatum "2022-08-31"]
            [:duo:opleidingseenheidSleutel "1234O1234"]
            program-period-1
            program-period-2
            [:duo:aangebodenHOOpleidingCohort
             [:duo:cohortcode "1234qwe12"]
             [:duo:cohortstatus "O"]
             [:duo:kenmerken
              [:duo:kenmerknaam "deelnemersplaatsen"]
              [:duo:kenmerkwaardeGetal 200]]
             [:duo:kenmerken
              [:duo:kenmerknaam "opleidingsvorm"]
              [:duo:kenmerkwaardeEnumeratiewaarde "KLASSIKAAL"]]
             [:duo:beginAanmeldperiode "2019-05-01"]
             [:duo:flexibeleInstroom
              [:duo:beginInstroomperiode "2019-08-24"]
              [:duo:eindeInstroomperiode "2019-08-24"]]
             [:duo:eindeAanmeldperiode "2019-08-01"]
             [:duo:toestemmingVereistVoorAanmelding "JA"]
             [:duo:einddatum "2023-06-15"]
             [:duo:prijs
              [:duo:soort "TOTALE_VERPLICHTE_KOSTEN"]
              [:duo:bedrag "340.84"]]]
            [:duo:kenmerken [:duo:kenmerknaam "eigenAangebodenOpleidingSleutel"] [:duo:kenmerkwaardeTekst "20010000-0000-0000-0000-000000000000"]]
            [:duo:kenmerken [:duo:kenmerknaam "laatsteInstroomdatum"] [:duo:kenmerkwaardeDatum "2022-08-24"]]
            [:duo:kenmerken [:duo:kenmerknaam "vorm"] [:duo:kenmerkwaardeEnumeratiewaarde "VOLTIJD"]]
            [:duo:kenmerken [:duo:kenmerknaam "voertaal"] [:duo:kenmerkwaardeEnumeratiewaarde "NLD"]]
            [:duo:kenmerken [:duo:kenmerknaam "voertaal"] [:duo:kenmerkwaardeEnumeratiewaarde "ENG"]]]

           ;; teaching languages in rio consumer override teaching language in program
           (-> (test-loader "20010000-0000-0000-0000-000000000000" "programme")
               (assoc-in [:consumer :lastStartDate] "2022-08-24")
               (assoc-in [:consumer :teachingLanguages] ["nld", "eng"])
               (assoc :teachingLanguages "fra")
               (aangeboden-opl/->aangeboden-opleiding :programme "1234O1234" {::ooapi-v6/specification-type "programme"})))))

  (testing "program with too many teaching languages"
    (is (thrown? clojure.lang.ExceptionInfo
                 (-> (test-loader "20010000-0000-0000-0000-000000000000" "programme")
                     (assoc-in [:consumer :teachingLanguages] ["nld", "eng", "fra", "esp"])
                     (aangeboden-opl/->aangeboden-opleiding :programme "1234O1234" {::ooapi-v6/specification-type "programme"})))))

  (testing "program with nonstandard mode of delivery"
    (is (= [:duo:aangebodenHOOpleiding
            [:duo:aangebodenOpleidingCode "20010000-0000-0000-0000-000000000000"]
            [:duo:onderwijsaanbiedercode "110A133"]
            [:duo:onderwijslocatiecode "123X122"]
            [:duo:begindatum "2019-08-24"]
            [:duo:eersteInstroomDatum "2019-08-24"]
            [:duo:einddatum "2022-08-31"]
            [:duo:opleidingseenheidSleutel "1234O1234"]
            program-period-1
            program-period-2
            program-cohort-1
            [:duo:kenmerken [:duo:kenmerknaam "eigenAangebodenOpleidingSleutel"] [:duo:kenmerkwaardeTekst "20010000-0000-0000-0000-000000000000"]]
            [:duo:kenmerken [:duo:kenmerknaam "vorm"] [:duo:kenmerkwaardeEnumeratiewaarde "VOLTIJD"]]
            [:duo:kenmerken [:duo:kenmerknaam "voertaal"] [:duo:kenmerkwaardeEnumeratiewaarde "NLD"]]]
           (-> (test-loader "20010000-0000-0000-0000-000000000000" "programme")
               (assoc-in [:offerings 0 :consumer :modesOfDelivery] ["coaching"])
               (aangeboden-opl/->aangeboden-opleiding :programme "1234O1234" {::ooapi-v6/specification-type "programme"})))))

  (testing "program with mode of delivery in consumer"
    (let [mode-of-delivery-loader
          #(let [json (ooapi.loader/ooapi-file-loader %)]
             (if (#{"programme-offerings" "course-offerings"} (::ooapi/type %))
               (-> json
                   (update-in [:items 0] dissoc :modesOfDelivery)
                   (assoc-in [:items 0 :consumer :modesOfDelivery] ["coaching"]))
               json))]
      (is (= [:duo:aangebodenHOOpleiding
              [:duo:aangebodenOpleidingCode "20010000-0000-0000-0000-000000000000"]
              [:duo:onderwijsaanbiedercode "110A133"]
              [:duo:onderwijslocatiecode "123X122"]
              [:duo:begindatum "2019-08-24"]
              [:duo:eersteInstroomDatum "2019-08-24"]
              [:duo:einddatum "2022-08-31"]
              [:duo:opleidingseenheidSleutel "1234O1234"]
              program-period-1
              program-period-2
              program-cohort-1
              [:duo:kenmerken [:duo:kenmerknaam "eigenAangebodenOpleidingSleutel"] [:duo:kenmerkwaardeTekst "20010000-0000-0000-0000-000000000000"]]
              [:duo:kenmerken [:duo:kenmerknaam "vorm"] [:duo:kenmerkwaardeEnumeratiewaarde "VOLTIJD"]]
              [:duo:kenmerken [:duo:kenmerknaam "voertaal"] [:duo:kenmerkwaardeEnumeratiewaarde "NLD"]]]

             (helper/with-ooapi-loader mode-of-delivery-loader
               (-> (ooapi.loader/load-entities
                    {::ooapi/id "20010000-0000-0000-0000-000000000000" ::ooapi/type "programme"})
                   ::ooapi/entity
                   (aangeboden-opl/->aangeboden-opleiding :programme "1234O1234" {::ooapi-v6/specification-type "programme"})))))))

  (testing "private program does not include nlqf and eqf fields"
    (let [result (-> {::ooapi/id "10020000-0000-0000-0000-000000000000" ::ooapi/type "programme" :rio-type :oe}
                     ooapi.loader/ooapi-file-loader
                     opl-eenh/education-specification->opleidingseenheid)
          result-keys (->> (rest result)
                           (filter vector?)
                           (map first)
                           set)]
      (is (not (contains? result-keys :duo:nlqf)) "Private program should not have nlqf field")
      (is (not (contains? result-keys :duo:eqf)) "Private program should not have eqf field")
      (is (= (first result) :duo:particuliereOpleiding) "Result should be a particuliereOpleiding"))))

(deftest level-sector-mapping-test
  (testing "level-sector-mapping for undefined"
    (is (= "ONBEPAALD" (rio-helper-v6/level-sector-mapping "undefined" nil))))

  (testing "level-sector-mapping for NT2"
    (is (= "NT2-I" (rio-helper-v6/level-sector-mapping "nt2_1" nil)))
    (is (= "NT2-II" (rio-helper-v6/level-sector-mapping "nt2_2" nil))))

  (testing "level-sector-mapping for MBO"
    (is (= "MBO" (rio-helper-v6/level-sector-mapping "secondary_vocational_education" "secondary_vocational_education")))
    (is (= "MBO-1" (rio-helper-v6/level-sector-mapping "secondary_vocational_education_1" "secondary_vocational_education")))
    (is (= "MBO-4" (rio-helper-v6/level-sector-mapping "secondary_vocational_education_4" "secondary_vocational_education"))))

  (testing "level-sector-mapping for HBO"
    (is (= "HBO-AD" (rio-helper-v6/level-sector-mapping "associate_degree" "higher_professional_education")))
    (is (= "HBO-BA" (rio-helper-v6/level-sector-mapping "bachelor" "higher_professional_education")))
    (is (= "HBO-MA" (rio-helper-v6/level-sector-mapping "master" "higher_professional_education"))))

  (testing "level-sector-mapping for WO"
    (is (= "WO-BA" (rio-helper-v6/level-sector-mapping "bachelor" "university_education")))
    (is (= "WO-MA" (rio-helper-v6/level-sector-mapping "master" "university_education")))
    (is (= "WO-PM" (rio-helper-v6/level-sector-mapping "doctoral" "university_education"))))

  (testing "level-sector-mapping with invalid combinations"
    (is (nil? (rio-helper-v6/level-sector-mapping "invalid" "secondary_vocational_education")))
    (is (nil? (rio-helper-v6/level-sector-mapping "bachelor" "invalid_sector")))))
