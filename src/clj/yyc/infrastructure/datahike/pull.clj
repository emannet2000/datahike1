(ns yyc.infrastructure.datahike.pull
  "Read models for transaction functions and HTTP. No business branches.
   Instants leave as epoch millis. Refs leave as uuids plus :store-id / :driver-id."
  (:require [clojure.edn :as edn]
            [datahike.api :as d]
            [yyc.domain.bidding.eligibility :as eligibility]
            [yyc.domain.gps.freshness :as freshness]))

(defn- ms [v]
  (cond
    (instance? java.util.Date v) (.getTime ^java.util.Date v)
    (nil? v) nil
    :else v))

(defn- eid [db attr value]
  (when (some? value)
    (d/q '[:find ?e . :in $ ?a ?v :where [?e ?a ?v]] db attr value)))

(defn- pulled [db attr value]
  (when-let [e (eid db attr value)]
    (d/pull db '[*] e)))

(defn- ref-eid [v]
  (cond
    (number? v) v
    (and (map? v) (:db/id v)) (:db/id v)
    :else nil))

(defn- ref-uuid [db v id-attr]
  (when-let [e (ref-eid v)]
    (get (d/pull db [id-attr] e) id-attr)))

(defn- instants [m]
  (into {}
        (map (fn [[k v]]
               [k (if (instance? java.util.Date v) (ms v) v)]))
        m))

(defn read-edn [s]
  (when (string? s)
    (try
      (edn/read-string s)
      (catch Throwable _ nil))))

(defn existing-command [db user-id idempotency-key]
  (when (and user-id idempotency-key)
    (when-let [e (d/q '[:find ?c .
                        :in $ ?uid ?key
                        :where
                        [?u :user/id ?uid]
                        [?c :command/actor ?u]
                        [?c :command/key ?key]]
                      db user-id idempotency-key)]
      (let [row (d/pull db '[:command/request-hash :command/http-status :command/response-edn] e)]
        {:command/request-hash (:command/request-hash row)
         :command/http-status (:command/http-status row)
         :command/response (read-edn (:command/response-edn row))}))))

(defn outcome [db command]
  (when-let [row (existing-command db (get-in command [:actor :user-id]) (:idempotency-key command))]
    {:result (:command/response row)
     :http-status (:command/http-status row)}))

(defn organization [db id]
  (when-let [m (pulled db :organization/id id)]
    (instants (select-keys m [:organization/id :organization/type :organization/legal-name :organization/status]))))

(defn user-by-email [db email]
  (pulled db :user/email email))

(defn user-public [db id]
  (when-let [m (pulled db :user/id id)]
    (select-keys m [:user/id :user/email :user/display-name :user/status])))

(defn membership [db id]
  (when-let [m (pulled db :membership/id id)]
    {:membership/id (:membership/id m)
     :membership/role (:membership/role m)
     :membership/status (:membership/status m)
     :user-id (ref-uuid db (:membership/user m) :user/id)
     :organization-id (ref-uuid db (:membership/organization m) :organization/id)}))

(defn memberships-for-user [db user-id]
  (when-let [u (eid db :user/id user-id)]
    (mapv (fn [row]
            (let [org-id (ref-uuid db (:membership/organization row) :organization/id)
                  org (organization db org-id)]
              {:membership/id (:membership/id row)
               :membership/role (:membership/role row)
               :membership/status (:membership/status row)
               :organization-id org-id
               :organization/type (:organization/type org)
               :organization/legal-name (:organization/legal-name org)}))
          (d/q '[:find [(pull ?m [*]) ...]
                 :in $ ?u
                 :where [?m :membership/user ?u]]
               db u))))

(defn driver-by-user [db user-id]
  (when-let [u (eid db :user/id user-id)]
    (when-let [e (d/q '[:find ?d . :in $ ?u :where [?d :driver/user ?u]] db u)]
      (let [m (d/pull db '[*] e)]
        {:driver/id (:driver/id m)
         :driver/status (:driver/status m)
         :driver/user user-id
         :driver/carrier (ref-uuid db (:driver/carrier m) :organization/id)}))))

(defn actor [db membership-id]
  (when-let [m (membership db membership-id)]
    (when-let [user (user-public db (:user-id m))]
      (when-let [org (organization db (:organization-id m))]
        (when (and (= :active (:user/status user))
                   (= :active (:membership/status m))
                   (= :active (:organization/status org)))
          (let [driver (driver-by-user db (:user-id m))]
            {:user-id (:user-id m)
             :membership-id membership-id
             :organization-id (:organization-id m)
             :organization-type (:organization/type org)
             :organization-name (:organization/legal-name org)
             :role (:membership/role m)
             :display-name (:user/display-name user)
             :email (:user/email user)
             :driver-id (:driver/id driver)}))))))

(defn driver [db id]
  (when-let [m (pulled db :driver/id id)]
    {:driver/id (:driver/id m)
     :driver/status (:driver/status m)
     :driver/user (ref-uuid db (:driver/user m) :user/id)
     :driver/carrier (ref-uuid db (:driver/carrier m) :organization/id)
     :user (user-public db (ref-uuid db (:driver/user m) :user/id))}))

(defn vehicle [db id]
  (when-let [m (pulled db :vehicle/id id)]
    {:vehicle/id (:vehicle/id m)
     :vehicle/status (:vehicle/status m)
     :vehicle/equipment-type (:vehicle/equipment-type m)
     :vehicle/plate (:vehicle/plate m)
     :vehicle/carrier (ref-uuid db (:vehicle/carrier m) :organization/id)}))

(defn freight [db id]
  (when-let [m (pulled db :freight-request/id id)]
    (let [store (ref-uuid db (:freight-request/store m) :organization/id)]
      (merge (instants m)
             {:store-id store
              :freight-request/store store
              :freight-request/created-by (ref-uuid db (:freight-request/created-by m) :user/id)
              :freight-request/accepted-bid (ref-uuid db (:freight-request/accepted-bid m) :bid/id)
              :freight-request/assignment (ref-uuid db (:freight-request/assignment m) :assignment/id)
              :assignment-id (ref-uuid db (:freight-request/assignment m) :assignment/id)}))))

(defn bid [db id]
  (when-let [m (pulled db :bid/id id)]
    (let [request-id (ref-uuid db (:bid/freight-request m) :freight-request/id)
          driver-id (ref-uuid db (:bid/driver m) :driver/id)
          carrier-id (ref-uuid db (:bid/carrier m) :organization/id)
          request (when request-id (freight db request-id))]
      {:bid/id (:bid/id m)
       :bid/freight-request request-id
       :bid/driver driver-id
       :driver-id driver-id
       :bid/carrier carrier-id
       :carrier-id carrier-id
       :bid/vehicle (ref-uuid db (:bid/vehicle m) :vehicle/id)
       :bid/amount-cents (:bid/amount-cents m)
       :bid/currency (:bid/currency m)
       :bid/status (:bid/status m)
       :bid/revision (:bid/revision m)
       :bid/expires-at (ms (:bid/expires-at m))
       :store-id (:store-id request)})))

(defn assignment [db id]
  (when-let [m (pulled db :assignment/id id)]
    {:assignment/id (:assignment/id m)
     :assignment/status (:assignment/status m)
     :assignment/freight-request (ref-uuid db (:assignment/freight-request m) :freight-request/id)
     :assignment/bid (ref-uuid db (:assignment/bid m) :bid/id)
     :assignment/store (ref-uuid db (:assignment/store m) :organization/id)
     :store-id (ref-uuid db (:assignment/store m) :organization/id)
     :assignment/driver (ref-uuid db (:assignment/driver m) :driver/id)
     :driver-id (ref-uuid db (:assignment/driver m) :driver/id)
     :assignment/carrier (ref-uuid db (:assignment/carrier m) :organization/id)
     :carrier-id (ref-uuid db (:assignment/carrier m) :organization/id)
     :assignment/vehicle (ref-uuid db (:assignment/vehicle m) :vehicle/id)
     :assignment/shipment (ref-uuid db (:assignment/shipment m) :shipment/id)
     :assignment/carrier-amount-cents (:assignment/carrier-amount-cents m)
     :assignment/fee-cents (:assignment/fee-cents m)
     :assignment/store-amount-cents (:assignment/store-amount-cents m)
     :assignment/fee-rule-id (:assignment/fee-rule-id m)
     :assignment/confirmed-at (ms (:assignment/confirmed-at m))
     :assignment/closed-at (ms (:assignment/closed-at m))}))

(defn shipment [db id]
  (when-let [m (pulled db :shipment/id id)]
    (let [store (ref-uuid db (:shipment/store m) :organization/id)
          driver-id (ref-uuid db (:shipment/driver m) :driver/id)
          assignment-id (ref-uuid db (:shipment/assignment m) :assignment/id)
          asg (when assignment-id (assignment db assignment-id))]
      {:shipment/id (:shipment/id m)
       :shipment/assignment assignment-id
       :assignment-id assignment-id
       :shipment/freight-request (ref-uuid db (:shipment/freight-request m) :freight-request/id)
       :freight-request-id (ref-uuid db (:shipment/freight-request m) :freight-request/id)
       :shipment/store store
       :store-id store
       :shipment/driver driver-id
       :driver-id driver-id
       :carrier-id (:carrier-id asg)
       :shipment/operational-status (:shipment/operational-status m)
       :shipment/closed-as (:shipment/closed-as m)
       :shipment/tracking-active (:shipment/tracking-active m)
       :shipment/tracking-started-at (ms (:shipment/tracking-started-at m))
       :shipment/tracking-stopped-at (ms (:shipment/tracking-stopped-at m))
       :shipment/version (:shipment/version m)
       :shipment/pod-document (ref-uuid db (:shipment/pod-document m) :document/id)
       :shipment/delivered-at (ms (:shipment/delivered-at m))
       :shipment/verified-at (ms (:shipment/verified-at m))
       :shipment/current-location (ref-uuid db (:shipment/current-location m) :location-update/id)
       :assignment asg})))

(defn document [db id]
  (when-let [m (pulled db :document/id id)]
    {:document/id (:document/id m)
     :document/type (:document/type m)
     :document/storage-key (:document/storage-key m)
     :document/content-type (:document/content-type m)
     :document/byte-size (:document/byte-size m)
     :document/filename (:document/filename m)
     :document/expires-on (ms (:document/expires-on m))
     :document/owner (ref-uuid db (:document/owner m) :organization/id)
     :owner-id (ref-uuid db (:document/owner m) :organization/id)
     :document/shipment (ref-uuid db (:document/shipment m) :shipment/id)
     :shipment-id (ref-uuid db (:document/shipment m) :shipment/id)
     :document/driver (ref-uuid db (:document/driver m) :driver/id)
     :document/vehicle (ref-uuid db (:document/vehicle m) :vehicle/id)
     :store-id (when-let [sid (ref-uuid db (:document/shipment m) :shipment/id)]
                 (:store-id (shipment db sid)))
     :driver-id (or (ref-uuid db (:document/driver m) :driver/id)
                    (when-let [sid (ref-uuid db (:document/shipment m) :shipment/id)]
                      (:driver-id (shipment db sid))))
     :carrier-id (:document/owner (when (= :carrier (:organization/type (organization db (ref-uuid db (:document/owner m) :organization/id))))
                                    {:document/owner (ref-uuid db (:document/owner m) :organization/id)}))}))

(defn location [db id]
  (when-let [m (pulled db :location-update/id id)]
    {:location-update/id (:location-update/id m)
     :location-update/recorded-at (ms (:location-update/recorded-at m))
     :location-update/lat (:location-update/lat m)
     :location-update/lng (:location-update/lng m)
     :location-update/accuracy-m (:location-update/accuracy-m m)
     :location-update/speed-mps (:location-update/speed-mps m)
     :location-update/heading-deg (:location-update/heading-deg m)
     :shipment-id (ref-uuid db (:location-update/shipment m) :shipment/id)
     :driver-id (ref-uuid db (:location-update/driver m) :driver/id)}))

(defn exception [db id]
  (when-let [m (pulled db :exception/id id)]
    {:exception/id (:exception/id m)
     :exception/kind (:exception/kind m)
     :exception/severity (:exception/severity m)
     :exception/status (:exception/status m)
     :exception/description (:exception/description m)
     :exception/dedupe-key (:exception/dedupe-key m)
     :exception/detected-at (ms (:exception/detected-at m))
     :exception/acknowledged-at (ms (:exception/acknowledged-at m))
     :exception/resolved-at (ms (:exception/resolved-at m))
     :exception/resolution (:exception/resolution m)
     :exception/responsible-party (:exception/responsible-party m)
     :exception/shipment (ref-uuid db (:exception/shipment m) :shipment/id)
     :shipment-id (ref-uuid db (:exception/shipment m) :shipment/id)
     :exception/freight-request (ref-uuid db (:exception/freight-request m) :freight-request/id)
     :freight-request-id (ref-uuid db (:exception/freight-request m) :freight-request/id)
     :store-id (or (ref-uuid db (:exception/store m) :organization/id)
                   (when-let [sid (ref-uuid db (:exception/shipment m) :shipment/id)]
                     (:store-id (shipment db sid))))
     :driver-id (when-let [sid (ref-uuid db (:exception/shipment m) :shipment/id)]
                  (:driver-id (shipment db sid)))
     :carrier-id (when-let [sid (ref-uuid db (:exception/shipment m) :shipment/id)]
                   (:carrier-id (shipment db sid)))}))

(defn active-assignment? [db driver-id]
  (boolean
   (when-let [d (eid db :driver/id driver-id)]
     (some (fn [row]
             (and (nil? (:shipment/closed-as row))
                  (not= :completed (:shipment/operational-status row))))
           (d/q '[:find [(pull ?s [:shipment/closed-as :shipment/operational-status]) ...]
                  :in $ ?d
                  :where
                  [?a :assignment/driver ?d]
                  [?a :assignment/status :confirmed]
                  [?s :shipment/assignment ?a]]
                db d)))))

(defn eligibility-documents [db carrier-id driver-id vehicle-id]
  (let [owner (eid db :organization/id carrier-id)
        rows (when owner
               (d/q '[:find [(pull ?d [:document/type :document/expires-on :document/driver :document/vehicle]) ...]
                      :in $ ?owner
                      :where [?d :document/owner ?owner]]
                    db owner))]
    (mapv (fn [row]
            {:document/type (:document/type row)
             :document/expires-on (ms (:document/expires-on row))
             :document/driver (ref-uuid db (:document/driver row) :driver/id)
             :document/vehicle (ref-uuid db (:document/vehicle row) :vehicle/id)})
          (filter (fn [row]
                    (let [doc-driver (ref-uuid db (:document/driver row) :driver/id)
                          doc-vehicle (ref-uuid db (:document/vehicle row) :vehicle/id)]
                      (and (or (nil? doc-driver) (= doc-driver driver-id))
                           (or (nil? doc-vehicle) (= doc-vehicle vehicle-id)))))
                  rows))))

(defn fee-rule [db]
  (when-let [e (d/q '[:find ?e . :where [?e :fee-rule/id :flat]] db)]
    (let [params (read-edn (:fee-rule/params-edn (d/pull db '[:fee-rule/params-edn] e)))]
      (when (nat-int? (:flat-cents params))
        {:fee-rule/id :flat :flat-cents (:flat-cents params)}))))

(defn stale-after-ms [db]
  (when-let [e (d/q '[:find ?e . :where [?e :setting/id :gps.stale-after-ms]] db)]
    (:threshold (read-edn (:setting/value-edn (d/pull db '[:setting/value-edn] e))))))

(defn broker-id [db]
  (d/q '[:find ?id .
         :where
         [?e :organization/type :broker]
         [?e :organization/status :active]
         [?e :organization/id ?id]]
       db))

(defn live-bids [db request-id except-bid-id]
  (when-let [r (eid db :freight-request/id request-id)]
    (->> (d/q '[:find [(pull ?b [:bid/id :bid/status :bid/driver]) ...]
                :in $ ?r
                :where [?b :bid/freight-request ?r]]
              db r)
         (map (fn [row]
                {:bid/id (:bid/id row)
                 :bid/status (:bid/status row)
                 :bid/driver (ref-uuid db (:bid/driver row) :driver/id)}))
         (filter #(and (#{:submitted :updated} (:bid/status %))
                       (not= except-bid-id (:bid/id %))))
         vec)))

(defn bids-on [db request-id]
  (when-let [r (eid db :freight-request/id request-id)]
    (mapv (fn [id] (bid db id))
          (d/q '[:find [?id ...]
                 :in $ ?r
                 :where [?b :bid/freight-request ?r] [?b :bid/id ?id]]
               db r))))

(defn- base [db command]
  {:actor (:actor command)
   :now (:now command)
   :expected-version (:expected-version command)
   :request-hash (:request-hash command)
   :existing-command (existing-command db (get-in command [:actor :user-id]) (:idempotency-key command))})

(defn- with-eligibility [db view driver-id vehicle-id carrier-id]
  (let [driver (driver db driver-id)
        vehicle (vehicle db vehicle-id)
        carrier (organization db carrier-id)]
    (assoc view
           :driver driver
           :vehicle vehicle
           :carrier carrier
           :documents (eligibility-documents db carrier-id driver-id vehicle-id)
           :active-assignment? (active-assignment? db driver-id))))

(defn create-freight-view [db command]
  (merge command (base db command)))

(defn freight-command-view [db command]
  (let [request (freight db (:freight-request-id command))
        accepted (when (:freight-request/accepted-bid request)
                   (bid db (:freight-request/accepted-bid request)))]
    (assoc (base db command)
           :request request
           :accepted-bid accepted
           :patch (:patch command))))

(defn submit-bid-view [db command]
  (let [request (freight db (:freight-request-id command))
        driver-id (get-in command [:actor :driver-id])
        existing (some #(when (= driver-id (:bid/driver %)) %)
                       (bids-on db (:freight-request-id command)))]
    (-> (base db command)
        (assoc :request request
               :amount-cents (:amount-cents command)
               :currency :CAD
               :bid-id (:bid-id command)
               :vehicle-id (:vehicle-id command)
               :carrier-id (:driver/carrier (driver db driver-id))
               :expires-at (:expires-at command)
               :existing-live-bid (when (#{:submitted :updated} (:bid/status existing)) existing))
        (as-> view
            (with-eligibility db view driver-id (:vehicle-id command) (:carrier-id view))))))

(defn bid-command-view [db command]
  (let [b (bid db (:bid-id command))
        request (freight db (:bid/freight-request b))]
    (-> (base db command)
        (assoc :bid b
               :request request
               :amount-cents (:amount-cents command))
        (as-> view
            (with-eligibility db view (:bid/driver b) (:bid/vehicle b) (:bid/carrier b))))))

(defn accept-view [db command]
  (let [request (freight db (:freight-request-id command))
        b (bid db (:bid-id command))]
    (-> (base db command)
        (assoc :request request :bid b)
        (as-> view
            (with-eligibility db view (:bid/driver b) (:bid/vehicle b) (:bid/carrier b))))))

(defn confirm-view [db command]
  (let [request (freight db (:freight-request-id command))
        b (bid db (or (:bid-id command) (:freight-request/accepted-bid request)))]
    (-> (base db command)
        (assoc :request request
               :bid b
               :fee-rule (fee-rule db)
               :other-live-bids (live-bids db (:freight-request-id command) (:bid/id b))
               :assignment-id (:assignment-id command)
               :shipment-id (:shipment-id command)
               :delivery-event-id (:delivery-event-id command))
        (as-> view
            (with-eligibility db view (:bid/driver b) (:bid/vehicle b) (:bid/carrier b))))))

(defn refuse-view [db command]
  (confirm-view db command))

(defn reopen-view [db command]
  (let [request (freight db (:freight-request-id command))
        asg (assignment db (:freight-request/assignment request))
        ship (shipment db (:assignment/shipment asg))]
    (assoc (base db command)
           :request request
           :assignment asg
           :shipment ship)))

(defn assignment-command-view [db command]
  (let [asg (assignment db (:assignment-id command))
        ship (shipment db (:assignment/shipment asg))
        request (freight db (:assignment/freight-request asg))]
    (assoc (base db command)
           :assignment asg
           :shipment ship
           :request request)))

(defn shipment-command-view [db command]
  (let [ship (shipment db (:shipment-id command))]
    (assoc (base db command)
           :shipment ship
           :assignment (:assignment ship)
           :pod-document (when (:document-id command) (document db (:document-id command)))
           :delivery-event-id (:delivery-event-id command))))

(defn gps-view [db command]
  (let [ship (shipment db (:shipment-id command))]
    (assoc (base db command)
           :shipment ship
           :points (:points command))))

(defn exception-view [db command]
  (assoc (base db command)
         :exception (exception db (:exception-id command))
         :resolution (:resolution command)))

(defn report-view [db command]
  (let [ship (shipment db (:shipment-id command))]
    (assoc (base db command)
           :shipment ship
           :request (freight db (:freight-request-id ship))
           :description (:description command)
           :event-id (:event-id command))))

(defn duplicate-location? [db driver-id client-key]
  (boolean
   (when (and driver-id client-key)
     (d/q '[:find ?e .
            :in $ ?did ?key
            :where
            [?d :driver/id ?did]
            [?e :location-update/driver ?d]
            [?e :location-update/client-key ?key]]
          db driver-id client-key))))

(defn list-freight [db]
  (mapv #(freight db %)
        (d/q '[:find [?id ...] :where [?e :freight-request/id ?id]] db)))

(defn list-shipments [db]
  (mapv #(shipment db %)
        (d/q '[:find [?id ...] :where [?e :shipment/id ?id]] db)))

(defn list-organizations [db]
  (mapv (fn [[id]]
          (organization db id))
        (d/q '[:find ?id :where [?e :organization/id ?id]] db)))

(defn list-drivers [db]
  (mapv #(driver db %)
        (d/q '[:find [?id ...] :where [?e :driver/id ?id]] db)))

(defn list-vehicles [db]
  (mapv #(vehicle db %)
        (d/q '[:find [?id ...] :where [?e :vehicle/id ?id]] db)))

(defn list-exceptions [db]
  (mapv #(exception db %)
        (d/q '[:find [?id ...] :where [?e :exception/id ?id]] db)))

(defn list-payments [db]
  (mapv (fn [id]
          (when-let [m (pulled db :payment/id id)]
            {:payment/id (:payment/id m)
             :payment/direction (:payment/direction m)
             :payment/status (:payment/status m)
             :payment/amount-cents (:payment/amount-cents m)
             :assignment-id (ref-uuid db (:payment/assignment m) :assignment/id)
             :shipment-id (ref-uuid db (:payment/shipment m) :shipment/id)
             :payer-id (ref-uuid db (:payment/payer m) :organization/id)
             :payee-id (ref-uuid db (:payment/payee m) :organization/id)
             :store-id (ref-uuid db (:payment/payer m) :organization/id)
             :carrier-id (ref-uuid db (:payment/payee m) :organization/id)}))
        (d/q '[:find [?id ...] :where [?e :payment/id ?id]] db)))

(defn list-documents [db]
  (mapv #(document db %)
        (d/q '[:find [?id ...] :where [?e :document/id ?id]] db)))

(defn notifications-for [db user-id]
  (when-let [u (eid db :user/id user-id)]
    (mapv (fn [row]
            {:notification/id (:notification/id row)
             :notification/kind (:notification/kind row)
             :notification/read-at (ms (:notification/read-at row))
             :payload (read-edn (:notification/payload-edn row))})
          (d/q '[:find [(pull ?n [*]) ...]
                 :in $ ?u
                 :where [?n :notification/recipient ?u]]
               db u))))

(defn exception-rules [db]
  (into {}
        (map (fn [kind]
               (let [m (pulled db :exception-rule/kind kind)]
                 [kind {:exception-rule/kind kind
                        :exception-rule/enabled (boolean (:exception-rule/enabled m))
                        :exception-rule/severity (:exception-rule/severity m)
                        :exception-rule/threshold-ms (:exception-rule/threshold-ms m)}])))
        (d/q '[:find [?k ...] :where [?e :exception-rule/kind ?k]] db)))

(defn open-dedupe? [db dedupe-key]
  (boolean
   (d/q '[:find ?e .
          :in $ ?key
          :where
          [?e :exception/dedupe-key ?key]
          [?e :exception/status ?s]
          [(#{:open :acknowledged} ?s)]]
        db dedupe-key)))

(defn attention-source [db]
  {:exceptions (remove #(= :resolved (:exception/status %)) (list-exceptions db))
   :requests (list-freight db)
   :shipments (list-shipments db)})

(defn current-location-view [db shipment-id now]
  (let [ship (shipment db shipment-id)
        loc (when (:shipment/current-location ship)
              (location db (:shipment/current-location ship)))
        threshold (stale-after-ms db)]
    {:shipment-id shipment-id
     :freshness (freshness/classify (:location-update/recorded-at loc)
                                    now
                                    (boolean (:shipment/tracking-active ship))
                                    threshold)
     :recorded-at (:location-update/recorded-at loc)
     :lat (:location-update/lat loc)
     :lng (:location-update/lng loc)
     :accuracy-m (:location-update/accuracy-m loc)
     :speed-mps (:location-update/speed-mps loc)
     :heading-deg (:location-update/heading-deg loc)
     :store-id (:store-id ship)
     :driver-id (:driver-id ship)
     :carrier-id (:carrier-id ship)
     :tracking-active (:shipment/tracking-active ship)}))

(defn location-history [db shipment-id]
  (when-let [s (eid db :shipment/id shipment-id)]
    (->> (d/q '[:find [(pull ?l [*]) ...]
                :in $ ?s
                :where [?l :location-update/shipment ?s]]
              db s)
         (map (fn [m]
                {:recorded-at (ms (:location-update/recorded-at m))
                 :lat (:location-update/lat m)
                 :lng (:location-update/lng m)
                 :accuracy-m (:location-update/accuracy-m m)
                 :speed-mps (:location-update/speed-mps m)
                 :heading-deg (:location-update/heading-deg m)}))
         (sort-by :recorded-at)
         vec)))

(defn fleet [db now]
  (->> (list-shipments db)
       (filter freshness/fleet-member?)
       (map (fn [ship]
              (assoc (current-location-view db (:shipment/id ship) now)
                     :operational-status (:shipment/operational-status ship))))
       vec))

(defn driver-eligible-for? [db driver-id vehicle request]
  (let [drv (driver db driver-id)]
    (eligibility/eligible?
     {:driver drv
      :carrier (organization db (:driver/carrier drv))
      :vehicle vehicle
      :request request
      :documents (eligibility-documents db (:driver/carrier drv) driver-id (:vehicle/id vehicle))
      :now (System/currentTimeMillis)
      :active-assignment? (active-assignment? db driver-id)})))

(defn loads-for [db driver-id]
  (let [drv (driver db driver-id)
        vehicles (->> (list-vehicles db)
                      (filter #(and (= (:driver/carrier drv) (:vehicle/carrier %))
                                    (= :active (:vehicle/status %)))))
        bids (group-by :bid/freight-request
                       (filter #(= driver-id (:bid/driver %))
                               (mapcat #(bids-on db (:freight-request/id %))
                                       (list-freight db))))]
    (->> (list-freight db)
         (filter #(= :open (:freight-request/status %)))
         (filter (fn [request]
                   (some #(driver-eligible-for? db driver-id % request) vehicles)))
         (map (fn [request]
                (let [vehicle (first (filter #(driver-eligible-for? db driver-id % request) vehicles))]
                  (assoc request
                         :my-bid-id (:bid/id (first (get bids (:freight-request/id request))))
                         :vehicle-id (:vehicle/id vehicle)
                         :bid/amount-cents nil))))
         vec)))

(defn payment-directions [db assignment-id]
  (when-let [a (eid db :assignment/id assignment-id)]
    (set (d/q '[:find [?dir ...]
                :in $ ?a
                :where
                [?p :payment/assignment ?a]
                [?p :payment/direction ?dir]]
              db a))))

(defn user-ids-for-org [db org-id roles]
  (when-let [o (eid db :organization/id org-id)]
    (d/q '[:find [?uid ...]
           :in $ ?o ?roles
           :where
           [?m :membership/organization ?o]
           [?m :membership/role ?role]
           [(contains? ?roles ?role)]
           [?m :membership/status :active]
           [?m :membership/user ?u]
           [?u :user/id ?uid]
           [?u :user/status :active]]
         db o roles)))

(defn broker-user-ids [db]
  (user-ids-for-org db (broker-id db) #{:broker_admin :broker_dispatcher}))

(defn arrived-delivery-at [db shipment-id]
  (when-let [s (eid db :shipment/id shipment-id)]
    (ms (d/q '[:find (max ?t) .
               :in $ ?s
               :where
               [?e :delivery-event/shipment ?s]
               [?e :delivery-event/type :shipment.arrived-delivery]
               [?e :delivery-event/occurred-at ?t]]
             db s))))

(defn latest-fix [db shipment-id]
  (when-let [ship (shipment db shipment-id)]
    (when-let [id (:shipment/current-location ship)]
      (location db id))))
