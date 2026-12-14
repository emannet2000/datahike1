(ns yyc.domain.shipment.transitions
  (:require [yyc.domain.transition :as transition]))

(def progress
  {[:awaiting-pickup :arrive-pickup]  :at-pickup
   [:at-pickup :confirm-pickup]       :picked-up
   [:picked-up :start-transit]        :in-transit
   [:in-transit :arrive-delivery]     :at-delivery
   [:at-delivery :submit-pod]         :delivered
   [:delivered :verify]               :completed})

(def statuses
  #{:awaiting-pickup :at-pickup :picked-up :in-transit :at-delivery :delivered :completed})

(def commands
  #{:arrive-pickup :confirm-pickup :start-transit :arrive-delivery :submit-pod :verify})

(def tracking-off-statuses #{:delivered :completed})

(def before-delivered
  #{:awaiting-pickup :at-pickup :picked-up :in-transit :at-delivery})

(defn progress-to [shipment command]
  (cond
    (some? (:shipment/closed-as shipment))
    {:error {:code :illegal-transition
             :from (:shipment/operational-status shipment)
             :command command}}

    :else
    (transition/move progress
                     (:shipment/operational-status shipment)
                     command)))

(defn tracking-to [shipment command]
  (cond
    (or (some? (:shipment/closed-as shipment))
        (tracking-off-statuses (:shipment/operational-status shipment)))
    {:error {:code :illegal-transition
             :from (:shipment/operational-status shipment)
             :command command}}

    (= command :start-tracking) {:tracking-active true}
    (= command :stop-tracking) {:tracking-active false}
    :else {:error {:code :illegal-transition
                   :from (:shipment/operational-status shipment)
                   :command command}}))
