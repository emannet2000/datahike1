(ns yyc.domain.authz)

(def roles
  #{:broker_admin :broker_dispatcher :store_owner :store_staff :carrier_admin :driver})

(def permission-table
  {:freight/publish        #{:broker_admin :broker_dispatcher}
   :freight/cancel         #{:broker_admin :broker_dispatcher :store_owner}
   :freight/create         #{:store_owner :store_staff}
   :freight/update         #{:store_owner :store_staff}
   :freight/submit         #{:store_owner :store_staff}
   :bid/accept             #{:store_owner}
   :bid/submit             #{:driver}
   :bid/revise             #{:driver}
   :bid/withdraw           #{:driver}
   :bid/rebid              #{:driver}
   :assignment/confirm     #{:broker_admin :broker_dispatcher}
   :assignment/refuse      #{:broker_admin :broker_dispatcher}
   :assignment/reopen      #{:broker_admin :broker_dispatcher}
   :assignment/fail        #{:broker_admin :broker_dispatcher}
   :assignment/cancel      #{:broker_admin :broker_dispatcher :driver}
   :shipment/advance       #{:driver}
   :shipment/verify        #{:broker_admin :broker_dispatcher}
   :gps/ingest             #{:driver}
   :gps/fleet              #{:broker_admin :broker_dispatcher}
   :exception/acknowledge  #{:broker_admin :broker_dispatcher}
   :exception/resolve      #{:broker_admin :broker_dispatcher}
   :exception/report       #{:store_owner :driver}
   :settings/write         #{:broker_admin}
   :document/carrier-write #{:carrier_admin}})

(def collection-rules
  {:bids/list {:driver :not-found}})

(defn permitted? [actor permission]
  (contains? (get permission-table permission #{}) (:role actor)))

(defn same-store? [actor resource]
  (and (= :store (:organization-type actor))
       (= (:organization-id actor) (:store-id resource))))

(defn assigned-driver? [actor shipment]
  (and (= :driver (:role actor))
       (= (:driver-id actor) (:driver-id shipment))))

(defn broker? [actor]
  (contains? #{:broker_admin :broker_dispatcher} (:role actor)))

(defn visible?
  "resource is a map with :store-id and optional :driver-id, :carrier-id."
  [actor resource]
  (or (broker? actor)
      (same-store? actor resource)
      (and (= :carrier (:organization-type actor))
           (= (:organization-id actor) (:carrier-id resource)))
      (assigned-driver? actor resource)))

(defn scope-code
  "Returns :ok, :forbidden, or :not-found.
   Same-org role denial is :forbidden. Cross-org is :not-found.
   :bids/list for a driver is :not-found before visibility."
  ([actor resource]
   (scope-code actor nil resource))
  ([actor permission resource]
   (if-let [forced (get-in collection-rules [permission (:role actor)])]
     forced
     (cond
       (and resource (not (visible? actor resource))) :not-found
       (and permission (not (permitted? actor permission))) :forbidden
       :else :ok))))
