(ns yyc.domain.dispatch.decide
  (:require [yyc.domain.authz :as authz]
            [yyc.domain.bidding.eligibility :as eligibility]
            [yyc.domain.bidding.transitions :as bid-tx]
            [yyc.domain.command :as command]
            [yyc.domain.dispatch.fee :as fee]
            [yyc.domain.dispatch.transitions :as assignment]
            [yyc.domain.freight.transitions :as freight]
            [yyc.domain.shipment.transitions :as shipment]
            [yyc.domain.transition :as transition]))

(defn confirm-assignment
  "Pure. The bid id in the command must already be the accepted bid.
   Ids are supplied by the application. A replay does not mint a second assignment."
  [view]
  (or (command/begin view)
      (let [request (:request view)
            bid (:bid view)]
        (or (command/version-conflict (:freight-request/version request)
                                      (:expected-version view))
            (cond
              (not (authz/permitted? (:actor view) :assignment/confirm))
              {:error {:code :forbidden}}

              (not= (:freight-request/accepted-bid request) (:bid/id bid))
              {:error {:code :illegal-transition
                       :from (:freight-request/status request)
                       :command :confirm}}

              (:error (transition/move freight/table (:freight-request/status request) :confirm))
              (transition/move freight/table (:freight-request/status request) :confirm)

              (not= :accepted (:bid/status bid))
              {:error {:code :illegal-transition :from (:bid/status bid) :command :confirm}}

              (not (eligibility/eligible? view))
              {:result {:freight-request/status :award-pending
                        :freight-request/id (:freight-request/id request)
                        :eligibility-failed true}
               :changes []
               :events [{:event/name :assignment.eligibility-failed
                         :event/aggregate-type :freight-request
                         :event/aggregate-id (:freight-request/id request)
                         :event/payload {:bid-id (:bid/id bid)}}]
               :audit [{:audit/action :assignment/eligibility-failed
                        :audit/entity-type :freight-request
                        :audit/entity-id (:freight-request/id request)}]
               :exception {:exception/kind :assignment-eligibility-failed
                           :exception/severity :urgent
                           :exception/responsible-party :broker
                           :exception/dedupe-key (str "eligibility:"
                                                      (:freight-request/id request)
                                                      ":" (:bid/id bid))
                           :exception/shipment nil
                           :exception/freight-request (:freight-request/id request)}}

              :else
              (let [priced (fee/compute (:fee-rule view) (:bid/amount-cents bid))]
                (if (:error priced)
                  priced
                  {:result {:freight-request/id (:freight-request/id request)
                            :freight-request/status :awarded
                            :freight-request/version (inc (:freight-request/version request))
                            :assignment/id (:assignment-id view)
                            :assignment/status :confirmed
                            :shipment/id (:shipment-id view)
                            :shipment/operational-status :awaiting-pickup
                            :shipment/tracking-active false
                            :shipment/version 0
                            :assignment/carrier-amount-cents (:bid/amount-cents bid)
                            :assignment/fee-cents (:fee-cents priced)
                            :assignment/store-amount-cents (:store-amount-cents priced)
                            :assignment/fee-rule-id (:fee-rule-id priced)
                            :currency :CAD}
                   :changes
                   (into
                    [{:op :cas
                      :lookup [:freight-request/id (:freight-request/id request)]
                      :attribute :freight-request/status
                      :old :award-pending
                      :new :awarded}
                     {:op :cas
                      :lookup [:freight-request/id (:freight-request/id request)]
                      :attribute :freight-request/version
                      :old (:freight-request/version request)
                      :new (inc (:freight-request/version request))}
                     {:op :entity
                      :map {:assignment/id (:assignment-id view)
                            :assignment/freight-request [:freight-request/id (:freight-request/id request)]
                            :assignment/bid [:bid/id (:bid/id bid)]
                            :assignment/store [:organization/id (:store-id request)]
                            :assignment/driver [:driver/id (:bid/driver bid)]
                            :assignment/carrier [:organization/id (:bid/carrier bid)]
                            :assignment/vehicle [:vehicle/id (:bid/vehicle bid)]
                            :assignment/status :confirmed
                            :assignment/carrier-amount-cents (:bid/amount-cents bid)
                            :assignment/fee-cents (:fee-cents priced)
                            :assignment/store-amount-cents (:store-amount-cents priced)
                            :assignment/fee-rule-id (:fee-rule-id priced)
                            :assignment/confirmed-by [:user/id (:user-id (:actor view))]
                            :assignment/confirmed-at (:now view)}}
                     {:op :entity
                      :map {:shipment/id (:shipment-id view)
                            :shipment/assignment [:assignment/id (:assignment-id view)]
                            :shipment/freight-request [:freight-request/id (:freight-request/id request)]
                            :shipment/store [:organization/id (:store-id request)]
                            :shipment/driver [:driver/id (:bid/driver bid)]
                            :shipment/operational-status :awaiting-pickup
                            :shipment/tracking-active false
                            :shipment/version 0}}
                     {:op :add
                      :lookup [:assignment/id (:assignment-id view)]
                      :attribute :assignment/shipment
                      :value [:shipment/id (:shipment-id view)]}
                     {:op :add
                      :lookup [:freight-request/id (:freight-request/id request)]
                      :attribute :freight-request/assignment
                      :value [:assignment/id (:assignment-id view)]}
                     {:op :entity
                      :map {:delivery-event/id (:delivery-event-id view)
                            :delivery-event/shipment [:shipment/id (:shipment-id view)]
                            :delivery-event/type :shipment.created
                            :delivery-event/actor [:user/id (:user-id (:actor view))]
                            :delivery-event/occurred-at (:now view)}}]
                    (map (fn [other]
                           {:op :cas
                            :lookup [:bid/id (:bid/id other)]
                            :attribute :bid/status
                            :old (:bid/status other)
                            :new :rejected})
                         (:other-live-bids view)))
                   :events
                   (into
                    [{:event/name :assignment.confirmed
                      :event/aggregate-type :assignment
                      :event/aggregate-id (:assignment-id view)
                      :event/payload {:assignment-id (:assignment-id view)
                                      :shipment-id (:shipment-id view)
                                      :freight-request-id (:freight-request/id request)
                                      :store-id (:store-id request)
                                      :driver-id (:bid/driver bid)
                                      :carrier-id (:bid/carrier bid)
                                      :carrier-amount-cents (:bid/amount-cents bid)
                                      :fee-cents (:fee-cents priced)
                                      :store-amount-cents (:store-amount-cents priced)
                                      :currency :CAD
                                      :fee-rule-id (:fee-rule-id priced)}}
                     {:event/name :shipment.created
                      :event/aggregate-type :shipment
                      :event/aggregate-id (:shipment-id view)
                      :event/payload {:shipment-id (:shipment-id view)
                                      :operational-status :awaiting-pickup
                                      :store-id (:store-id request)
                                      :driver-id (:bid/driver bid)}}]
                    (map (fn [other]
                           {:event/name :bid.rejected
                            :event/aggregate-type :bid
                            :event/aggregate-id (:bid/id other)
                            :event/payload {:bid-id (:bid/id other)
                                            :freight-request-id (:freight-request/id request)
                                            :driver-id (:bid/driver other)
                                            :reason :assignment-confirmed}})
                         (:other-live-bids view)))
                   :audit [{:audit/action :assignment/confirm
                            :audit/entity-type :assignment
                            :audit/entity-id (:assignment-id view)}]})))))))

(defn refuse-assignment [view]
  (or (command/begin view)
      (let [request (:request view)
            bid (:bid view)
            actor (:actor view)
            moved (transition/move freight/table (:freight-request/status request) :refuse)]
        (or (command/version-conflict (:freight-request/version request)
                                      (:expected-version view))
            (cond
              (not (authz/permitted? actor :assignment/refuse))
              {:error {:code :forbidden}}

              (:error moved) moved

              (not= (:freight-request/accepted-bid request) (:bid/id bid))
              {:error {:code :illegal-transition
                       :from (:freight-request/status request)
                       :command :refuse}}

              :else
              (let [released (bid-tx/release-to bid)]
                {:result {:freight-request/id (:freight-request/id request)
                          :freight-request/status :open
                          :freight-request/version (inc (:freight-request/version request))
                          :freight-request/accepted-bid nil
                          :bid/id (:bid/id bid)
                          :bid/status released}
                 :changes [{:op :cas
                            :lookup [:freight-request/id (:freight-request/id request)]
                            :attribute :freight-request/status
                            :old :award-pending
                            :new :open}
                           {:op :cas
                            :lookup [:freight-request/id (:freight-request/id request)]
                            :attribute :freight-request/version
                            :old (:freight-request/version request)
                            :new (inc (:freight-request/version request))}
                           {:op :retract
                            :lookup [:freight-request/id (:freight-request/id request)]
                            :attribute :freight-request/accepted-bid
                            :value [:bid/id (:bid/id bid)]}
                           {:op :cas
                            :lookup [:bid/id (:bid/id bid)]
                            :attribute :bid/status
                            :old :accepted
                            :new released}]
                 :events [{:event/name :assignment.refused
                           :event/aggregate-type :freight-request
                           :event/aggregate-id (:freight-request/id request)
                           :event/payload {:freight-request-id (:freight-request/id request)
                                           :bid-id (:bid/id bid)
                                           :store-id (:store-id request)
                                           :driver-id (:bid/driver bid)}}]
                 :audit [{:audit/action :assignment/refuse
                          :audit/entity-type :freight-request
                          :audit/entity-id (:freight-request/id request)}]}))))))

(defn reopen [view]
  (or (command/begin view)
      (let [request (:request view)
            assignment (:assignment view)
            ship (:shipment view)
            actor (:actor view)
            moved (transition/move freight/table (:freight-request/status request) :reopen)]
        (or (command/version-conflict (:freight-request/version request)
                                      (:expected-version view))
            (cond
              (not (authz/permitted? actor :assignment/reopen))
              {:error {:code :forbidden}}

              (:error moved) moved

              (not (#{:cancelled :failed} (:assignment/status assignment)))
              {:error {:code :illegal-transition
                       :from (:assignment/status assignment)
                       :command :reopen}}

              (= :completed (:shipment/operational-status ship))
              {:error {:code :illegal-transition
                       :from :completed
                       :command :reopen}}

              :else
              {:result {:freight-request/id (:freight-request/id request)
                        :freight-request/status :open
                        :freight-request/version (inc (:freight-request/version request))
                        :freight-request/accepted-bid nil}
               :changes [{:op :cas
                          :lookup [:freight-request/id (:freight-request/id request)]
                          :attribute :freight-request/status
                          :old :awarded
                          :new :open}
                         {:op :cas
                          :lookup [:freight-request/id (:freight-request/id request)]
                          :attribute :freight-request/version
                          :old (:freight-request/version request)
                          :new (inc (:freight-request/version request))}
                         {:op :retract
                          :lookup [:freight-request/id (:freight-request/id request)]
                          :attribute :freight-request/accepted-bid
                          :value [:bid/id (:freight-request/accepted-bid request)]}
                         {:op :retract
                          :lookup [:freight-request/id (:freight-request/id request)]
                          :attribute :freight-request/assignment
                          :value [:assignment/id (:assignment/id assignment)]}]
               :events [{:event/name :freight-request.reopened
                         :event/aggregate-type :freight-request
                         :event/aggregate-id (:freight-request/id request)
                         :event/payload {:freight-request-id (:freight-request/id request)}}]
               :audit [{:audit/action :assignment/reopen
                        :audit/entity-type :freight-request
                        :audit/entity-id (:freight-request/id request)}]})))))

(defn- close-shipment-changes [ship now]
  (cond-> [{:op :add
            :lookup [:shipment/id (:shipment/id ship)]
            :attribute :shipment/closed-as
            :value :cancelled}
           {:op :cas
            :lookup [:shipment/id (:shipment/id ship)]
            :attribute :shipment/tracking-active
            :old (:shipment/tracking-active ship)
            :new false}
           {:op :cas
            :lookup [:shipment/id (:shipment/id ship)]
            :attribute :shipment/version
            :old (:shipment/version ship)
            :new (inc (:shipment/version ship))}
           {:op :add
            :lookup [:shipment/id (:shipment/id ship)]
            :attribute :shipment/tracking-stopped-at
            :value now}]
    true identity))

(defn- needs-replacement? [actor command]
  (or (and (= command :cancel) (= :driver (:role actor)))
      (= command :fail)))

(defn close-assignment
  "command is :cancel or :fail. Snapshot attributes are not in :changes."
  [view command]
  (or (command/begin view)
      (let [assignment (:assignment view)
            ship (:shipment view)
            actor (:actor view)
            moved (transition/move assignment/table (:assignment/status assignment) command)
            permission (if (= command :fail) :assignment/fail :assignment/cancel)]
        (cond
          (not (authz/permitted? actor permission))
          {:error {:code :forbidden}}

          (and (= command :cancel)
               (= :driver (:role actor))
               (not (authz/assigned-driver? actor ship)))
          {:error {:code :forbidden}}

          (and (= command :cancel)
               (not (authz/broker? actor))
               (not (authz/assigned-driver? actor ship)))
          {:error {:code :not-found}}

          (:error moved) moved

          (some? (:shipment/closed-as ship))
          {:error {:code :illegal-transition
                   :from (:shipment/operational-status ship)
                   :command command}}

          (and (= command :cancel)
               (not (#{:awaiting-pickup :at-pickup} (:shipment/operational-status ship))))
          {:error {:code :illegal-transition
                   :from (:shipment/operational-status ship)
                   :command command}}

          (and (= command :fail)
               (not (contains? shipment/before-delivered (:shipment/operational-status ship))))
          {:error {:code :illegal-transition
                   :from (:shipment/operational-status ship)
                   :command command}}

          :else
          (let [to (:to moved)
                event-name (if (= command :fail) :assignment.failed :assignment.cancelled)]
            {:result {:assignment/id (:assignment/id assignment)
                      :assignment/status to
                      :shipment/id (:shipment/id ship)
                      :shipment/operational-status (:shipment/operational-status ship)
                      :shipment/closed-as :cancelled
                      :shipment/tracking-active false}
             :changes (into
                       [{:op :cas
                         :lookup [:assignment/id (:assignment/id assignment)]
                         :attribute :assignment/status
                         :old :confirmed
                         :new to}
                        {:op :add
                         :lookup [:assignment/id (:assignment/id assignment)]
                         :attribute :assignment/closed-at
                         :value (:now view)}]
                       (close-shipment-changes ship (:now view)))
             :events (into
                      [{:event/name event-name
                        :event/aggregate-type :assignment
                        :event/aggregate-id (:assignment/id assignment)
                        :event/payload {:assignment-id (:assignment/id assignment)
                                        :shipment-id (:shipment/id ship)
                                        :actor-role (:role actor)
                                        :store-id (:store-id ship)
                                        :driver-id (:driver-id ship)}}
                       {:event/name :shipment.cancelled
                        :event/aggregate-type :shipment
                        :event/aggregate-id (:shipment/id ship)
                        :event/payload {:shipment-id (:shipment/id ship)
                                        :operational-status (:shipment/operational-status ship)
                                        :store-id (:store-id ship)}}]
                      [])
             :audit [{:audit/action (if (= command :fail) :assignment/fail :assignment/cancel)
                      :audit/entity-type :assignment
                      :audit/entity-id (:assignment/id assignment)}]
             :exception (when (needs-replacement? actor command)
                          {:exception/kind :assignment-needs-replacement
                           :exception/severity :urgent
                           :exception/responsible-party :broker
                           :exception/dedupe-key (str "replacement:" (:assignment/id assignment))
                           :exception/shipment (:shipment/id ship)
                           :exception/freight-request (:freight-request/id (:request view))})})))))
