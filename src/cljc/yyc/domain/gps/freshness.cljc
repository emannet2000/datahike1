(ns yyc.domain.gps.freshness)

(defn classify
  "now, recorded-at, and threshold-ms are epoch millis.
   threshold-ms nil means the setting is not configured."
  [recorded-at now tracking-active? threshold-ms]
  (cond
    (nil? threshold-ms) :unconfigured
    (nil? recorded-at) :none
    (not tracking-active?) :last-known
    (< (+ recorded-at threshold-ms) now) :stale
    :else :live))

(defn fleet-member?
  "A driver with no active tracked shipment is not a fleet-map truck."
  [shipment]
  (and (nil? (:shipment/closed-as shipment))
       (not= :completed (:shipment/operational-status shipment))
       (true? (:shipment/tracking-active shipment))))
