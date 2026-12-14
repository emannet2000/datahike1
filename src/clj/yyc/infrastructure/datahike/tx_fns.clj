(ns yyc.infrastructure.datahike.tx-fns
  "Transaction functions invoked with :db.fn/call.
   Datahike 0.7 schema-on-write has no :db/fn attribute, so these functions
   stay in this registry and run inside the transactor with a fresh db."
  (:require [yyc.domain.authz :as authz]
            [yyc.domain.bidding.decide :as bidding]
            [yyc.domain.command :as command]
            [yyc.domain.dispatch.decide :as dispatch]
            [yyc.domain.exception.decide :as exception]
            [yyc.domain.exception.rules :as rules]
            [yyc.domain.freight.decide :as freight]
            [yyc.domain.gps.authorize :as gps]
            [yyc.domain.payment :as payment]
            [yyc.domain.shipment.decide :as shipment]
            [yyc.infrastructure.datahike.decision :as decision]
            [yyc.infrastructure.datahike.pull :as pull]
            [yyc.infrastructure.ids :as ids]))

(defn- finish [decision command]
  (cond
    (:replay decision)
    (throw (ex-info "replay" {:yyc/replay (:replay decision)}))

    (:error decision)
    (throw (ex-info "yyc" {:yyc/error (:error decision)}))

    :else
    (let [tx (decision/decision->tx-data decision command)]
      (if (seq tx)
        tx
        (throw (ex-info "noop" {:yyc/replay {:http-status 200
                                             :body (:result decision)}}))))))

(defn- apply-decide [db view-fn decide command]
  (finish (decide (view-fn db command)) command))

(defn- begun [db command]
  (command/begin
   {:actor (:actor command)
    :now (:now command)
    :request-hash (:request-hash command)
    :existing-command (pull/existing-command db
                                             (get-in command [:actor :user-id])
                                             (:idempotency-key command))}))

(defn create-freight [db command]
  (apply-decide db pull/create-freight-view freight/create command))

(defn update-freight [db command]
  (apply-decide db pull/freight-command-view freight/update-draft command))

(defn submit-freight [db command]
  (apply-decide db pull/freight-command-view freight/submit command))

(defn publish-freight [db command]
  (apply-decide db pull/freight-command-view freight/publish command))

(defn cancel-freight [db command]
  (apply-decide db pull/freight-command-view freight/cancel command))

(defn expire-freight [db command]
  (apply-decide db pull/freight-command-view freight/expire command))

(defn submit-bid [db command]
  (apply-decide db pull/submit-bid-view bidding/submit-bid command))

(defn revise-bid [db command]
  (apply-decide db pull/bid-command-view bidding/revise-bid command))

(defn withdraw-bid [db command]
  (apply-decide db pull/bid-command-view bidding/withdraw-bid command))

(defn rebid [db command]
  (apply-decide db pull/bid-command-view bidding/rebid command))

(defn accept-bid [db command]
  (apply-decide db pull/accept-view bidding/accept-bid command))

(defn expire-bid [db command]
  (apply-decide db pull/bid-command-view bidding/expire-bid command))

(defn confirm-assignment [db command]
  (apply-decide db pull/confirm-view dispatch/confirm-assignment command))

(defn refuse-assignment [db command]
  (apply-decide db pull/refuse-view dispatch/refuse-assignment command))

(defn reopen [db command]
  (apply-decide db pull/reopen-view dispatch/reopen command))

(defn close-assignment [db command]
  (apply-decide db pull/assignment-command-view
                #(dispatch/close-assignment % (:close-command command))
                command))

(defn advance-shipment [db command]
  (apply-decide db pull/shipment-command-view
                #(shipment/advance % (:progress command))
                command))

(defn verify-shipment [db command]
  (apply-decide db pull/shipment-command-view shipment/verify command))

(defn report-exception [db command]
  (apply-decide db pull/report-view exception/report command))

(defn acknowledge-exception [db command]
  (apply-decide db pull/exception-view exception/acknowledge command))

(defn resolve-exception [db command]
  (apply-decide db pull/exception-view exception/resolve-exception command))

(defn record-obligation [db command]
  (let [event (:event command)
        assignment-id (get-in event [:event/payload :assignment-id])
        decision (payment/record-obligations
                  {:event event
                   :existing-directions (pull/payment-directions db assignment-id)
                   :payment-ids (:payment-ids command)
                   :broker-id (pull/broker-id db)})]
    (finish decision (dissoc command :idempotency-key))))

(defn- point-key [point]
  (:client-key point))

(defn ingest-gps [db command]
  (let [view (pull/gps-view db command)
        gate (command/begin view)]
    (cond
      (:replay gate) (throw (ex-info "replay" {:yyc/replay (:replay gate)}))
      (:error gate) (throw (ex-info "yyc" {:yyc/error (:error gate)}))
      (> (count (:points command)) gps/max-points)
      (throw (ex-info "yyc" {:yyc/error {:code :validation :field :points}}))

      :else
      (let [auth (gps/authorize-point (:actor view) (:shipment view))]
        (if (:error auth)
          (throw (ex-info "yyc" {:yyc/error (:error auth)}))
          (let [driver-id (get-in command [:actor :driver-id])
                ship (:shipment view)
                now (:now command)
                sorted (reduce
                        (fn [acc point]
                          (let [reason (gps/point-error point now)
                                key (point-key point)]
                            (cond
                              (some? reason) (update acc :rejected inc)
                              (or (not (string? key))
                                  (contains? (:seen acc) key)
                                  (pull/duplicate-location? db driver-id key))
                              (update acc :duplicates inc)
                              :else (-> acc
                                        (update :accepted conj point)
                                        (update :seen conj key)))))
                        {:accepted [] :rejected 0 :duplicates 0 :seen #{}}
                        (:points command))
                accepted (:accepted sorted)
                latest (last (sort-by :recorded-at accepted))
                new-id (or (:id-fn command) ids/new-id)
                ids (repeatedly (count accepted) new-id)
                entities (mapv (fn [point id]
                                 {:op :entity
                                  :map {:location-update/id id
                                        :location-update/shipment [:shipment/id (:shipment/id ship)]
                                        :location-update/assignment (when (:assignment-id ship)
                                                                      [:assignment/id (:assignment-id ship)])
                                        :location-update/driver [:driver/id driver-id]
                                        :location-update/client-key (:client-key point)
                                        :location-update/recorded-at (:recorded-at point)
                                        :location-update/received-at now
                                        :location-update/lat (:lat point)
                                        :location-update/lng (:lng point)
                                        :location-update/accuracy-m (:accuracy-m point)
                                        :location-update/speed-mps (:speed-mps point)
                                        :location-update/heading-deg (:heading-deg point)}})
                               accepted
                               ids)
                changes (cond-> entities
                          latest (conj {:op :add
                                        :lookup [:shipment/id (:shipment/id ship)]
                                        :attribute :shipment/current-location
                                        :value [:location-update/id (last ids)]}))]
            (finish {:result {:accepted (count accepted)
                              :rejected (:rejected sorted)
                              :duplicates (:duplicates sorted)
                              :shipment-id (:shipment/id ship)
                              :latest (when latest
                                        {:location-update/id (last ids)
                                         :recorded-at (:recorded-at latest)
                                         :lat (:lat latest)
                                         :lng (:lng latest)
                                         :accuracy-m (:accuracy-m latest)
                                         :speed-mps (:speed-mps latest)
                                         :heading-deg (:heading-deg latest)})}
                     :changes changes
                     :events []
                     :audit [{:audit/action :gps/ingest
                              :audit/entity-type :shipment
                              :audit/entity-id (:shipment/id ship)}]}
                    command)))))))

(defn- admin-gate [db command permission]
  (or (begun db command)
      (when-not (authz/permitted? (:actor command) permission)
        {:error {:code :forbidden}})))

(defn create-organization [db command]
  (let [org (:organization command)]
    (finish
     (or (admin-gate db command :settings/write)
         (when (and (= :broker (:organization/type org))
                    (= :active (:organization/status org))
                    (some? (pull/broker-id db)))
           {:error {:code :conflict :message "One active broker organization is already open."}})
         (when (or (nil? (:organization/id org))
                   (not (string? (:organization/legal-name org)))
                   (not (keyword? (:organization/type org))))
           {:error {:code :validation :field :organization}})
         {:result {:organization/id (:organization/id org)
                   :organization/type (:organization/type org)
                   :organization/status (:organization/status org)}
          :changes [{:op :entity :map (select-keys org [:organization/id
                                                        :organization/type
                                                        :organization/legal-name
                                                        :organization/status])}]
          :events []
          :audit [{:audit/action :organization/create
                   :audit/entity-type :organization
                   :audit/entity-id (:organization/id org)}]})
     command)))

(defn register-party [db command]
  "User, membership, and optional driver row. Broker admin only."
  (let [party (:party command)]
    (finish
     (or (admin-gate db command :settings/write)
         (when-not (and (:user/id party) (:membership/id party)
                        (string? (:user/email party))
                        (string? (:user/password-hash party))
                        (keyword? (:membership/role party))
                        (:organization/id party))
           {:error {:code :validation :field :party}})
         (when (and (= :driver (:membership/role party))
                    (or (nil? (:driver/id party))
                        (not= :carrier (:organization/type (pull/organization db (:organization/id party))))))
           {:error {:code :validation :field :driver}})
         {:result {:user/id (:user/id party)
                   :membership/id (:membership/id party)
                   :driver/id (:driver/id party)}
          :changes (cond-> [{:op :entity
                             :map {:user/id (:user/id party)
                                   :user/email (:user/email party)
                                   :user/password-hash (:user/password-hash party)
                                   :user/display-name (:user/display-name party)
                                   :user/status :active}}
                            {:op :entity
                             :map {:membership/id (:membership/id party)
                                   :membership/user [:user/id (:user/id party)]
                                   :membership/organization [:organization/id (:organization/id party)]
                                   :membership/role (:membership/role party)
                                   :membership/status :active}}]
                     (:driver/id party)
                     (conj {:op :entity
                            :map {:driver/id (:driver/id party)
                                  :driver/user [:user/id (:user/id party)]
                                  :driver/carrier [:organization/id (:organization/id party)]
                                  :driver/status :active}}))
          :events []
          :audit [{:audit/action :party/register
                   :audit/entity-type :user
                   :audit/entity-id (:user/id party)}]})
     command)))

(defn register-vehicle [db command]
  (let [vehicle (:vehicle command)]
    (finish
     (or (admin-gate db command :settings/write)
         (when-not (and (:vehicle/id vehicle)
                        (:vehicle/carrier vehicle)
                        (keyword? (:vehicle/equipment-type vehicle))
                        (= :carrier (:organization/type (pull/organization db (:vehicle/carrier vehicle)))))
           {:error {:code :validation :field :vehicle}})
         {:result {:vehicle/id (:vehicle/id vehicle)
                   :vehicle/equipment-type (:vehicle/equipment-type vehicle)}
          :changes [{:op :entity
                     :map {:vehicle/id (:vehicle/id vehicle)
                           :vehicle/carrier [:organization/id (:vehicle/carrier vehicle)]
                           :vehicle/equipment-type (:vehicle/equipment-type vehicle)
                           :vehicle/plate (:vehicle/plate vehicle)
                           :vehicle/status :active}}]
          :events []
          :audit [{:audit/action :vehicle/register
                   :audit/entity-type :vehicle
                   :audit/entity-id (:vehicle/id vehicle)}]})
     command)))

(defn register-document [db command]
  (let [doc (:document command)
        actor (:actor command)
        ship (when (:document/shipment doc) (pull/shipment db (:document/shipment doc)))]
    (finish
     (or (begun db command)
         (cond
           (not (and (:document/id doc) (:document/storage-key doc) (keyword? (:document/type doc))))
           {:error {:code :validation :field :document}}

           (and (= :driver (:role actor))
                (= :proof-of-delivery (:document/type doc))
                (authz/assigned-driver? actor ship))
           nil

           (and (authz/permitted? actor :document/carrier-write)
                (= (:organization-id actor) (:document/owner doc))
                (not= :proof-of-delivery (:document/type doc)))
           nil

           (authz/permitted? actor :settings/write)
           nil

           (= :driver (:role actor))
           {:error {:code :forbidden}}

           :else
           {:error {:code :not-found}})
         {:result {:document/id (:document/id doc)
                   :document/type (:document/type doc)
                   :document/storage-key (:document/storage-key doc)}
          :changes [{:op :entity
                     :map {:document/id (:document/id doc)
                           :document/owner [:organization/id (:document/owner doc)]
                           :document/type (:document/type doc)
                           :document/shipment (when (:document/shipment doc)
                                                [:shipment/id (:document/shipment doc)])
                           :document/driver (when (:document/driver doc)
                                              [:driver/id (:document/driver doc)])
                           :document/vehicle (when (:document/vehicle doc)
                                               [:vehicle/id (:document/vehicle doc)])
                           :document/storage-key (:document/storage-key doc)
                           :document/content-type (:document/content-type doc)
                           :document/byte-size (:document/byte-size doc)
                           :document/expires-on (:document/expires-on doc)
                           :document/uploaded-by [:user/id (:user-id actor)]
                           :document/filename (:document/filename doc)}}]
          :events []
          :audit [{:audit/action :document/register
                   :audit/entity-type :document
                   :audit/entity-id (:document/id doc)}]})
     command)))

(defn install-fee-rule [db command]
  (let [rule (:fee-rule command)]
    (finish
     (or (admin-gate db command :settings/write)
         (when-not (and (= :flat (:fee-rule/id rule))
                        (nat-int? (:flat-cents rule)))
           {:error {:code :fee-rule-unconfigured}})
         {:result {:fee-rule/id :flat :flat-cents (:flat-cents rule)}
          :changes [{:op :entity
                     :map {:fee-rule/id :flat
                           :fee-rule/params-edn (pr-str {:flat-cents (:flat-cents rule)})}}]
          :events []
          :audit [{:audit/action :settings/fee-rule
                   :audit/entity-type :fee-rule
                   :audit/entity-id nil}]})
     command)))

(defn install-exception-rule [db command]
  (let [kind (:exception-rule/kind command)
        detector (some #(when (= kind (:kind %)) %) rules/detectors)]
    (finish
     (or (admin-gate db command :settings/write)
         (when (nil? detector)
           {:error {:code :validation :field :kind}})
         (when (and (some? (:exception-rule/threshold-ms command))
                    (not (nat-int? (:exception-rule/threshold-ms command))))
           {:error {:code :validation :field :threshold-ms}})
         {:result {:exception-rule/kind kind
                   :exception-rule/enabled (boolean (:exception-rule/enabled command))
                   :exception-rule/threshold-ms (:exception-rule/threshold-ms command)}
          :changes [{:op :entity
                     :map (cond-> {:exception-rule/kind kind
                                   :exception-rule/enabled (boolean (:exception-rule/enabled command))
                                   :exception-rule/severity (:severity detector)}
                            (some? (:exception-rule/threshold-ms command))
                            (assoc :exception-rule/threshold-ms (:exception-rule/threshold-ms command)))}]
          :events []
          :audit [{:audit/action :settings/exception-rule
                   :audit/entity-type :exception-rule
                   :audit/entity-id nil}]})
     command)))

(defn install-setting [db command]
  (let [threshold (:threshold command)]
    (finish
     (or (admin-gate db command :settings/write)
         (when (and (some? threshold) (not (nat-int? threshold)))
           {:error {:code :validation :field :threshold}})
         {:result {:setting/id :gps.stale-after-ms :threshold threshold}
          :changes [{:op :entity
                     :map {:setting/id :gps.stale-after-ms
                           :setting/value-edn (pr-str {:threshold threshold})}}]
          :events []
          :audit [{:audit/action :settings/gps
                   :audit/entity-type :setting
                   :audit/entity-id nil}]})
     command)))

(defn mark-notification [db command]
  (let [note (some #(when (= (:notification-id command) (:notification/id %)) %)
                   (pull/notifications-for db (get-in command [:actor :user-id])))]
    (finish
     (or (begun db command)
         (when (nil? note)
           {:error {:code :not-found}})
         {:result {:notification/id (:notification/id note)}
          :changes [{:op :add
                     :lookup [:notification/id (:notification/id note)]
                     :attribute :notification/read-at
                     :value (:now command)}]
          :events []
          :audit []})
     command)))

(defn boom
  "Test double. Throws before any write."
  [_db _command]
  (throw (ex-info "boom" {:yyc/boom true})))

(def registry
  {:yyc.tx/create-freight create-freight
   :yyc.tx/update-freight update-freight
   :yyc.tx/submit-freight submit-freight
   :yyc.tx/publish-freight publish-freight
   :yyc.tx/cancel-freight cancel-freight
   :yyc.tx/expire-freight expire-freight
   :yyc.tx/submit-bid submit-bid
   :yyc.tx/revise-bid revise-bid
   :yyc.tx/withdraw-bid withdraw-bid
   :yyc.tx/rebid rebid
   :yyc.tx/accept-bid accept-bid
   :yyc.tx/expire-bid expire-bid
   :yyc.tx/confirm-assignment confirm-assignment
   :yyc.tx/refuse-assignment refuse-assignment
   :yyc.tx/reopen reopen
   :yyc.tx/close-assignment close-assignment
   :yyc.tx/advance-shipment advance-shipment
   :yyc.tx/verify-shipment verify-shipment
   :yyc.tx/ingest-gps ingest-gps
   :yyc.tx/report-exception report-exception
   :yyc.tx/acknowledge-exception acknowledge-exception
   :yyc.tx/resolve-exception resolve-exception
   :yyc.tx/record-obligation record-obligation
   :yyc.tx/create-organization create-organization
   :yyc.tx/register-party register-party
   :yyc.tx/register-vehicle register-vehicle
   :yyc.tx/register-document register-document
   :yyc.tx/install-fee-rule install-fee-rule
   :yyc.tx/install-exception-rule install-exception-rule
   :yyc.tx/install-setting install-setting
   :yyc.tx/mark-notification mark-notification
   :yyc.tx/boom boom})
