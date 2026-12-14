(ns yyc.domain.shipment.decide
  (:require [yyc.domain.authz :as authz]
            [yyc.domain.command :as command]
            [yyc.domain.shipment.transitions :as shipment]))

(def command->event
  {:arrive-pickup   :shipment.arrived-pickup
   :confirm-pickup  :shipment.picked-up
   :start-transit   :shipment.transit-started
   :arrive-delivery :shipment.arrived-delivery
   :submit-pod      :shipment.delivered
   :verify          :shipment.completed})

(defn- version-cas [ship]
  {:op :cas
   :lookup [:shipment/id (:shipment/id ship)]
   :attribute :shipment/version
   :old (:shipment/version ship)
   :new (inc (:shipment/version ship))})

(defn- tracking-off-change [ship]
  {:op :cas
   :lookup [:shipment/id (:shipment/id ship)]
   :attribute :shipment/tracking-active
   :old (:shipment/tracking-active ship)
   :new false})

(defn advance
  "command is a progress keyword or :start-tracking / :stop-tracking.
   Entering :delivered forces tracking off."
  [view command]
  (or (command/begin view)
      (let [ship (:shipment view)
            actor (:actor view)]
        (or (command/version-conflict (:shipment/version ship) (:expected-version view))
            (cond
              (not (authz/assigned-driver? actor ship))
              (if (= :driver (:role actor))
                {:error {:code :forbidden}}
                {:error {:code :not-found}})

              (#{:start-tracking :stop-tracking} command)
              (let [moved (shipment/tracking-to ship command)]
                (if (:error moved)
                  moved
                  {:result (assoc moved
                                  :shipment/id (:shipment/id ship)
                                  :shipment/version (inc (:shipment/version ship))
                                  :shipment/operational-status (:shipment/operational-status ship))
                   :changes (cond-> [(version-cas ship)
                                     {:op :cas
                                      :lookup [:shipment/id (:shipment/id ship)]
                                      :attribute :shipment/tracking-active
                                      :old (:shipment/tracking-active ship)
                                      :new (:tracking-active moved)}]
                              (and (= command :start-tracking)
                                   (nil? (:shipment/tracking-started-at ship)))
                              (conj {:op :add
                                     :lookup [:shipment/id (:shipment/id ship)]
                                     :attribute :shipment/tracking-started-at
                                     :value (:now view)})
                              (= command :stop-tracking)
                              (conj {:op :add
                                     :lookup [:shipment/id (:shipment/id ship)]
                                     :attribute :shipment/tracking-stopped-at
                                     :value (:now view)}))
                   :events [{:event/name (if (= command :start-tracking)
                                           :shipment.tracking-started
                                           :shipment.tracking-stopped)
                             :event/aggregate-type :shipment
                             :event/aggregate-id (:shipment/id ship)
                             :event/payload {:cause :driver
                                             :shipment-id (:shipment/id ship)
                                             :store-id (:store-id ship)
                                             :at (:now view)}}]
                   :audit [{:audit/action (if (= command :start-tracking)
                                            :shipment/track-start
                                            :shipment/track-stop)
                            :audit/entity-type :shipment
                            :audit/entity-id (:shipment/id ship)}]}))

              :else
              (let [moved (shipment/progress-to ship command)]
                (cond
                  (:error moved) moved

                  (and (= command :submit-pod)
                       (not= :proof-of-delivery (:document/type (:pod-document view))))
                  {:error {:code :validation :field :document}}

                  (and (= command :submit-pod)
                       (not= (:shipment/id ship) (:document/shipment (:pod-document view))))
                  {:error {:code :validation :field :document}}

                  :else
                  {:result {:shipment/id (:shipment/id ship)
                            :shipment/operational-status (:to moved)
                            :shipment/version (inc (:shipment/version ship))
                            :shipment/tracking-active (if (= command :submit-pod)
                                                       false
                                                       (:shipment/tracking-active ship))}
                   :changes (cond-> [(version-cas ship)
                                     {:op :cas
                                      :lookup [:shipment/id (:shipment/id ship)]
                                      :attribute :shipment/operational-status
                                      :old (:shipment/operational-status ship)
                                      :new (:to moved)}
                                     {:op :entity
                                      :map {:delivery-event/id (:delivery-event-id view)
                                            :delivery-event/shipment [:shipment/id (:shipment/id ship)]
                                            :delivery-event/type (command->event command)
                                            :delivery-event/actor [:user/id (:user-id actor)]
                                            :delivery-event/occurred-at (:now view)}}]
                              (= command :submit-pod)
                              (into [(tracking-off-change ship)
                                     {:op :add
                                      :lookup [:shipment/id (:shipment/id ship)]
                                      :attribute :shipment/pod-document
                                      :value [:document/id (:document/id (:pod-document view))]}
                                     {:op :add
                                      :lookup [:shipment/id (:shipment/id ship)]
                                      :attribute :shipment/delivered-at
                                      :value (:now view)}]))
                   :events [{:event/name (command->event command)
                             :event/aggregate-type :shipment
                             :event/aggregate-id (:shipment/id ship)
                             :event/payload (cond-> {:shipment-id (:shipment/id ship)
                                                     :store-id (:store-id ship)
                                                     :at (:now view)}
                                              (= command :submit-pod)
                                              (assoc :document-id (:document/id (:pod-document view))))}]
                   :audit [{:audit/action (keyword "shipment" (name command))
                            :audit/entity-type :shipment
                            :audit/entity-id (:shipment/id ship)}]})))))))

(defn verify
  "Broker only. Records the frozen cents on the event. Does not create payments."
  [view]
  (or (command/begin view)
      (let [ship (:shipment view)
            actor (:actor view)
            assignment (:assignment view)
            moved (shipment/progress-to ship :verify)]
        (or (command/version-conflict (:shipment/version ship) (:expected-version view))
            (cond
              (not (authz/permitted? actor :shipment/verify))
              {:error {:code :forbidden}}

              (not (authz/broker? actor))
              {:error {:code :not-found}}

              (:error moved) moved

              :else
              {:result {:shipment/id (:shipment/id ship)
                        :shipment/operational-status :completed
                        :shipment/version (inc (:shipment/version ship))
                        :shipment/tracking-active false
                        :shipment/verified-at (:now view)}
               :changes [(version-cas ship)
                         {:op :cas
                          :lookup [:shipment/id (:shipment/id ship)]
                          :attribute :shipment/operational-status
                          :old :delivered
                          :new :completed}
                         (tracking-off-change ship)
                         {:op :add
                          :lookup [:shipment/id (:shipment/id ship)]
                          :attribute :shipment/verified-by
                          :value [:user/id (:user-id actor)]}
                         {:op :add
                          :lookup [:shipment/id (:shipment/id ship)]
                          :attribute :shipment/verified-at
                          :value (:now view)}
                         {:op :entity
                          :map {:delivery-event/id (:delivery-event-id view)
                                :delivery-event/shipment [:shipment/id (:shipment/id ship)]
                                :delivery-event/type :shipment.completed
                                :delivery-event/actor [:user/id (:user-id actor)]
                                :delivery-event/occurred-at (:now view)}}]
               :events [{:event/name :shipment.completed
                         :event/aggregate-type :shipment
                         :event/aggregate-id (:shipment/id ship)
                         :event/payload {:shipment-id (:shipment/id ship)
                                         :assignment-id (:assignment/id assignment)
                                         :store-id (:store-id ship)
                                         :driver-id (:driver-id ship)
                                         :carrier-id (:carrier-id assignment)
                                         :carrier-amount-cents (:assignment/carrier-amount-cents assignment)
                                         :fee-cents (:assignment/fee-cents assignment)
                                         :store-amount-cents (:assignment/store-amount-cents assignment)
                                         :currency :CAD
                                         :fee-rule-id (:assignment/fee-rule-id assignment)}}]
               :audit [{:audit/action :shipment/verify
                        :audit/entity-type :shipment
                        :audit/entity-id (:shipment/id ship)}]})))))
