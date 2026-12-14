(ns yyc.infrastructure.datahike.decision
  "Turns a pure decision map into Datahike tx-data.
   Datahike 0.7 schema-on-write has no :db/fn value type, so callers invoke
   these functions with :db.fn/call inside the transactor."
  (:require [yyc.infrastructure.clock :as clock]
            [yyc.infrastructure.datahike.schema :as schema]
            [yyc.infrastructure.ids :as ids]))

(defn- coerce [attr value]
  (cond
    (and (contains? schema/instant-attrs attr) (number? value))
    (clock/date value)

    (and (contains? schema/long-attrs attr) (integer? value))
    (long value)

    :else value))

(defn- clean-entity [m]
  (into {}
        (keep (fn [[k v]]
                (when (some? v)
                  [k (if (vector? v) v (coerce k v))])))
        m))

(defn- change->tx [change]
  (case (:op change)
    :entity (clean-entity (:map change))
    :cas [:db/cas (:lookup change) (:attribute change)
          (coerce (:attribute change) (:old change))
          (coerce (:attribute change) (:new change))]
    :add (when (some? (:value change))
           [:db/add (:lookup change) (:attribute change)
            (coerce (:attribute change) (:value change))])
    :retract [:db/retract (:lookup change) (:attribute change)
              (if (vector? (:value change))
                (:value change)
                (coerce (:attribute change) (:value change)))]))

(defn- ref-or-nil [id-attr id]
  (when id [id-attr id]))

(defn- outbox [event now id]
  (clean-entity
   {:outbox/id id
    :outbox/name (:event/name event)
    :outbox/aggregate-type (:event/aggregate-type event)
    :outbox/aggregate-id (:event/aggregate-id event)
    :outbox/payload-edn (pr-str (merge (:event/payload event)
                                       {:event/name (:event/name event)
                                        :event/id (:event/id event)}))
    :outbox/occurred-at now}))

(defn- audit [entry actor now id]
  (clean-entity
   {:audit/id id
    :audit/actor (ref-or-nil :user/id (:user-id actor))
    :audit/membership (ref-or-nil :membership/id (:membership-id actor))
    :audit/action (:audit/action entry)
    :audit/entity-type (:audit/entity-type entry)
    :audit/entity-id (:audit/entity-id entry)
    :audit/at now
    :audit/data-edn (pr-str (dissoc entry :audit/action :audit/entity-type :audit/entity-id))}))

(defn- exception-entity [draft now id store-id]
  (clean-entity
   {:exception/id id
    :exception/kind (:exception/kind draft)
    :exception/severity (:exception/severity draft)
    :exception/status :open
    :exception/responsible-party (:exception/responsible-party draft)
    :exception/description (or (:exception/description draft) (name (:exception/kind draft)))
    :exception/dedupe-key (:exception/dedupe-key draft)
    :exception/detected-at (or (:exception/detected-at draft) now)
    :exception/shipment (ref-or-nil :shipment/id (:exception/shipment draft))
    :exception/freight-request (ref-or-nil :freight-request/id (:exception/freight-request draft))
    :exception/assignment (ref-or-nil :assignment/id (:exception/assignment draft))
    :exception/store (ref-or-nil :organization/id (or (:exception/store draft) store-id))}))

(defn- command-entity [command decision id]
  (clean-entity
   {:command/id id
    :command/actor [:user/id (:user-id (:actor command))]
    :command/key (:idempotency-key command)
    :command/name (:command/name command)
    :command/request-hash (:request-hash command)
    :command/http-status (long (or (:http-status command) 200))
    :command/response-edn (pr-str (:result decision))}))

(defn decision->tx-data
  "Appends outbox, audit, the optional exception draft, and the command row.
   A replay never reaches this function."
  [decision command]
  (let [now (:now command)
        new-id (or (:id-fn command) ids/new-id)
        actor (:actor command)
        store-id (:store-id (:result decision))]
    (vec
     (concat
      (keep change->tx (:changes decision))
      (map (fn [event] (outbox event now (new-id))) (:events decision))
      (map (fn [entry] (audit entry actor now (new-id))) (:audit decision))
      (when-let [draft (:exception decision)]
        (let [xid (new-id)]
          [(exception-entity draft now xid store-id)
           (outbox {:event/name :exception.opened
                    :event/aggregate-type :exception
                    :event/aggregate-id xid
                    :event/payload {:exception-id xid
                                    :kind (:exception/kind draft)
                                    :dedupe-key (:exception/dedupe-key draft)
                                    :shipment-id (:exception/shipment draft)
                                    :freight-request-id (:exception/freight-request draft)
                                    :severity (:exception/severity draft)}}
                   now
                   (new-id))]))
      (when (:idempotency-key command)
        [(command-entity command decision (new-id))])))))
