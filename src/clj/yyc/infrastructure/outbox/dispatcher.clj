(ns yyc.infrastructure.outbox.dispatcher
  "Publishes outbox rows, records payment obligations, and opens exception drafts.
   Marking published-at is its own transaction and does not create a new outbox row."
  (:require [clojure.edn :as edn]
            [datahike.api :as d]
            [datahike.core :as datahike]
            [yyc.domain.exception.rules :as rules]
            [yyc.infrastructure.clock :as clock]
            [yyc.infrastructure.datahike.decision :as decision]
            [yyc.infrastructure.datahike.pull :as pull]
            [yyc.infrastructure.datahike.transact :as tx]
            [yyc.infrastructure.ids :as ids]
            [yyc.infrastructure.ws.hub :as hub]))

(defonce running (atom false))

(defn- unpublished [db]
  (into []
        (keep (fn [id]
                (let [row (d/pull db '[*] [:outbox/id id])]
                  (when-not (contains? row :outbox/published-at)
                    {:outbox/id id
                     :outbox/name (:outbox/name row)
                     :outbox/occurred-at (:outbox/occurred-at row)
                     :payload (try (edn/read-string (:outbox/payload-edn row))
                                   (catch Throwable _ {}))}))))
        (d/q '[:find [?id ...] :where [?e :outbox/id ?id]] db)))

(defn- already-notified? [db outbox-id user-id]
  (boolean
   (d/q '[:find ?n .
          :in $ ?oid ?uid
          :where
          [?o :outbox/id ?oid]
          [?u :user/id ?uid]
          [?n :notification/source-event ?o]
          [?n :notification/recipient ?u]]
        db outbox-id user-id)))

(defn- recipients [db payload]
  (distinct
   (concat (pull/broker-user-ids db)
           (when-let [store-id (:store-id payload)]
             (pull/user-ids-for-org db store-id #{:store_owner :store_staff}))
           (when-let [driver-id (:driver-id payload)]
             (when-let [driver (pull/driver db driver-id)]
               [(:driver/user driver)])))))

(defn- notify! [conn outbox-id name payload]
  (let [db @conn
        rows (keep (fn [user-id]
                     (when-not (already-notified? db outbox-id user-id)
                       {:notification/id (ids/new-id)
                        :notification/recipient [:user/id user-id]
                        :notification/kind name
                        :notification/payload-edn (pr-str payload)
                        :notification/source-event [:outbox/id outbox-id]}))
                   (recipients db payload))]
    (when (seq rows)
      (d/transact conn {:tx-data (vec rows)}))))

(defn- write-drafts! [conn drafts now]
  (let [tx (mapcat (fn [draft]
                     (decision/decision->tx-data
                      {:exception draft
                       :changes []
                       :events []
                       :audit []
                       :result {:exception/kind (:exception/kind draft)}}
                      {:now now :id-fn ids/new-id}))
                   drafts)]
    (when (seq tx)
      (d/transact conn {:tx-data (vec tx)})
      true)))

(defn- fresh-drafts [db drafts]
  (remove #(pull/open-dedupe? db (:exception/dedupe-key %)) drafts))

(defn- event-ctx [db now name payload outbox-id]
  (let [shipment-id (or (:shipment-id payload) (:shipment/id payload))
        request-id (or (:freight-request-id payload) (:freight-request/id payload))
        ship (when shipment-id (pull/shipment db shipment-id))]
    {:now now
     :event {:event/name name
             :event/id (or (:event/id payload) outbox-id)
             :event/payload payload}
     :shipment ship
     :request (when-let [rid (or request-id (:freight-request-id ship))]
                (pull/freight db rid))
     :latest-fix (when shipment-id (pull/latest-fix db shipment-id))
     :delivery-event/arrived-delivery (when shipment-id
                                        (pull/arrived-delivery-at db shipment-id))}))

(defn- interpret! [conn ctx]
  (let [db @conn
        drafts (->> (rules/interpret-all ctx (pull/exception-rules db))
                    (map (fn [draft]
                           (assoc draft :exception/store (or (:exception/store draft)
                                                             (:store-id (:shipment ctx))
                                                             (:store-id (:request ctx))))))
                    (fresh-drafts db))]
    (write-drafts! conn drafts (:now ctx))))

(defn- consume! [conn row]
  (let [name (:outbox/name row)
        payload (:payload row)
        now (clock/now-ms)]
    (when (= name :shipment.completed)
      (tx/run-decision! conn :yyc.tx/record-obligation
                        {:event {:event/name name
                                 :event/id (:outbox/id row)
                                 :event/payload payload}
                         :payment-ids [(ids/new-id) (ids/new-id)]
                         :now now
                         :id-fn ids/new-id
                         :command/name :payment/record}))
    (notify! conn (:outbox/id row) name payload)
    (interpret! conn (event-ctx @conn now name payload (:outbox/id row)))
    (when-let [shipment-id (:shipment-id payload)]
      (hub/publish! conn {:type :shipment.status-changed
                          :shipment-id shipment-id
                          :name name}))
    (when (#{:exception.opened :exception.resolved :bid.accepted
             :assignment.confirmed :assignment.refused :shipment.delivered}
           name)
      (hub/publish! conn {:type :attention
                          :name name
                          :shipment-id (:shipment-id payload)
                          :freight-request-id (:freight-request-id payload)}))))

(defn- expire-due! [conn]
  (let [db @conn
        now (clock/now-ms)]
    (doseq [request (pull/list-freight db)
            :when (and (:freight-request/expires-at request)
                       (< (:freight-request/expires-at request) now)
                       (#{:open :award-pending} (:freight-request/status request)))]
      (tx/run-decision! conn :yyc.tx/expire-freight
                        {:freight-request-id (:freight-request/id request)
                         :now now
                         :request-hash (str "expire:" (:freight-request/id request))
                         :command/name :freight/expire
                         :id-fn ids/new-id}))
    (doseq [request (pull/list-freight db)
            bid (pull/bids-on db (:freight-request/id request))
            :when (and (:bid/expires-at bid)
                       (< (:bid/expires-at bid) now)
                       (#{:submitted :updated} (:bid/status bid)))]
      (tx/run-decision! conn :yyc.tx/expire-bid
                        {:bid-id (:bid/id bid)
                         :now now
                         :request-hash (str "expire-bid:" (:bid/id bid))
                         :command/name :bid/expire
                         :id-fn ids/new-id}))))

(defn- scan-time! [conn]
  (let [db @conn
        now (clock/now-ms)
        rules (pull/exception-rules db)
        shipment-drafts (mapcat (fn [ship]
                                  (let [ctx {:now now
                                             :shipment ship
                                             :request (pull/freight db (:freight-request-id ship))
                                             :latest-fix (pull/latest-fix db (:shipment/id ship))
                                             :delivery-event/arrived-delivery
                                             (pull/arrived-delivery-at db (:shipment/id ship))}]
                                    (map #(assoc % :exception/store (:store-id ship))
                                         (rules/interpret-all ctx rules))))
                                (pull/list-shipments db))
        document-drafts (mapcat (fn [doc]
                                  (rules/interpret-all {:now now :document doc} rules))
                                (pull/list-documents db))]
    (write-drafts! conn (fresh-drafts db (concat shipment-drafts document-drafts)) now)))

(defn sweep!
  [conn]
  (when (compare-and-set! running false true)
    (try
      (loop []
        (let [rows (unpublished @conn)]
          (when (seq rows)
            (doseq [row rows]
              (try
                (consume! conn row)
                (catch Throwable t
                  (println "outbox" (:outbox/id row) (.getMessage t)))))
            (d/transact conn {:tx-data (mapv (fn [row]
                                                [:db/add [:outbox/id (:outbox/id row)]
                                                 :outbox/published-at (clock/date (clock/now-ms))])
                                              rows)})
            (recur))))
      (expire-due! conn)
      (scan-time! conn)
      (finally
        (reset! running false)))
    (when (seq (unpublished @conn))
      (sweep! conn))))

(defn start!
  [conn]
  (datahike/listen! conn ::yyc-outbox (fn [_] (sweep! conn)))
  (sweep! conn)
  conn)
