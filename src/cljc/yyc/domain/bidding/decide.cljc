(ns yyc.domain.bidding.decide
  (:require [yyc.domain.authz :as authz]
            [yyc.domain.bidding.eligibility :as eligibility]
            [yyc.domain.bidding.transitions :as bid-tx]
            [yyc.domain.command :as command]
            [yyc.domain.freight.transitions :as freight]
            [yyc.domain.transition :as transition]))

(defn- owning-driver? [actor bid]
  (and (= :driver (:role actor))
       (= (:driver-id actor) (:bid/driver bid))))

(defn- live-request? [request]
  (= :open (:freight-request/status request)))

(defn submit-bid [view]
  (or (command/begin view)
      (let [request (:request view)
            actor (:actor view)]
        (cond
          (not (authz/permitted? actor :bid/submit))
          {:error {:code :forbidden}}

          (nil? request)
          {:error {:code :not-found}}

          (not (live-request? request))
          {:error {:code :illegal-transition
                   :from (:freight-request/status request)
                   :command :submit-bid}}

          (not (pos? (:amount-cents view)))
          {:error {:code :validation :field :amount-cents}}

          (not= :CAD (:currency view :CAD))
          {:error {:code :validation :field :currency}}

          (:existing-live-bid view)
          {:error {:code :conflict}}

          (not (eligibility/eligible? view))
          {:error {:code :eligibility-failed}}

          :else
          {:result {:bid/id (:bid-id view)
                    :bid/status :submitted
                    :bid/revision 1
                    :bid/amount-cents (:amount-cents view)
                    :bid/currency :CAD
                    :freight-request/id (:freight-request/id request)}
           :changes [{:op :entity
                      :map {:bid/id (:bid-id view)
                            :bid/freight-request [:freight-request/id (:freight-request/id request)]
                            :bid/driver [:driver/id (:driver-id actor)]
                            :bid/carrier [:organization/id (:carrier-id view)]
                            :bid/vehicle [:vehicle/id (:vehicle-id view)]
                            :bid/amount-cents (:amount-cents view)
                            :bid/currency :CAD
                            :bid/status :submitted
                            :bid/revision 1
                            :bid/expires-at (:expires-at view)}}]
           :events [{:event/name :bid.submitted
                     :event/aggregate-type :bid
                     :event/aggregate-id (:bid-id view)
                     :event/payload {:bid-id (:bid-id view)
                                     :freight-request-id (:freight-request/id request)
                                     :driver-id (:driver-id actor)
                                     :amount-cents (:amount-cents view)
                                     :store-id (:store-id request)}}]
           :audit [{:audit/action :bid/submit
                    :audit/entity-type :bid
                    :audit/entity-id (:bid-id view)}]}))))

(defn revise-bid [view]
  (or (command/begin view)
      (let [bid (:bid view)
            request (:request view)
            actor (:actor view)
            moved (transition/move bid-tx/table (:bid/status bid) :revise)]
        (cond
          (not (owning-driver? actor bid))
          (if (= :driver (:role actor))
            {:error {:code :forbidden}}
            {:error {:code :not-found}})

          (not (authz/permitted? actor :bid/revise))
          {:error {:code :forbidden}}

          (not (live-request? request))
          {:error {:code :illegal-transition
                   :from (:freight-request/status request)
                   :command :revise}}

          (not (pos? (:amount-cents view)))
          {:error {:code :validation :field :amount-cents}}

          (:error moved) moved

          :else
          {:result {:bid/id (:bid/id bid)
                    :bid/status :updated
                    :bid/revision (inc (:bid/revision bid))
                    :bid/amount-cents (:amount-cents view)
                    :bid/currency :CAD}
           :changes [{:op :cas
                      :lookup [:bid/id (:bid/id bid)]
                      :attribute :bid/status
                      :old (:bid/status bid)
                      :new :updated}
                     {:op :cas
                      :lookup [:bid/id (:bid/id bid)]
                      :attribute :bid/revision
                      :old (:bid/revision bid)
                      :new (inc (:bid/revision bid))}
                     {:op :add
                      :lookup [:bid/id (:bid/id bid)]
                      :attribute :bid/amount-cents
                      :value (:amount-cents view)}]
           :events [{:event/name :bid.updated
                     :event/aggregate-type :bid
                     :event/aggregate-id (:bid/id bid)
                     :event/payload {:bid-id (:bid/id bid)
                                     :amount-cents (:amount-cents view)
                                     :revision (inc (:bid/revision bid))
                                     :store-id (:store-id request)
                                     :freight-request-id (:freight-request/id request)}}]
           :audit [{:audit/action :bid/revise
                    :audit/entity-type :bid
                    :audit/entity-id (:bid/id bid)}]}))))

(defn withdraw-bid [view]
  (or (command/begin view)
      (let [bid (:bid view)
            request (:request view)
            actor (:actor view)
            moved (transition/move bid-tx/table (:bid/status bid) :withdraw)]
        (cond
          (not (owning-driver? actor bid))
          (if (= :driver (:role actor))
            {:error {:code :forbidden}}
            {:error {:code :not-found}})

          (not (live-request? request))
          {:error {:code :illegal-transition
                   :from (:freight-request/status request)
                   :command :withdraw}}

          (:error moved) moved

          :else
          {:result {:bid/id (:bid/id bid) :bid/status :withdrawn}
           :changes [{:op :cas
                      :lookup [:bid/id (:bid/id bid)]
                      :attribute :bid/status
                      :old (:bid/status bid)
                      :new :withdrawn}]
           :events [{:event/name :bid.withdrawn
                     :event/aggregate-type :bid
                     :event/aggregate-id (:bid/id bid)
                     :event/payload {:bid-id (:bid/id bid)
                                     :store-id (:store-id request)}}]
           :audit [{:audit/action :bid/withdraw
                    :audit/entity-type :bid
                    :audit/entity-id (:bid/id bid)}]}))))

(defn rebid [view]
  (or (command/begin view)
      (let [bid (:bid view)
            request (:request view)
            actor (:actor view)
            moved (transition/move bid-tx/table (:bid/status bid) :rebid)]
        (cond
          (not (owning-driver? actor bid))
          (if (= :driver (:role actor))
            {:error {:code :forbidden}}
            {:error {:code :not-found}})

          (not (live-request? request))
          {:error {:code :illegal-transition
                   :from (:freight-request/status request)
                   :command :rebid}}

          (not (eligibility/eligible? view))
          {:error {:code :eligibility-failed}}

          (:error moved) moved

          :else
          {:result {:bid/id (:bid/id bid)
                    :bid/status :submitted
                    :bid/revision (inc (:bid/revision bid))}
           :changes [{:op :cas
                      :lookup [:bid/id (:bid/id bid)]
                      :attribute :bid/status
                      :old (:bid/status bid)
                      :new :submitted}
                     {:op :cas
                      :lookup [:bid/id (:bid/id bid)]
                      :attribute :bid/revision
                      :old (:bid/revision bid)
                      :new (inc (:bid/revision bid))}]
           :events [{:event/name :bid.submitted
                     :event/aggregate-type :bid
                     :event/aggregate-id (:bid/id bid)
                     :event/payload {:bid-id (:bid/id bid)
                                     :freight-request-id (:freight-request/id request)
                                     :driver-id (:bid/driver bid)
                                     :amount-cents (:bid/amount-cents bid)
                                     :store-id (:store-id request)
                                     :rebid true}}]
           :audit [{:audit/action :bid/rebid
                    :audit/entity-type :bid
                    :audit/entity-id (:bid/id bid)}]}))))

(defn accept-bid
  "Pure. Accept is a store command. It does not create an assignment or a shipment.
   It does not reject the other bids."
  [view]
  (or (command/begin view)
      (let [request (:request view)
            bid (:bid view)]
        (cond
          (not (authz/permitted? (:actor view) :bid/accept))
          {:error {:code :forbidden}}

          (not (authz/same-store? (:actor view) request))
          {:error {:code :not-found}}

          (not= (:freight-request/id request)
                (:bid/freight-request bid))
          {:error {:code :not-found}}

          :else
          (let [request-move (transition/move freight/table
                                              (:freight-request/status request)
                                              :accept-bid)
                bid-move (transition/move bid-tx/table (:bid/status bid) :accept)]
            (or (command/version-conflict (:freight-request/version request)
                                          (:expected-version view))
                (cond
                  (:error request-move) request-move
                  (:error bid-move) bid-move
                  (not (eligibility/eligible? view))
                  {:error {:code :eligibility-failed}}
                  (some? (:freight-request/accepted-bid request))
                  {:error {:code :conflict}}
                  :else
                  {:result {:freight-request/id (:freight-request/id request)
                            :freight-request/status :award-pending
                            :freight-request/version (inc (:freight-request/version request))
                            :freight-request/accepted-bid (:bid/id bid)
                            :bid/status :accepted}
                   :changes
                   [{:op :cas
                     :lookup [:freight-request/id (:freight-request/id request)]
                     :attribute :freight-request/status
                     :old :open
                     :new :award-pending}
                    {:op :cas
                     :lookup [:freight-request/id (:freight-request/id request)]
                     :attribute :freight-request/version
                     :old (:freight-request/version request)
                     :new (inc (:freight-request/version request))}
                    {:op :add
                     :lookup [:freight-request/id (:freight-request/id request)]
                     :attribute :freight-request/accepted-bid
                     :value [:bid/id (:bid/id bid)]}
                    {:op :cas
                     :lookup [:bid/id (:bid/id bid)]
                     :attribute :bid/status
                     :old (:bid/status bid)
                     :new :accepted}]
                   :events [{:event/name :bid.accepted
                             :event/aggregate-type :freight-request
                             :event/aggregate-id (:freight-request/id request)
                             :event/payload {:bid-id (:bid/id bid)
                                             :amount-cents (:bid/amount-cents bid)
                                             :driver-id (:bid/driver bid)
                                             :store-id (:store-id request)}}]
                   :audit [{:audit/action :bid/accept
                            :audit/entity-type :freight-request
                            :audit/entity-id (:freight-request/id request)}]})))))))

(defn expire-bid [view]
  (or (command/begin view)
      (let [bid (:bid view)
            moved (transition/move bid-tx/table (:bid/status bid) :expire)]
        (cond
          (:error moved) moved
          (nil? (:bid/expires-at bid))
          {:error {:code :illegal-transition :from (:bid/status bid) :command :expire}}
          (< (:now view) (:bid/expires-at bid))
          {:error {:code :illegal-transition :from (:bid/status bid) :command :expire}}
          :else
          {:result {:bid/id (:bid/id bid) :bid/status :expired}
           :changes [{:op :cas
                      :lookup [:bid/id (:bid/id bid)]
                      :attribute :bid/status
                      :old (:bid/status bid)
                      :new :expired}]
           :events [{:event/name :bid.expired
                     :event/aggregate-type :bid
                     :event/aggregate-id (:bid/id bid)
                     :event/payload {:bid-id (:bid/id bid)
                                     :driver-id (:bid/driver bid)}}]
           :audit [{:audit/action :bid/expire
                    :audit/entity-type :bid
                    :audit/entity-id (:bid/id bid)}]}))))
