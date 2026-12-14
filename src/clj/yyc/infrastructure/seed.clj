(ns yyc.infrastructure.seed
  "Demo records for an empty database. No fee rule is installed."
  (:require [buddy.hashers :as hashers]
            [datahike.api :as d]
            [yyc.domain.exception.rules :as rules]
            [yyc.infrastructure.clock :as clock]))

(def broker-id #uuid "00000000-0000-4000-8000-000000000001")
(def store-id #uuid "00000000-0000-4000-8000-000000000002")
(def carrier-id #uuid "00000000-0000-4000-8000-000000000003")

(def flor-id #uuid "00000000-0000-4000-8000-0000000000a1")
(def ada-id #uuid "00000000-0000-4000-8000-0000000000a2")
(def sam-id #uuid "00000000-0000-4000-8000-0000000000a3")
(def lee-id #uuid "00000000-0000-4000-8000-0000000000a4")
(def ned-id #uuid "00000000-0000-4000-8000-0000000000a5")
(def mia-id #uuid "00000000-0000-4000-8000-0000000000a6")
(def cara-id #uuid "00000000-0000-4000-8000-0000000000a7")
(def kai-id #uuid "00000000-0000-4000-8000-0000000000a8")

(def sam-driver-id #uuid "00000000-0000-4000-8000-000000000030")
(def lee-driver-id #uuid "00000000-0000-4000-8000-000000000032")
(def kai-driver-id #uuid "00000000-0000-4000-8000-000000000034")
(def sam-vehicle-id #uuid "00000000-0000-4000-8000-000000000031")
(def lee-vehicle-id #uuid "00000000-0000-4000-8000-000000000033")

(def draft-id #uuid "00000000-0000-4000-8000-000000000011")
(def open-id #uuid "00000000-0000-4000-8000-000000000010")
(def bid-id #uuid "00000000-0000-4000-8000-000000000020")
(def kai-bid-id #uuid "00000000-0000-4000-8000-000000000021")

(defn- user [id email name password-hash]
  {:user/id id
   :user/email email
   :user/password-hash password-hash
   :user/display-name name
   :user/status :active})

(defn- membership [id user-id org-id role]
  {:membership/id id
   :membership/user [:user/id user-id]
   :membership/organization [:organization/id org-id]
   :membership/role role
   :membership/status :active})

(defn- freight [id status now]
  {:freight-request/id id
   :freight-request/store [:organization/id store-id]
   :freight-request/created-by [:user/id ada-id]
   :freight-request/status status
   :freight-request/version (if (= status :draft) 0 1)
   :freight-request/cargo-description "Mixed produce, chilled"
   :freight-request/quantity "48"
   :freight-request/quantity-unit "cases"
   :freight-request/weight-g 4800000
   :freight-request/equipment-type :reefer
   :freight-request/instructions "Keep at 2 C."
   :freight-request/pickup-address "1234 17 Ave SW, Calgary"
   :freight-request/pickup-lat 51.037
   :freight-request/pickup-lng -114.085
   :freight-request/pickup-timezone "America/Edmonton"
   :freight-request/delivery-address "88 Memorial Dr NE, Calgary"
   :freight-request/delivery-lat 51.052
   :freight-request/delivery-lng -114.042
   :freight-request/delivery-timezone "America/Edmonton"
   :freight-request/pickup-window-start (clock/date (+ now (* 60 60 1000)))
   :freight-request/pickup-window-end (clock/date (+ now (* 3 60 60 1000)))
   :freight-request/delivery-window-start (clock/date (+ now (* 5 60 60 1000)))
   :freight-request/delivery-window-end (clock/date (+ now (* 8 60 60 1000)))
   :freight-request/submitted-at (clock/date now)})

(defn- doc [id type & {:keys [driver vehicle]}]
  (cond-> {:document/id id
           :document/owner [:organization/id carrier-id]
           :document/type type
           :document/storage-key (str "seed/" id)
           :document/content-type "text/plain"
           :document/byte-size 4
           :document/filename (str (name type) ".txt")
           :document/uploaded-by [:user/id cara-id]
           :document/expires-on (clock/date (+ (clock/now-ms) (* 400 24 60 60 1000)))}
    driver (assoc :document/driver [:driver/id driver])
    vehicle (assoc :document/vehicle [:vehicle/id vehicle])))

(defn- rule [detector]
  (cond-> {:exception-rule/kind (:kind detector)
           :exception-rule/enabled (not (:needs-threshold detector))
           :exception-rule/severity (:severity detector)}
    false (assoc :exception-rule/threshold-ms nil)))

(defn demo-tx-data
  [password-hash now]
  (vec
   (concat
    [{:organization/id broker-id
      :organization/type :broker
      :organization/legal-name "YYC Brokerage"
      :organization/status :active}
     {:organization/id store-id
      :organization/type :store
      :organization/legal-name "Market Fresh"
      :organization/status :active}
     {:organization/id carrier-id
      :organization/type :carrier
      :organization/legal-name "Northline"
      :organization/status :active}
     {:store-site/id #uuid "00000000-0000-4000-8000-000000000040"
      :store-site/organization [:organization/id store-id]
      :store-site/name "17th Ave"
      :store-site/address "1234 17 Ave SW, Calgary"
      :store-site/lat 51.037
      :store-site/lng -114.085
      :store-site/timezone "America/Edmonton"}]
    [(user flor-id "flor@yyc.example" "Flor" password-hash)
     (user ned-id "ned@yyc.example" "Ned" password-hash)
     (user ada-id "ada@market.example" "Ada" password-hash)
     (user mia-id "mia@market.example" "Mia" password-hash)
     (user sam-id "sam@northline.example" "Sam" password-hash)
     (user lee-id "lee@northline.example" "Lee" password-hash)
     (user cara-id "cara@northline.example" "Cara" password-hash)
     (user kai-id "kai@northline.example" "Kai" password-hash)]
    [(membership #uuid "00000000-0000-4000-8000-0000000000b1" flor-id broker-id :broker_admin)
     (membership #uuid "00000000-0000-4000-8000-0000000000b2" ned-id broker-id :broker_dispatcher)
     (membership #uuid "00000000-0000-4000-8000-0000000000b3" ada-id store-id :store_owner)
     (membership #uuid "00000000-0000-4000-8000-0000000000b4" mia-id store-id :store_staff)
     (membership #uuid "00000000-0000-4000-8000-0000000000b5" sam-id carrier-id :driver)
     (membership #uuid "00000000-0000-4000-8000-0000000000b6" lee-id carrier-id :driver)
     (membership #uuid "00000000-0000-4000-8000-0000000000b7" cara-id carrier-id :carrier_admin)
     (membership #uuid "00000000-0000-4000-8000-0000000000b8" kai-id carrier-id :driver)]
    [{:driver/id sam-driver-id
      :driver/user [:user/id sam-id]
      :driver/carrier [:organization/id carrier-id]
      :driver/status :active}
     {:driver/id lee-driver-id
      :driver/user [:user/id lee-id]
      :driver/carrier [:organization/id carrier-id]
      :driver/status :active}
     {:driver/id kai-driver-id
      :driver/user [:user/id kai-id]
      :driver/carrier [:organization/id carrier-id]
      :driver/status :active}
     {:vehicle/id sam-vehicle-id
      :vehicle/carrier [:organization/id carrier-id]
      :vehicle/equipment-type :reefer
      :vehicle/plate "YYC-4310"
      :vehicle/status :active}
     {:vehicle/id lee-vehicle-id
      :vehicle/carrier [:organization/id carrier-id]
      :vehicle/equipment-type :reefer
      :vehicle/plate "YYC-2281"
      :vehicle/status :active}]
    [(doc #uuid "00000000-0000-4000-8000-0000000000d1" :identity :driver sam-driver-id)
     (doc #uuid "00000000-0000-4000-8000-0000000000d2" :carrier-authority)
     (doc #uuid "00000000-0000-4000-8000-0000000000d3" :insurance :driver sam-driver-id)
     (doc #uuid "00000000-0000-4000-8000-0000000000d4" :vehicle-registration :vehicle sam-vehicle-id)
     (doc #uuid "00000000-0000-4000-8000-0000000000d5" :identity :driver lee-driver-id)
     (doc #uuid "00000000-0000-4000-8000-0000000000d6" :carrier-authority)
     (doc #uuid "00000000-0000-4000-8000-0000000000d7" :vehicle-registration :vehicle lee-vehicle-id)
     (doc #uuid "00000000-0000-4000-8000-0000000000d8" :identity :driver kai-driver-id)
     (doc #uuid "00000000-0000-4000-8000-0000000000d9" :insurance :driver kai-driver-id)]
    (map rule rules/detectors)
    [(freight draft-id :draft now)
     (assoc (freight open-id :open now)
            :freight-request/published-at (clock/date now))
     {:bid/id bid-id
      :bid/freight-request [:freight-request/id open-id]
      :bid/driver [:driver/id sam-driver-id]
      :bid/carrier [:organization/id carrier-id]
      :bid/vehicle [:vehicle/id sam-vehicle-id]
      :bid/amount-cents 185000
      :bid/currency :CAD
      :bid/status :submitted
      :bid/revision 1}
     {:bid/id kai-bid-id
      :bid/freight-request [:freight-request/id open-id]
      :bid/driver [:driver/id kai-driver-id]
      :bid/carrier [:organization/id carrier-id]
      :bid/vehicle [:vehicle/id sam-vehicle-id]
      :bid/amount-cents 190000
      :bid/currency :CAD
      :bid/status :submitted
      :bid/revision 1}])))

(defn ensure!
  [conn]
  (when-not (d/q '[:find ?e . :where [?e :user/email "flor@yyc.example"]] @conn)
    (d/transact conn {:tx-data (demo-tx-data (hashers/derive "yyc-demo")
                                            (clock/now-ms))}))
  conn)
