(ns yyc.domain.freight.decide
  (:require [clojure.string :as str]
            [yyc.domain.authz :as authz]
            [yyc.domain.command :as command]
            [yyc.domain.transition :as transition]
            [yyc.domain.freight.transitions :as freight]
            [yyc.domain.bidding.transitions :as bid-tx]))

(def equipment-types #{:reefer :dry-van :flatbed :tanker :container})

(defn- positive-decimal? [s]
  (and (string? s)
       (re-matches #"\d+(\.\d+)?" s)
       (try
         (pos? #?(:clj (Double/parseDouble s)
                  :cljs (js/parseFloat s)))
         (catch #?(:clj Throwable :cljs :default) _ false))))

(defn- window-ok? [start end]
  (and (number? start) (number? end) (< start end)))

(defn validate-draft [input]
  (cond
    (str/blank? (:cargo-description input))
    {:error {:code :validation :field :cargo-description}}

    (not (positive-decimal? (:quantity input)))
    {:error {:code :validation :field :quantity}}

    (str/blank? (:quantity-unit input))
    {:error {:code :validation :field :quantity-unit}}

    (not (and (number? (:weight-g input)) (pos? (:weight-g input))))
    {:error {:code :validation :field :weight-g}}

    (not (contains? equipment-types (:equipment-type input)))
    {:error {:code :validation :field :equipment-type}}

    (str/blank? (:pickup-address input))
    {:error {:code :validation :field :pickup-address}}

    (str/blank? (:delivery-address input))
    {:error {:code :validation :field :delivery-address}}

    (not (window-ok? (:pickup-window-start input) (:pickup-window-end input)))
    {:error {:code :validation :field :pickup-window}}

    (not (window-ok? (:delivery-window-start input) (:delivery-window-end input)))
    {:error {:code :validation :field :delivery-window}}

    (str/blank? (:pickup-timezone input))
    {:error {:code :validation :field :pickup-timezone}}

    (str/blank? (:delivery-timezone input))
    {:error {:code :validation :field :delivery-timezone}}

    (not (and (number? (:pickup-lat input)) (number? (:pickup-lng input))
              (number? (:delivery-lat input)) (number? (:delivery-lng input))))
    {:error {:code :validation :field :coordinates}}

    :else nil))

(defn- request-entity [input actor]
  {:freight-request/id (:request-id input)
   :freight-request/store [:organization/id (:organization-id actor)]
   :freight-request/created-by [:user/id (:user-id actor)]
   :freight-request/status :draft
   :freight-request/version 0
   :freight-request/cargo-description (:cargo-description input)
   :freight-request/quantity (:quantity input)
   :freight-request/quantity-unit (:quantity-unit input)
   :freight-request/weight-g (:weight-g input)
   :freight-request/equipment-type (:equipment-type input)
   :freight-request/vehicle-requirements-edn (:vehicle-requirements-edn input)
   :freight-request/instructions (:instructions input)
   :freight-request/pickup-address (:pickup-address input)
   :freight-request/pickup-lat (:pickup-lat input)
   :freight-request/pickup-lng (:pickup-lng input)
   :freight-request/pickup-timezone (:pickup-timezone input)
   :freight-request/delivery-address (:delivery-address input)
   :freight-request/delivery-lat (:delivery-lat input)
   :freight-request/delivery-lng (:delivery-lng input)
   :freight-request/delivery-timezone (:delivery-timezone input)
   :freight-request/pickup-window-start (:pickup-window-start input)
   :freight-request/pickup-window-end (:pickup-window-end input)
   :freight-request/delivery-window-start (:delivery-window-start input)
   :freight-request/delivery-window-end (:delivery-window-end input)})

(defn create
  "Store owner or staff. Creates a draft. Does not publish."
  [view]
  (or (command/begin view)
      (cond
        (not (authz/permitted? (:actor view) :freight/create))
        {:error {:code :forbidden}}

        (not= :store (:organization-type (:actor view)))
        {:error {:code :forbidden}}

        :else
        (if-let [bad (validate-draft view)]
          bad
          {:result {:freight-request/id (:request-id view)
                    :freight-request/status :draft
                    :freight-request/version 0
                    :store-id (:organization-id (:actor view))
                    :freight-request/submitted-at nil
                    :freight-request/accepted-bid nil}
           :changes [{:op :entity :map (request-entity view (:actor view))}]
           :events []
           :audit [{:audit/action :freight/create
                    :audit/entity-type :freight-request
                    :audit/entity-id (:request-id view)}]}))))

(def draft-keys
  [:cargo-description :quantity :quantity-unit :weight-g :equipment-type
   :vehicle-requirements-edn :instructions
   :pickup-address :pickup-lat :pickup-lng :pickup-timezone
   :delivery-address :delivery-lat :delivery-lng :delivery-timezone
   :pickup-window-start :pickup-window-end
   :delivery-window-start :delivery-window-end])

(defn- bare-draft [request]
  (into {}
        (map (fn [k]
               [k (get request (keyword "freight-request" (name k)))]))
        draft-keys))

(defn update-draft [view]
  (or (command/begin view)
      (let [request (:request view)
            actor (:actor view)]
        (or (command/version-conflict (:freight-request/version request) (:expected-version view))
            (cond
              (not (authz/permitted? actor :freight/update))
              {:error {:code :forbidden}}

              (not (authz/same-store? actor request))
              {:error {:code :not-found}}

              (not= :draft (:freight-request/status request))
              {:error {:code :illegal-transition
                       :from (:freight-request/status request)
                       :command :update}}

              :else
              (let [merged (merge (bare-draft request)
                                   (select-keys (:patch view) draft-keys))]
                (if-let [bad (validate-draft merged)]
                  bad
                  {:result {:freight-request/id (:freight-request/id request)
                            :freight-request/status :draft
                            :freight-request/version (inc (:freight-request/version request))}
                   :changes (into
                             [{:op :cas
                               :lookup [:freight-request/id (:freight-request/id request)]
                               :attribute :freight-request/version
                               :old (:freight-request/version request)
                               :new (inc (:freight-request/version request))}]
                             (keep (fn [[k v]]
                                     (when (some? v)
                                       {:op :add
                                        :lookup [:freight-request/id (:freight-request/id request)]
                                        :attribute (keyword "freight-request" (name k))
                                        :value v})))
                             merged)
                   :events []
                   :audit [{:audit/action :freight/update
                            :audit/entity-type :freight-request
                            :audit/entity-id (:freight-request/id request)}]})))))))

(defn submit [view]
  (or (command/begin view)
      (let [request (:request view)
            actor (:actor view)]
        (or (command/version-conflict (:freight-request/version request) (:expected-version view))
            (cond
              (not (authz/permitted? actor :freight/submit))
              {:error {:code :forbidden}}

              (not (authz/same-store? actor request))
              {:error {:code :not-found}}

              (not= :draft (:freight-request/status request))
              {:error {:code :illegal-transition
                       :from (:freight-request/status request)
                       :command :submit}}

              (some? (:freight-request/submitted-at request))
              {:result {:freight-request/id (:freight-request/id request)
                        :freight-request/status :draft
                        :freight-request/version (:freight-request/version request)
                        :freight-request/submitted-at (:freight-request/submitted-at request)}
               :changes []
               :events []
               :audit []}

              :else
              {:result {:freight-request/id (:freight-request/id request)
                        :freight-request/status :draft
                        :freight-request/version (inc (:freight-request/version request))
                        :freight-request/submitted-at (:now view)}
               :changes [{:op :cas
                          :lookup [:freight-request/id (:freight-request/id request)]
                          :attribute :freight-request/version
                          :old (:freight-request/version request)
                          :new (inc (:freight-request/version request))}
                         {:op :add
                          :lookup [:freight-request/id (:freight-request/id request)]
                          :attribute :freight-request/submitted-at
                          :value (:now view)}]
               :events [{:event/name :freight-request.submitted
                         :event/aggregate-type :freight-request
                         :event/aggregate-id (:freight-request/id request)
                         :event/payload {:freight-request-id (:freight-request/id request)
                                         :store-id (:store-id request)}}]
               :audit [{:audit/action :freight/submit
                        :audit/entity-type :freight-request
                        :audit/entity-id (:freight-request/id request)}]})))))

(defn publish [view]
  (or (command/begin view)
      (let [request (:request view)
            actor (:actor view)
            moved (transition/move freight/table (:freight-request/status request) :publish)]
        (or (command/version-conflict (:freight-request/version request) (:expected-version view))
            (cond
              (not (authz/permitted? actor :freight/publish))
              {:error {:code :forbidden}}

              (nil? request)
              {:error {:code :not-found}}

              (:error moved) moved

              (nil? (:freight-request/submitted-at request))
              {:error {:code :validation :field :submitted-at}}

              (not (and (:freight-request/pickup-window-end request)
                        (< (:now view) (:freight-request/pickup-window-end request))))
              {:error {:code :validation :field :pickup-window-end}}

              :else
              {:result {:freight-request/id (:freight-request/id request)
                        :freight-request/status :open
                        :freight-request/version (inc (:freight-request/version request))
                        :freight-request/published-at (:now view)}
               :changes [{:op :cas
                          :lookup [:freight-request/id (:freight-request/id request)]
                          :attribute :freight-request/status
                          :old :draft
                          :new :open}
                         {:op :cas
                          :lookup [:freight-request/id (:freight-request/id request)]
                          :attribute :freight-request/version
                          :old (:freight-request/version request)
                          :new (inc (:freight-request/version request))}
                         {:op :add
                          :lookup [:freight-request/id (:freight-request/id request)]
                          :attribute :freight-request/published-at
                          :value (:now view)}]
               :events [{:event/name :freight-request.published
                         :event/aggregate-type :freight-request
                         :event/aggregate-id (:freight-request/id request)
                         :event/payload {:freight-request-id (:freight-request/id request)}}]
               :audit [{:audit/action :freight/publish
                        :audit/entity-type :freight-request
                        :audit/entity-id (:freight-request/id request)}]})))))

(defn- release-accepted [request bid]
  (when (and bid (:freight-request/accepted-bid request))
    [{:op :retract
      :lookup [:freight-request/id (:freight-request/id request)]
      :attribute :freight-request/accepted-bid
      :value [:bid/id (:bid/id bid)]}
     {:op :cas
      :lookup [:bid/id (:bid/id bid)]
      :attribute :bid/status
      :old :accepted
      :new (bid-tx/release-to bid)}]))

(defn cancel [view]
  (or (command/begin view)
      (let [request (:request view)
            actor (:actor view)
            moved (transition/move freight/table (:freight-request/status request) :cancel)]
        (or (command/version-conflict (:freight-request/version request) (:expected-version view))
            (cond
              (not (authz/permitted? actor :freight/cancel))
              {:error {:code :forbidden}}

              (and (= :store (:organization-type actor))
                   (not (authz/same-store? actor request)))
              {:error {:code :not-found}}

              (and (not (authz/broker? actor))
                   (not (authz/same-store? actor request)))
              {:error {:code :not-found}}

              (:error moved) moved

              :else
              {:result {:freight-request/id (:freight-request/id request)
                        :freight-request/status :cancelled
                        :freight-request/version (inc (:freight-request/version request))}
               :changes (into
                         [{:op :cas
                           :lookup [:freight-request/id (:freight-request/id request)]
                           :attribute :freight-request/status
                           :old (:freight-request/status request)
                           :new :cancelled}
                          {:op :cas
                           :lookup [:freight-request/id (:freight-request/id request)]
                           :attribute :freight-request/version
                           :old (:freight-request/version request)
                           :new (inc (:freight-request/version request))}]
                         (release-accepted request (:accepted-bid view)))
               :events [{:event/name :freight-request.cancelled
                         :event/aggregate-type :freight-request
                         :event/aggregate-id (:freight-request/id request)
                         :event/payload {:freight-request-id (:freight-request/id request)
                                         :actor-user-id (:user-id actor)}}]
               :audit [{:audit/action :freight/cancel
                        :audit/entity-type :freight-request
                        :audit/entity-id (:freight-request/id request)}]})))))

(defn expire [view]
  (or (command/begin view)
      (let [request (:request view)
            moved (transition/move freight/table (:freight-request/status request) :expire)]
        (cond
          (:error moved) moved
          (nil? (:freight-request/expires-at request))
          {:error {:code :illegal-transition
                   :from (:freight-request/status request)
                   :command :expire}}
          (< (:now view) (:freight-request/expires-at request))
          {:error {:code :illegal-transition
                   :from (:freight-request/status request)
                   :command :expire}}
          :else
          {:result {:freight-request/id (:freight-request/id request)
                    :freight-request/status :expired
                    :freight-request/version (inc (:freight-request/version request))}
           :changes (into
                     [{:op :cas
                       :lookup [:freight-request/id (:freight-request/id request)]
                       :attribute :freight-request/status
                       :old (:freight-request/status request)
                       :new :expired}
                      {:op :cas
                       :lookup [:freight-request/id (:freight-request/id request)]
                       :attribute :freight-request/version
                       :old (:freight-request/version request)
                       :new (inc (:freight-request/version request))}]
                     (release-accepted request (:accepted-bid view)))
           :events [{:event/name :freight-request.expired
                     :event/aggregate-type :freight-request
                     :event/aggregate-id (:freight-request/id request)
                     :event/payload {:freight-request-id (:freight-request/id request)}}]
           :audit [{:audit/action :freight/expire
                    :audit/entity-type :freight-request
                    :audit/entity-id (:freight-request/id request)}]}))))
