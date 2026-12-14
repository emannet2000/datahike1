(ns yyc.domain.exception.decide
  (:require [clojure.string :as str]
            [yyc.domain.authz :as authz]
            [yyc.domain.command :as command]))

(defn report [view]
  (or (command/begin view)
      (let [actor (:actor view)
            ship (:shipment view)
            description (:description view)]
        (cond
          (not (authz/permitted? actor :exception/report))
          {:error {:code :forbidden}}

          (not (authz/visible? actor ship))
          {:error {:code :not-found}}

          (and (= :driver (:role actor))
               (not (authz/assigned-driver? actor ship)))
          {:error {:code :not-found}}

          (str/blank? description)
          {:error {:code :validation :field :description}}

          :else
          (let [event-id (:event-id view)]
            {:result {:exception/kind :reported-problem
                      :exception/status :open
                      :shipment/id (:shipment/id ship)}
             :changes []
             :events [{:event/name :problem.reported
                       :event/id event-id
                       :event/aggregate-type :shipment
                       :event/aggregate-id (:shipment/id ship)
                       :event/payload {:shipment-id (:shipment/id ship)
                                       :description description
                                       :cause :reported
                                       :event-id event-id}}]
             :audit [{:audit/action :exception/report
                      :audit/entity-type :shipment
                      :audit/entity-id (:shipment/id ship)}]
             :exception {:exception/kind :reported-problem
                         :exception/severity :attention
                         :exception/responsible-party :broker
                         :exception/description description
                         :exception/dedupe-key (str "reported:" (:shipment/id ship) ":" event-id)
                         :exception/shipment (:shipment/id ship)
                         :exception/freight-request (:freight-request/id (:request view))}})))))

(defn acknowledge [view]
  (or (command/begin view)
      (let [actor (:actor view)
            ex (:exception view)]
        (cond
          (not (authz/permitted? actor :exception/acknowledge))
          {:error {:code :forbidden}}

          (nil? ex)
          {:error {:code :not-found}}

          (not= :open (:exception/status ex))
          {:error {:code :illegal-transition
                   :from (:exception/status ex)
                   :command :acknowledge}}

          :else
          {:result {:exception/id (:exception/id ex)
                    :exception/status :acknowledged}
           :changes [{:op :cas
                      :lookup [:exception/id (:exception/id ex)]
                      :attribute :exception/status
                      :old :open
                      :new :acknowledged}
                     {:op :add
                      :lookup [:exception/id (:exception/id ex)]
                      :attribute :exception/acknowledged-at
                      :value (:now view)}
                     {:op :add
                      :lookup [:exception/id (:exception/id ex)]
                      :attribute :exception/acknowledged-by
                      :value [:user/id (:user-id actor)]}]
           :events [{:event/name :exception.acknowledged
                     :event/aggregate-type :exception
                     :event/aggregate-id (:exception/id ex)
                     :event/payload {:exception-id (:exception/id ex)
                                     :actor-user-id (:user-id actor)}}]
           :audit [{:audit/action :exception/acknowledge
                    :audit/entity-type :exception
                    :audit/entity-id (:exception/id ex)}]}))))

(defn resolve-exception [view]
  (or (command/begin view)
      (let [actor (:actor view)
            ex (:exception view)
            resolution (:resolution view)]
        (cond
          (not (authz/permitted? actor :exception/resolve))
          {:error {:code :forbidden}}

          (nil? ex)
          {:error {:code :not-found}}

          (not= :acknowledged (:exception/status ex))
          {:error {:code :illegal-transition
                   :from (:exception/status ex)
                   :command :resolve}}

          (str/blank? resolution)
          {:error {:code :validation :field :resolution}}

          :else
          {:result {:exception/id (:exception/id ex)
                    :exception/status :resolved}
           :changes [{:op :cas
                      :lookup [:exception/id (:exception/id ex)]
                      :attribute :exception/status
                      :old :acknowledged
                      :new :resolved}
                     {:op :add
                      :lookup [:exception/id (:exception/id ex)]
                      :attribute :exception/resolved-at
                      :value (:now view)}
                     {:op :add
                      :lookup [:exception/id (:exception/id ex)]
                      :attribute :exception/resolved-by
                      :value [:user/id (:user-id actor)]}
                     {:op :add
                      :lookup [:exception/id (:exception/id ex)]
                      :attribute :exception/resolution
                      :value resolution}]
           :events [{:event/name :exception.resolved
                     :event/aggregate-type :exception
                     :event/aggregate-id (:exception/id ex)
                     :event/payload {:exception-id (:exception/id ex)
                                     :actor-user-id (:user-id actor)}}]
           :audit [{:audit/action :exception/resolve
                    :audit/entity-type :exception
                    :audit/entity-id (:exception/id ex)}]}))))
