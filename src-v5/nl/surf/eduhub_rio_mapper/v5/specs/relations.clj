(ns nl.surf.eduhub-rio-mapper.v5.specs.relations
  (:require [clojure.spec.alpha :as s]
            [nl.surf.eduhub-rio-mapper.RelationChild :as-alias RelationChild]
            [nl.surf.eduhub-rio-mapper.RelationParent :as-alias RelationParent]))

(s/def ::educationSpecificationType #(= % "program"))
(s/def ::RelationParent/educationSpecificationSubType nil?)
(s/def ::RelationChild/educationSpecificationSubType #(= % "variant"))
(s/def ::parent (s/keys :req-un [::educationSpecificationType]
                                 :opt-un [::RelationParent/educationSpecificationSubType]))
(s/def ::child (s/keys :req-un [::educationSpecificationType]
                                :opt-un [::RelationChild/educationSpecificationSubType]))
