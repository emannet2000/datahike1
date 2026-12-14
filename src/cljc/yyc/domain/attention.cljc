(ns yyc.domain.attention)

(def titles
  {:pickup-delay "Pickup delay"
   :delivery-delay "Delivery delay"
   :unexpected-stop "Unexpected stop"
   :missing-pod "Missing proof of delivery"
   :tracking-paused "Tracking paused"
   :assignment-needs-replacement "Assignment needs replacement"
   :assignment-eligibility-failed "Assignment eligibility failed"
   :payment-overdue "Payment overdue"
   :document-expired "Document expired"
   :reported-problem "Reported problem"})

(defn- exception-item [e]
  {:kind :exception
   :severity (:exception/severity e)
   :exception-id (:exception/id e)
   :exception-kind (:exception/kind e)
   :shipment-id (:exception/shipment e)
   :freight-request-id (:exception/freight-request e)
   :detected-at (:exception/detected-at e)
   :status (:exception/status e)
   :title (get titles (:exception/kind e) "Exception")})

(defn- award-item [request]
  {:kind :award-pending
   :severity :attention
   :freight-request-id (:freight-request/id request)
   :accepted-bid-id (:freight-request/accepted-bid request)
   :detected-at (or (:freight-request/published-at request)
                    (:freight-request/submitted-at request))
   :title "Assignment needs approval"})

(defn- pod-item [shipment]
  {:kind :pod-awaiting-verification
   :severity :attention
   :shipment-id (:shipment/id shipment)
   :freight-request-id (or (:freight-request/id shipment)
                          (:freight-request-id shipment)
                          (:shipment/freight-request shipment))
   :detected-at (:shipment/delivered-at shipment)
   :title "Proof of delivery needs verification"})

(defn items
  "Open and acknowledged exceptions, award-pending requests, and delivered shipments.
   Award approval and POD verification are attention items, not exception kinds."
  [{:keys [exceptions requests shipments]}]
  (vec
   (concat
    (map exception-item (remove #(= :resolved (:exception/status %)) exceptions))
    (map award-item (filter #(= :award-pending (:freight-request/status %)) requests))
    (map pod-item (filter #(= :delivered (:shipment/operational-status %)) shipments)))))
