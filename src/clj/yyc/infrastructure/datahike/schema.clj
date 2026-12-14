(ns yyc.infrastructure.datahike.schema)

(defn- attr
  [ident value-type & {:keys [unique index]}]
  (cond-> {:db/ident ident
           :db/valueType value-type
           :db/cardinality :db.cardinality/one}
    unique (assoc :db/unique unique)
    index (assoc :db/index true)))

(defn- tuple-attr
  [ident components]
  {:db/ident ident
   :db/valueType :db.type/tuple
   :db/tupleAttrs components
   :db/cardinality :db.cardinality/one
   :db/unique :db.unique/identity
   :db/index true})

(def attributes
  [(attr :organization/id :db.type/uuid :unique :db.unique/identity :index true)
   (attr :organization/type :db.type/keyword :index true)
   (attr :organization/legal-name :db.type/string)
   (attr :organization/status :db.type/keyword :index true)

   (attr :user/id :db.type/uuid :unique :db.unique/identity :index true)
   (attr :user/email :db.type/string :unique :db.unique/identity :index true)
   (attr :user/password-hash :db.type/string)
   (attr :user/display-name :db.type/string)
   (attr :user/status :db.type/keyword)

   (attr :membership/id :db.type/uuid :unique :db.unique/identity :index true)
   (attr :membership/user :db.type/ref :index true)
   (attr :membership/organization :db.type/ref :index true)
   (attr :membership/role :db.type/keyword :index true)
   (attr :membership/status :db.type/keyword)
   (tuple-attr :membership/user+org+role [:membership/user :membership/organization :membership/role])

   (attr :store-site/id :db.type/uuid :unique :db.unique/identity :index true)
   (attr :store-site/organization :db.type/ref :index true)
   (attr :store-site/name :db.type/string)
   (attr :store-site/address :db.type/string)
   (attr :store-site/lat :db.type/double)
   (attr :store-site/lng :db.type/double)
   (attr :store-site/timezone :db.type/string)

   (attr :driver/id :db.type/uuid :unique :db.unique/identity :index true)
   (attr :driver/user :db.type/ref :unique :db.unique/identity :index true)
   (attr :driver/carrier :db.type/ref :index true)
   (attr :driver/status :db.type/keyword :index true)

   (attr :vehicle/id :db.type/uuid :unique :db.unique/identity :index true)
   (attr :vehicle/carrier :db.type/ref :index true)
   (attr :vehicle/equipment-type :db.type/keyword :index true)
   (attr :vehicle/plate :db.type/string)
   (attr :vehicle/status :db.type/keyword)

   (attr :freight-request/id :db.type/uuid :unique :db.unique/identity :index true)
   (attr :freight-request/store :db.type/ref :index true)
   (attr :freight-request/created-by :db.type/ref)
   (attr :freight-request/status :db.type/keyword :index true)
   (attr :freight-request/version :db.type/long)
   (attr :freight-request/cargo-description :db.type/string)
   (attr :freight-request/quantity :db.type/string)
   (attr :freight-request/quantity-unit :db.type/string)
   (attr :freight-request/weight-g :db.type/long)
   (attr :freight-request/equipment-type :db.type/keyword :index true)
   (attr :freight-request/vehicle-requirements-edn :db.type/string)
   (attr :freight-request/instructions :db.type/string)
   (attr :freight-request/pickup-address :db.type/string)
   (attr :freight-request/pickup-lat :db.type/double)
   (attr :freight-request/pickup-lng :db.type/double)
   (attr :freight-request/pickup-timezone :db.type/string)
   (attr :freight-request/delivery-address :db.type/string)
   (attr :freight-request/delivery-lat :db.type/double)
   (attr :freight-request/delivery-lng :db.type/double)
   (attr :freight-request/delivery-timezone :db.type/string)
   (attr :freight-request/pickup-window-start :db.type/instant)
   (attr :freight-request/pickup-window-end :db.type/instant)
   (attr :freight-request/delivery-window-start :db.type/instant)
   (attr :freight-request/delivery-window-end :db.type/instant)
   (attr :freight-request/submitted-at :db.type/instant)
   (attr :freight-request/published-at :db.type/instant)
   (attr :freight-request/expires-at :db.type/instant)
   (attr :freight-request/accepted-bid :db.type/ref :index true)
   (attr :freight-request/assignment :db.type/ref :index true)

   (attr :bid/id :db.type/uuid :unique :db.unique/identity :index true)
   (attr :bid/freight-request :db.type/ref :index true)
   (attr :bid/driver :db.type/ref :index true)
   (attr :bid/carrier :db.type/ref :index true)
   (attr :bid/vehicle :db.type/ref)
   (tuple-attr :bid/request+driver [:bid/freight-request :bid/driver])
   (attr :bid/amount-cents :db.type/long)
   (attr :bid/currency :db.type/keyword)
   (attr :bid/status :db.type/keyword :index true)
   (attr :bid/revision :db.type/long)
   (attr :bid/expires-at :db.type/instant)

   (attr :assignment/id :db.type/uuid :unique :db.unique/identity :index true)
   (attr :assignment/freight-request :db.type/ref :index true)
   (attr :assignment/bid :db.type/ref :unique :db.unique/identity :index true)
   (attr :assignment/store :db.type/ref :index true)
   (attr :assignment/driver :db.type/ref :index true)
   (attr :assignment/carrier :db.type/ref :index true)
   (attr :assignment/vehicle :db.type/ref)
   (attr :assignment/shipment :db.type/ref :index true)
   (attr :assignment/status :db.type/keyword :index true)
   (attr :assignment/carrier-amount-cents :db.type/long)
   (attr :assignment/fee-cents :db.type/long)
   (attr :assignment/store-amount-cents :db.type/long)
   (attr :assignment/fee-rule-id :db.type/keyword)
   (attr :assignment/confirmed-by :db.type/ref)
   (attr :assignment/confirmed-at :db.type/instant)
   (attr :assignment/closed-at :db.type/instant)

   (attr :shipment/id :db.type/uuid :unique :db.unique/identity :index true)
   (attr :shipment/assignment :db.type/ref :unique :db.unique/identity :index true)
   (attr :shipment/freight-request :db.type/ref :index true)
   (attr :shipment/store :db.type/ref :index true)
   (attr :shipment/driver :db.type/ref :index true)
   (attr :shipment/operational-status :db.type/keyword :index true)
   (attr :shipment/closed-as :db.type/keyword :index true)
   (attr :shipment/tracking-active :db.type/boolean :index true)
   (attr :shipment/tracking-started-at :db.type/instant)
   (attr :shipment/tracking-stopped-at :db.type/instant)
   (attr :shipment/version :db.type/long)
   (attr :shipment/pod-document :db.type/ref)
   (attr :shipment/delivered-at :db.type/instant)
   (attr :shipment/verified-by :db.type/ref)
   (attr :shipment/verified-at :db.type/instant)
   (attr :shipment/current-location :db.type/ref)

   (attr :delivery-event/id :db.type/uuid :unique :db.unique/identity :index true)
   (attr :delivery-event/shipment :db.type/ref :index true)
   (attr :delivery-event/type :db.type/keyword)
   (attr :delivery-event/actor :db.type/ref)
   (attr :delivery-event/occurred-at :db.type/instant :index true)

   (attr :location-update/id :db.type/uuid :unique :db.unique/identity :index true)
   (attr :location-update/shipment :db.type/ref :index true)
   (attr :location-update/assignment :db.type/ref)
   (attr :location-update/driver :db.type/ref :index true)
   (attr :location-update/client-key :db.type/string)
   (tuple-attr :location-update/driver+key [:location-update/driver :location-update/client-key])
   (attr :location-update/recorded-at :db.type/instant :index true)
   (attr :location-update/received-at :db.type/instant)
   (attr :location-update/lat :db.type/double)
   (attr :location-update/lng :db.type/double)
   (attr :location-update/accuracy-m :db.type/double)
   (attr :location-update/speed-mps :db.type/double)
   (attr :location-update/heading-deg :db.type/double)

   (attr :document/id :db.type/uuid :unique :db.unique/identity :index true)
   (attr :document/owner :db.type/ref :index true)
   (attr :document/type :db.type/keyword :index true)
   (attr :document/shipment :db.type/ref :index true)
   (attr :document/driver :db.type/ref)
   (attr :document/vehicle :db.type/ref)
   (attr :document/storage-key :db.type/string)
   (attr :document/content-type :db.type/string)
   (attr :document/byte-size :db.type/long)
   (attr :document/expires-on :db.type/instant :index true)
   (attr :document/uploaded-by :db.type/ref)
   (attr :document/filename :db.type/string)

   (attr :payment/id :db.type/uuid :unique :db.unique/identity :index true)
   (attr :payment/assignment :db.type/ref :index true)
   (attr :payment/shipment :db.type/ref)
   (attr :payment/direction :db.type/keyword)
   (tuple-attr :payment/assignment+direction [:payment/assignment :payment/direction])
   (attr :payment/payee :db.type/ref)
   (attr :payment/payer :db.type/ref)
   (attr :payment/amount-cents :db.type/long)
   (attr :payment/status :db.type/keyword :index true)

   (attr :exception/id :db.type/uuid :unique :db.unique/identity :index true)
   (attr :exception/kind :db.type/keyword :index true)
   (attr :exception/severity :db.type/keyword)
   (attr :exception/status :db.type/keyword :index true)
   (attr :exception/shipment :db.type/ref :index true)
   (attr :exception/freight-request :db.type/ref :index true)
   (attr :exception/assignment :db.type/ref)
   (attr :exception/store :db.type/ref :index true)
   (attr :exception/responsible-party :db.type/keyword)
   (attr :exception/description :db.type/string)
   (attr :exception/detected-at :db.type/instant :index true)
   (attr :exception/acknowledged-at :db.type/instant)
   (attr :exception/acknowledged-by :db.type/ref)
   (attr :exception/resolved-at :db.type/instant)
   (attr :exception/resolved-by :db.type/ref)
   (attr :exception/resolution :db.type/string)
   (attr :exception/dedupe-key :db.type/string :unique :db.unique/identity :index true)

   (attr :exception-rule/kind :db.type/keyword :unique :db.unique/identity :index true)
   (attr :exception-rule/enabled :db.type/boolean)
   (attr :exception-rule/severity :db.type/keyword)
   (attr :exception-rule/threshold-ms :db.type/long)

   (attr :notification/id :db.type/uuid :unique :db.unique/identity :index true)
   (attr :notification/recipient :db.type/ref :index true)
   (attr :notification/kind :db.type/keyword)
   (attr :notification/payload-edn :db.type/string)
   (attr :notification/source-event :db.type/ref)
   (attr :notification/read-at :db.type/instant)

   (attr :audit/id :db.type/uuid :unique :db.unique/identity :index true)
   (attr :audit/actor :db.type/ref :index true)
   (attr :audit/membership :db.type/ref)
   (attr :audit/action :db.type/keyword)
   (attr :audit/entity-type :db.type/keyword)
   (attr :audit/entity-id :db.type/uuid :index true)
   (attr :audit/at :db.type/instant :index true)
   (attr :audit/data-edn :db.type/string)

   (attr :outbox/id :db.type/uuid :unique :db.unique/identity :index true)
   (attr :outbox/name :db.type/keyword :index true)
   (attr :outbox/aggregate-type :db.type/keyword)
   (attr :outbox/aggregate-id :db.type/uuid :index true)
   (attr :outbox/payload-edn :db.type/string)
   (attr :outbox/occurred-at :db.type/instant :index true)
   (attr :outbox/published-at :db.type/instant :index true)

   (attr :command/id :db.type/uuid :unique :db.unique/identity :index true)
   (attr :command/actor :db.type/ref)
   (attr :command/key :db.type/string)
   (tuple-attr :command/actor+key [:command/actor :command/key])
   (attr :command/name :db.type/keyword)
   (attr :command/request-hash :db.type/string)
   (attr :command/http-status :db.type/long)
   (attr :command/response-edn :db.type/string)

   (attr :fee-rule/id :db.type/keyword :unique :db.unique/identity :index true)
   (attr :fee-rule/params-edn :db.type/string)

   (attr :setting/id :db.type/keyword :unique :db.unique/identity :index true)
   (attr :setting/value-edn :db.type/string)])

(def long-attrs
  #{:freight-request/version
    :freight-request/weight-g
    :bid/amount-cents
    :bid/revision
    :assignment/carrier-amount-cents
    :assignment/fee-cents
    :assignment/store-amount-cents
    :shipment/version
    :document/byte-size
    :payment/amount-cents
    :exception-rule/threshold-ms
    :command/http-status})

(def instant-attrs
  #{:freight-request/pickup-window-start
    :freight-request/pickup-window-end
    :freight-request/delivery-window-start
    :freight-request/delivery-window-end
    :freight-request/submitted-at
    :freight-request/published-at
    :freight-request/expires-at
    :bid/expires-at
    :assignment/confirmed-at
    :assignment/closed-at
    :shipment/tracking-started-at
    :shipment/tracking-stopped-at
    :shipment/delivered-at
    :shipment/verified-at
    :delivery-event/occurred-at
    :location-update/recorded-at
    :location-update/received-at
    :document/expires-on
    :exception/detected-at
    :exception/acknowledged-at
    :exception/resolved-at
    :notification/read-at
    :audit/at
    :outbox/occurred-at
    :outbox/published-at})
