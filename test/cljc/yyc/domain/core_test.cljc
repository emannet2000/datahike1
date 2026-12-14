(ns yyc.domain.core-test
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [yyc.domain.ai :as ai]
            [yyc.domain.attention :as attention]
            [yyc.domain.authz :as authz]
            [yyc.domain.bidding.decide :as bidding]
            [yyc.domain.bidding.eligibility :as eligibility]
            [yyc.domain.bidding.transitions :as bid-tx]
            [yyc.domain.command :as command]
            [yyc.domain.dispatch.decide :as dispatch]
            [yyc.domain.dispatch.fee :as fee]
            [yyc.domain.dispatch.transitions :as assignment-tx]
            [yyc.domain.exception.rules :as rules]
            [yyc.domain.freight.transitions :as freight]
            [yyc.domain.gps.authorize :as gps-auth]
            [yyc.domain.gps.freshness :as freshness]
            [yyc.domain.shipment.decide :as shipment]
            [yyc.domain.shipment.transitions :as shipment-tx]
            [yyc.domain.transition :as transition]
            [yyc.ui.attention :as ui]))

(def store-id #uuid "00000000-0000-4000-8000-000000000002")
(def other-store #uuid "00000000-0000-4000-8000-0000000000f2")
(def driver-id #uuid "00000000-0000-4000-8000-000000000030")
(def carrier-id #uuid "00000000-0000-4000-8000-000000000003")
(def vehicle-id #uuid "00000000-0000-4000-8000-000000000031")
(def request-id #uuid "00000000-0000-4000-8000-000000000010")
(def bid-id #uuid "00000000-0000-4000-8000-000000000020")
(def user-id #uuid "00000000-0000-4000-8000-0000000000aa")

(defn store-actor []
  {:user-id user-id
   :membership-id #uuid "00000000-0000-4000-8000-0000000000ab"
   :organization-id store-id
   :organization-type :store
   :role :store_owner
   :driver-id nil})

(defn broker-actor []
  {:user-id user-id
   :organization-id #uuid "00000000-0000-4000-8000-000000000001"
   :organization-type :broker
   :role :broker_dispatcher
   :driver-id nil})

(defn driver-actor []
  {:user-id #uuid "00000000-0000-4000-8000-0000000000d1"
   :organization-id carrier-id
   :organization-type :carrier
   :role :driver
   :driver-id driver-id})

(defn docs []
  [{:document/type :identity :document/expires-on nil}
   {:document/type :carrier-authority :document/expires-on nil}
   {:document/type :insurance :document/expires-on nil}
   {:document/type :vehicle-registration :document/expires-on nil}])

(defn eligible-parts []
  {:driver {:driver/status :active :driver/carrier carrier-id}
   :carrier {:organization/status :active :organization/type :carrier}
   :vehicle {:vehicle/status :active :vehicle/carrier carrier-id :vehicle/equipment-type :reefer}
   :request {:freight-request/equipment-type :reefer}
   :documents (docs)
   :now 1000
   :active-assignment? false})

(defn request
  ([status] (request status nil))
  ([status accepted]
   {:freight-request/id request-id
    :freight-request/status status
    :freight-request/version 2
    :store-id store-id
    :freight-request/store store-id
    :freight-request/equipment-type :reefer
    :freight-request/accepted-bid accepted
    :freight-request/submitted-at 1
    :freight-request/pickup-window-end 5000}))

(defn bid
  ([status] (bid status 1))
  ([status revision]
   {:bid/id bid-id
    :bid/freight-request request-id
    :bid/driver driver-id
    :bid/carrier carrier-id
    :bid/vehicle vehicle-id
    :bid/status status
    :bid/revision revision
    :bid/amount-cents 185000
    :bid/currency :CAD}))

(defn accept-view [status bid-status]
  (merge (eligible-parts)
         {:request (request status)
          :bid (bid bid-status)
          :actor (store-actor)
          :now 1000
          :existing-command nil
          :request-hash "h"
          :expected-version 2}))

(defn confirm-view []
  (merge (eligible-parts)
         {:request (request :award-pending bid-id)
          :bid (bid :accepted)
          :actor (broker-actor)
          :now 1000
          :fee-rule {:fee-rule/id :flat :flat-cents 15000}
          :other-live-bids []
          :assignment-id #uuid "00000000-0000-4000-8000-000000000041"
          :shipment-id #uuid "00000000-0000-4000-8000-000000000040"
          :delivery-event-id #uuid "00000000-0000-4000-8000-000000000042"
          :existing-command nil
          :request-hash "h"
          :expected-version 2}))

(defn shipment-view [status]
  {:shipment {:shipment/id #uuid "00000000-0000-4000-8000-000000000040"
              :shipment/operational-status status
              :shipment/closed-as nil
              :shipment/tracking-active false
              :shipment/version 0
              :driver-id driver-id
              :store-id store-id}
   :actor (driver-actor)
   :now 1000
   :existing-command nil
   :request-hash "h"
   :expected-version 0
   :pod-document {:document/id #uuid "00000000-0000-4000-8000-000000000050"
                  :document/type :proof-of-delivery
                  :document/shipment #uuid "00000000-0000-4000-8000-000000000040"}
   :delivery-event-id #uuid "00000000-0000-4000-8000-000000000051"})

(deftest accept-does-not-create-an-assignment
  (let [decision (bidding/accept-bid (accept-view :open :submitted))]
    (is (= :award-pending (get-in decision [:result :freight-request/status])))
    (is (not-any? #(= :entity (:op %)) (:changes decision)))
    (is (= [:bid.accepted] (map :event/name (:events decision))))))

(deftest confirm-rejects-a-different-bid
  (let [view (-> (confirm-view)
                 (assoc-in [:request :freight-request/accepted-bid] (random-uuid)))]
    (is (= :illegal-transition (:code (:error (dispatch/confirm-assignment view)))))))

(deftest confirm-without-fee-rule-has-no-changes
  (let [decision (dispatch/confirm-assignment (assoc (confirm-view) :fee-rule nil))]
    (is (= :fee-rule-unconfigured (:code (:error decision))))
    (is (nil? (:changes decision)))))

(deftest confirm-freezes-cents-and-does-not-retouch-them
  (let [decision (dispatch/confirm-assignment (confirm-view))
        snapshot-attrs #{:assignment/carrier-amount-cents
                         :assignment/fee-cents
                         :assignment/store-amount-cents
                         :assignment/fee-rule-id}
        later (rest (:changes decision))]
    (is (= 185000 (get-in decision [:result :assignment/carrier-amount-cents])))
    (is (= 15000 (get-in decision [:result :assignment/fee-cents])))
    (is (= 200000 (get-in decision [:result :assignment/store-amount-cents])))
    (is (not-any? #(contains? snapshot-attrs (:attribute %)) later))))

(deftest confirm-eligibility-failure-commits-an-exception-and-no-assignment
  (let [decision (dispatch/confirm-assignment
                  (assoc-in (confirm-view) [:documents] (drop-last (docs))))]
    (is (= [] (:changes decision)))
    (is (= :assignment-eligibility-failed (get-in decision [:exception :exception/kind])))
    (is (= [:assignment.eligibility-failed] (map :event/name (:events decision))))
    (is (not-any? #(= :entity (:op %)) (:changes decision)))))

(deftest skip-transit-is-illegal
  (is (= :illegal-transition
         (:code (:error (shipment/advance (shipment-view :awaiting-pickup) :start-transit))))))

(deftest store-mismatch-is-not-found
  (let [view (accept-view :open :submitted)]
    (is (= :not-found
           (:code (:error (bidding/accept-bid (assoc-in view [:actor :organization-id] (random-uuid)))))))))

(deftest eligibility-fails-closed-without-insurance
  (is (eligibility/eligible? (eligible-parts)))
  (is (not (eligibility/eligible?
            (assoc (eligible-parts) :documents
                   (remove #(= :insurance (:document/type %)) (docs)))))))

(deftest fee-compute-never-returns-a-percentage
  (is (= :fee-rule-unconfigured
         (:code (:error (fee/compute {:fee-rule/id :percent :percent 10} 100)))))
  (is (= :fee-rule-unconfigured (:code (:error (fee/compute nil 100)))))
  (let [got (fee/compute {:fee-rule/id :flat :flat-cents 10} 100)]
    (is (= 10 (:fee-cents got)))
    (is (not (contains? got :percent)))
    (is (= 110 (:store-amount-cents got)))))

(deftest attention-includes-award-pending-and-delivered
  (let [got (attention/items
             {:exceptions [{:exception/id (random-uuid)
                            :exception/status :resolved
                            :exception/kind :delivery-delay
                            :exception/severity :urgent}]
              :requests [{:freight-request/id request-id
                          :freight-request/status :award-pending
                          :freight-request/accepted-bid bid-id}]
              :shipments [{:shipment/id (random-uuid)
                           :shipment/operational-status :delivered}]})]
    (is (some #(= :award-pending (:kind %)) got))
    (is (some #(= "Proof of delivery needs verification" (:title %)) got))
    (is (not-any? #(= :resolved (:status %)) got))))

(deftest idempotency-distinguishes-proceed-replay-and-reused
  (is (= :proceed (command/idempotency nil "a")))
  (is (= :replay (command/idempotency {:command/request-hash "a"} "a")))
  (is (= :reused (command/idempotency {:command/request-hash "a"} "b"))))

(deftest tracking-start-from-delivered-is-illegal
  (is (= :illegal-transition
         (:code (:error (shipment/advance (shipment-view :delivered) :start-tracking))))))

(deftest progress-after-closed-as-is-illegal
  (let [view (assoc-in (shipment-view :at-pickup) [:shipment :shipment/closed-as] :cancelled)]
    (is (= :illegal-transition
           (:code (:error (shipment/advance view :confirm-pickup)))))))

(deftest submit-pod-forces-tracking-off
  (let [view (assoc-in (shipment-view :at-delivery) [:shipment :shipment/tracking-active] true)
        decision (shipment/advance view :submit-pod)]
    (is (= :delivered (get-in decision [:result :shipment/operational-status])))
    (is (some #(and (= :cas (:op %))
                    (= :shipment/tracking-active (:attribute %))
                    (false? (:new %)))
              (:changes decision)))))

(deftest freshness-cases
  (is (= :unconfigured (freshness/classify 1 10 true nil)))
  (is (= :none (freshness/classify nil 10 true 5)))
  (is (= :last-known (freshness/classify 1 10 false 5)))
  (is (= :stale (freshness/classify 1 10 true 5)))
  (is (= :live (freshness/classify 8 10 true 5))))

(deftest gps-cross-driver-is-not-found-and-broker-is-forbidden
  (let [ship {:driver-id driver-id
              :shipment/operational-status :in-transit
              :shipment/tracking-active true
              :shipment/closed-as nil}]
    (is (= :not-found
           (:code (:error (gps-auth/authorize-point (assoc (driver-actor) :driver-id (random-uuid)) ship)))))
    (is (= :forbidden (:code (:error (gps-auth/authorize-point (broker-actor) ship)))))
    (is (= :illegal-transition
           (:code (:error (gps-auth/authorize-point (driver-actor)
                                                   (assoc ship :shipment/tracking-active false))))))
    (is (= {:ok true} (gps-auth/authorize-point (driver-actor) ship)))))

(deftest disabled-rule-and-nil-threshold-produce-nil
  (let [detector (first (filter #(= :pickup-delay (:kind %)) rules/detectors))
        ctx {:now 100000
             :shipment {:shipment/id (random-uuid)
                        :shipment/operational-status :awaiting-pickup
                        :shipment/closed-as nil}
             :request {:freight-request/pickup-window-end 1}}]
    (is (nil? (rules/interpret detector (assoc ctx :rule {:exception-rule/enabled false
                                                          :exception-rule/threshold-ms 1}))))
    (is (nil? (rules/interpret detector (assoc ctx :rule {:exception-rule/enabled true
                                                          :exception-rule/threshold-ms nil}))))
    (is (some? (rules/interpret detector (assoc ctx :rule {:exception-rule/enabled true
                                                           :exception-rule/threshold-ms 1}))))))

(deftest home-view-renders-attention-titles
  (let [items [{:kind :award-pending :severity :attention :title "Assignment needs approval"
                :freight-request-id request-id}
               {:kind :pod-awaiting-verification :severity :attention
                :title "Proof of delivery needs verification"
                :shipment-id (random-uuid)}]
        hiccup (ui/attention-home items)
        text (pr-str hiccup)]
    (is (re-find #"Assignment needs approval" text))
    (is (re-find #"Proof of delivery needs verification" text))))

(defn- table-spec [table statuses commands]
  (prop/for-all [from (gen/elements (vec statuses))
                 cmd (gen/elements (vec commands))]
    (let [got (transition/move table from cmd)
          want (get table [from cmd])]
      (if want
        (= want (:to got))
        (= :illegal-transition (:code (:error got)))))))

(defspec move-matches-the-freight-table
  200
  (table-spec freight/table freight/statuses freight/commands))

(defspec move-matches-the-bid-table
  200
  (table-spec bid-tx/table bid-tx/statuses bid-tx/commands))

(defspec move-matches-the-assignment-table
  100
  (table-spec assignment-tx/table assignment-tx/statuses assignment-tx/commands))

(defspec move-matches-the-shipment-progress
  200
  (table-spec shipment-tx/progress shipment-tx/statuses shipment-tx/commands))

(defspec permissions-match-the-matrix
  300
  (prop/for-all [role (gen/elements (vec authz/roles))
                 permission (gen/elements (vec (keys authz/permission-table)))]
    (= (contains? (get authz/permission-table permission) role)
       (authz/permitted? {:role role} permission))))

(defspec hidden-resources-are-not-found
  200
  (prop/for-all [actor (gen/one-of
                        [(gen/fmap (fn [id]
                                     {:role :store_owner
                                      :organization-type :store
                                      :organization-id id})
                                   gen/uuid)
                         (gen/fmap (fn [id]
                                     {:role :driver
                                      :organization-type :carrier
                                      :organization-id (random-uuid)
                                      :driver-id id})
                                   gen/uuid)])
                 resource (gen/one-of
                           [(gen/fmap (fn [id] {:store-id id :kind :request}) gen/uuid)
                            (gen/fmap (fn [id] {:store-id (random-uuid) :driver-id id :kind :shipment}) gen/uuid)
                            (gen/fmap (fn [id] {:store-id (random-uuid) :driver-id id :kind :bid}) gen/uuid)])]
    (let [code (authz/scope-code actor resource)]
      (or (authz/visible? actor resource)
          (= :not-found code)))))

(defn- apply-accept [request bids decision bid-id]
  (if (:error decision)
    [request bids]
    [(assoc request
            :freight-request/status :award-pending
            :freight-request/accepted-bid bid-id
            :freight-request/version (inc (:freight-request/version request)))
     (mapv #(if (= bid-id (:bid/id %)) (assoc % :bid/status :accepted) %) bids)]))

(defspec fold-accepts-one-bid
  100
  (prop/for-all [bid-ids (gen/vector-distinct gen/uuid {:min-elements 2 :max-elements 6})]
    (let [start-request {:freight-request/id request-id
                         :freight-request/status :open
                         :freight-request/version 1
                         :store-id store-id
                         :freight-request/accepted-bid nil
                         :freight-request/equipment-type :reefer}
          start-bids (mapv (fn [id]
                             {:bid/id id
                              :bid/freight-request request-id
                              :bid/driver driver-id
                              :bid/carrier carrier-id
                              :bid/vehicle vehicle-id
                              :bid/status :submitted
                              :bid/revision 1
                              :bid/amount-cents 100})
                           bid-ids)
          [end-request end-bids]
          (reduce (fn [[req bids] bid-id]
                    (let [chosen (first (filter #(= bid-id (:bid/id %)) bids))
                          decision (bidding/accept-bid
                                    (merge (eligible-parts)
                                           {:request req
                                            :bid chosen
                                            :actor (store-actor)
                                            :expected-version (:freight-request/version req)}))]
                      (apply-accept req bids decision bid-id)))
                  [start-request start-bids]
                  bid-ids)]
      (and (= :award-pending (:freight-request/status end-request))
           (= 1 (count (filter #(= :accepted (:bid/status %)) end-bids)))))))

(deftest refuse-releases-revision-one-to-submitted
  (let [view (-> (confirm-view)
                 (assoc :actor (broker-actor) :fee-rule nil))
        decision (dispatch/refuse-assignment view)]
    (is (= :open (get-in decision [:result :freight-request/status])))
    (is (= :submitted (get-in decision [:result :bid/status])))
    (is (some #(= :retract (:op %)) (:changes decision)))))

(deftest ai-recommend-does-not-name-a-transact
  (let [got (ai/recommend {:question "summarize today"
                                      :attention-items []
                                      :shipments []})]
    (is (= :daily-summary (:recommendation/kind got)))
    (is (nil? (:recommendation/suggested-command got)))))
