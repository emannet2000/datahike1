(ns yyc.infrastructure.flow-test
  (:require [buddy.hashers :as hashers]
            [clojure.test :refer [deftest is testing]]
            [datahike.api :as d]
            [yyc.application.bidding :as bidding]
            [yyc.infrastructure.datahike.conn :as conn]
            [yyc.infrastructure.datahike.pull :as pull]
            [yyc.infrastructure.datahike.transact :as tx]
            [yyc.infrastructure.ids :as ids]
            [yyc.infrastructure.seed :as seed]))

(def fast-hash
  (hashers/derive "yyc-demo" {:alg :pbkdf2+sha256 :iterations 80}))

(defn boot []
  (let [connection (conn/memory!)]
    (d/transact connection {:tx-data (seed/demo-tx-data fast-hash (System/currentTimeMillis))})
    connection))

(defn actor [connection email]
  (let [user (pull/user-by-email @connection email)
        membership (first (pull/memberships-for-user @connection (:user/id user)))]
    (pull/actor @connection (:membership/id membership))))

(defn accept! [connection actor bid-id key raw version]
  (bidding/accept-bid! connection actor key raw seed/open-id
                       {:bid-id bid-id :expected-version version}))

(deftest one-accept-wins
  (let [connection (boot)
        ada (actor connection "ada@market.example")
        results (mapv deref
                      [(future (accept! connection ada seed/bid-id "k1" "body-sam" 1))
                       (future (accept! connection ada seed/kai-bid-id "k2" "body-kai" 1))])
        request (pull/freight @connection seed/open-id)]
    (is (= 1 (count (filter :result results))))
    (is (every? #(or (:result %) (:error %)) results))
    (is (= :award-pending (:freight-request/status request)))
    (is (nil? (d/q '[:find ?a . :where [?a :assignment/id]] @connection)))))

(deftest idempotency-replays-and-reuse-conflicts
  (let [connection (boot)
        ada (actor connection "ada@market.example")
        first (accept! connection ada seed/bid-id "same" "body-a" 1)
        replay (accept! connection ada seed/bid-id "same" "body-a" 1)
        reused (accept! connection ada seed/kai-bid-id "same" "body-b" 1)
        events (d/q '[:find ?e :where [?e :outbox/name :bid.accepted]] @connection)]
    (is (:result first))
    (is (= 200 (get-in replay [:replay :http-status])))
    (is (= :idempotency-key-reused (get-in reused [:error :code])))
    (is (= 1 (count events)))))

(deftest a-throw-inside-the-transaction-writes-nothing
  (let [connection (boot)
        before (pull/freight @connection seed/open-id)]
    (is (thrown? Throwable
                 (tx/run-decision! connection :yyc.tx/boom {:now (System/currentTimeMillis)})))
    (is (= before (pull/freight @connection seed/open-id)))
    (is (empty? (d/q '[:find ?e :where [?e :outbox/id]] @connection)))))

(deftest duplicate-gps-client-key-is-one-row
  (let [connection (boot)
        ada (actor connection "ada@market.example")
        flor (actor connection "flor@yyc.example")
        _ (tx/run-decision! connection :yyc.tx/install-fee-rule
                            {:actor flor :now (System/currentTimeMillis) :idempotency-key "fee"
                             :request-hash "fee" :command/name :settings/fee-rule
                             :fee-rule {:fee-rule/id :flat :flat-cents 100}
                             :id-fn ids/new-id})
        accepted (accept! connection ada seed/bid-id "acc" "acc" 1)
        _ (is (:result accepted) (pr-str accepted))
        confirmed (tx/run-decision! connection :yyc.tx/confirm-assignment
                                    {:actor flor
                                     :now (System/currentTimeMillis)
                                     :idempotency-key "confirm"
                                     :request-hash "confirm"
                                     :command/name :assignments/confirm
                                     :freight-request-id seed/open-id
                                     :bid-id seed/bid-id
                                     :expected-version 2
                                     :assignment-id (ids/new-id)
                                     :shipment-id (ids/new-id)
                                     :delivery-event-id (ids/new-id)
                                     :id-fn ids/new-id})
        shipment-id (get-in confirmed [:result :shipment/id])
        sam (actor connection "sam@northline.example")
        _ (tx/run-decision! connection :yyc.tx/advance-shipment
                            {:actor sam :now (System/currentTimeMillis) :idempotency-key "track"
                             :request-hash "track" :command/name :start-tracking
                             :shipment-id shipment-id :progress :start-tracking
                             :expected-version 0 :delivery-event-id (ids/new-id)
                             :id-fn ids/new-id})
        now (System/currentTimeMillis)
        ingested (tx/run-decision! connection :yyc.tx/ingest-gps
                                  {:actor sam :now now :idempotency-key "gps" :request-hash "gps"
                                   :command/name :gps/ingest :shipment-id shipment-id
                                   :points [{:lat 51.04 :lng -114.08 :recorded-at now :client-key "same"}
                                            {:lat 51.05 :lng -114.07 :recorded-at (+ now 1000) :client-key "same"}]
                                   :id-fn ids/new-id})
        rows (d/q '[:find ?e :where [?e :location-update/client-key "same"]] @connection)]
    (is (= 1 (:accepted (:result ingested))) (pr-str ingested))
    (is (= 1 (:duplicates (:result ingested))))
    (is (= 1 (count rows)))
    (is shipment-id)))
