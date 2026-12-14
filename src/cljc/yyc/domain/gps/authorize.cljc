(ns yyc.domain.gps.authorize)

;; OPEN-DEFAULT. Tightened only by config, and never copied into exception detectors.
(def max-future-ms 120000)
(def max-past-ms 86400000)
(def max-points 50)

(defn authorize-point [actor shipment]
  (cond
    (not= :driver (:role actor))
    {:error {:code :forbidden}}

    (not= (:driver-id actor) (:driver-id shipment))
    {:error {:code :not-found}}

    (or (some? (:shipment/closed-as shipment))
        (#{:delivered :completed} (:shipment/operational-status shipment))
        (not (:shipment/tracking-active shipment)))
    {:error {:code :illegal-transition
             :from (:shipment/operational-status shipment)
             :command :ingest-gps}}

    :else {:ok true}))

(defn point-error
  "Returns a rejection keyword or nil. Coordinates are not invented."
  [point now]
  (let [recorded (:recorded-at point)]
    (cond
      (not (number? recorded)) :validation
      (not (number? (:lat point))) :validation
      (not (number? (:lng point))) :validation
      (> (- recorded now) max-future-ms) :future
      (> (- now recorded) max-past-ms) :past
      :else nil)))
