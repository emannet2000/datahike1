(ns yyc.domain.bidding.eligibility)

(def required-document-types
  #{:identity :carrier-authority :insurance :vehicle-registration})

(defn unexpired?
  "Every instant in the view is epoch millis."
  [doc now-ms]
  (or (nil? (:document/expires-on doc))
      (<= now-ms (:document/expires-on doc))))

(defn eligible?
  "Fails closed. A missing required document type is not eligible.
   active-assignment? is computed by the query side."
  [{:keys [driver carrier vehicle request documents now active-assignment?]}]
  (boolean
   (and (= :active (:driver/status driver))
        (= :active (:organization/status carrier))
        (= :carrier (:organization/type carrier))
        (= :active (:vehicle/status vehicle))
        (= (:driver/carrier driver) (:vehicle/carrier vehicle))
        (= (:freight-request/equipment-type request)
           (:vehicle/equipment-type vehicle))
        (every? (fn [doc-type]
                  (some #(and (= doc-type (:document/type %))
                              (unexpired? % now))
                        documents))
                required-document-types)
        (not active-assignment?))))
