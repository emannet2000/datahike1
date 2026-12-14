(ns yyc.domain.payment)

(defn- direction-cents [payload direction]
  (if (= direction :store-charge)
    (:store-amount-cents payload)
    (:carrier-amount-cents payload)))

(defn record-obligations
  "Copies frozen cents off the shipment.completed event. Does not call fee/compute.
   :payment/tax-cents is not asserted. A direction that already exists is skipped."
  [{:keys [event existing-directions payment-ids broker-id]}]
  (if (not= :shipment.completed (:event/name event))
    {:error {:code :validation}}
    (let [payload (:event/payload event)
          missing (vec (remove (set existing-directions) [:store-charge :carrier-payout]))]
      {:result {:assignment-id (:assignment-id payload)
                :recorded missing}
       :changes (mapv (fn [direction id]
                        {:op :entity
                         :map {:payment/id id
                               :payment/assignment [:assignment/id (:assignment-id payload)]
                               :payment/shipment [:shipment/id (:shipment-id payload)]
                               :payment/direction direction
                               :payment/amount-cents (direction-cents payload direction)
                               :payment/status :obligation
                               :payment/payer (if (= direction :store-charge)
                                                [:organization/id (:store-id payload)]
                                                [:organization/id broker-id])
                               :payment/payee (if (= direction :store-charge)
                                                [:organization/id broker-id]
                                                [:organization/id (:carrier-id payload)])}})
                      missing
                      payment-ids)
       :events (mapv (fn [direction id]
                       {:event/name :payment.obligation-recorded
                        :event/aggregate-type :payment
                        :event/aggregate-id id
                        :event/payload {:payment-id id
                                        :assignment-id (:assignment-id payload)
                                        :direction direction
                                        :amount-cents (direction-cents payload direction)}})
                     missing
                     payment-ids)
       :audit []})))
