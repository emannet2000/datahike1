# YYC Platform 3 — Datahike Technical System Specification

**Product:** YYC Trucking Brokerage Platform
**Version:** TSS v1.2 (implementation contract)
**Backend:** Clojure
**Frontend:** ClojureScript, Reagent, three entry points
**Routing:** Reitit on the server and in each frontend
**Store of record:** Datahike (immutable, Datomic-style, schema-on-write)
**Style:** data in, data out. Pure domain. Effects only in infrastructure and thin handlers.

This file replaces the PostgreSQL schema, Redis requirement, and namespace layout in `docs/YYC-PLATFORM-3-TSS.md`. Product rules that this file restates are the ones to build. `OPEN:` items are still not implementation choices.

JSON status strings and Clojure keywords use the same spelling: `award-pending`, not `award_pending`.

---

## 0. Purity rules

| Layer | Namespace prefix | Pure | Allowed to |
| --- | --- | --- | --- |
| Domain | `yyc.domain.*` (`.cljc`) | yes | Read arguments. Return maps, vectors, keywords, numbers, strings |
| Application | `yyc.application.*` (`.clj`) | no | Build a command map (actor, `now`, idempotency) and call one infrastructure `transact` |
| Infrastructure | `yyc.infrastructure.*` (`.clj`) | no | Datahike, HTTP server, WebSocket, object storage, tx listener |
| Interface | `yyc.interface.api.*` handlers | no | Coerce HTTP to a command map. Call application. Map the result to a status code |
| Interface | `yyc.broker.*`, `yyc.store.*`, `yyc.driver.*` views | yes | Render a map. A view does not transact, route-authorize, or change a status |
| Interface | frontend `effects.cljs` | no | `fetch`, WebSocket, `r/atom` writes |

Domain code does not require `datahike.api`, `java.time` clock reads, or random uuid generation. Callers pass `:now`, ids, and an already-pulled view.

A pure function may return Datahike-shaped transaction data (`[:db/cas ...]`) because that value is data. This specification does not do that. Domain functions return a decision map. Infrastructure turns it into `tx-data`. That keeps `.cljc` tests free of Datahike.

```clojure
;; decision map. Every successful command returns this shape.
{:result  {:freight-request/status :award-pending}
 :changes [{:op :cas
            :lookup [:freight-request/id #uuid "…"]
            :attribute :freight-request/status
            :old :open
            :new :award-pending}]
 :events  [{:event/name :bid.accepted
            :event/aggregate-type :freight-request
            :event/aggregate-id #uuid "…"
            :event/payload {:bid-id #uuid "…" :amount-cents 185000}}]
 :audit   [{:audit/action :bid/accept
            :audit/entity-type :freight-request
            :audit/entity-id #uuid "…"}]}

;; failure map. No :changes.
{:error {:code :illegal-transition
         :from :draft
         :command :accept-bid}}
```

Error `:code` is one of `:validation`, `:unauthenticated`, `:forbidden`, `:not-found`, `:conflict`, `:illegal-transition`, `:eligibility-failed`, `:fee-rule-unconfigured`, `:idempotency-key-reused`.

Replay is not an error:

```clojure
{:replay {:http-status 200 :body {}}}
```

### Concurrency boundary

A pure function sees one snapshot. Two accepts computed from the same `:open` snapshot can both return `:ok`. That is expected. It is not the concurrency control.

The control sits inside the Datahike transactor:

1. The handler calls a registered transaction function.
2. That function pulls a fresh view from the `db` argument and calls the same pure function.
3. The transaction function either returns `tx-data` or throws `ex-info` with `{:yyc/error decision}`.
4. Every status change is also a `:db/cas` from the status the pure function read.
5. The transactor runs transactions one at a time, so the second accept sees `:award-pending` or loses the CAS.

Infrastructure wrapper:

```clojure
(defn run-decision! [conn tx-fn-ident command]
  (try
    (let [{:keys [db-after]} @(d/transact conn {:tx-data [[tx-fn-ident command]]})
          outcome (pull-outcome db-after command)]
      outcome)
    (catch clojure.lang.ExceptionInfo e
      (or (:yyc/error (ex-data e))
          (throw e)))))
```

`OPEN:` fee formula, bid and request lifetimes, cancellation fees, broker override of the store's bid, store dispute after verification, exception thresholds, `gps.stale-after`, retention, GST/HST, domestic-only versus cross-border, multi-membership product rule, vehicle keys other than `equipment-type`, truck-routing vendor. Behavior until those exist is in section 10.

---

## 1. Datahike schema and example entities

Schema-on-write. Install with one transaction of attribute maps. Value types used here are `:db.type/uuid`, `:keyword`, `:string`, `:long`, `:boolean`, `:instant`, `:double`, `:ref`, and `:tuple`.

Lookup refs use the unique `/id` attribute: `[:freight-request/id id]`.

Composite uniqueness uses `:db/tupleAttrs` plus `:db.unique/identity`. Datahike supports this. Membership, one bid per driver per request, idempotency, GPS point identity, and one payment per direction depend on it.

There is no partial unique index. These invariants are CAS plus cardinality-one refs, re-checked in the transaction function:

| Invariant | Mechanism |
| --- | --- |
| One accepted bid on a request | `:freight-request/accepted-bid` cardinality one. CAS status `:open` → `:award-pending` |
| One confirmed assignment on a request | `:freight-request/assignment` cardinality one. CAS `:award-pending` → `:awarded` |
| One assignment per bid | `:assignment/bid` unique identity |
| One shipment per assignment | `:shipment/assignment` unique identity |
| One current GPS pointer per shipment | `:shipment/current-location` cardinality one |
| One active broker organization | transaction function counts `:organization/type :broker` and `:organization/status :active` before insert |
| Idempotent command | unique tuple `:command/actor+key` |
| One live bid row per driver per request | unique tuple `:bid/request+driver` |

Statuses are keywords, not ref enums.

### 1.1 Attributes

`idx` means `:db/index true`. `one` / `many` is cardinality. Unique is blank, `identity`, or `value`.

| ident | type | card | unique | idx | Notes |
| --- | --- | --- | --- | --- | --- |
| `:organization/id` | uuid | one | identity | yes | |
| `:organization/type` | keyword | one | | yes | `:broker`, `:store`, `:carrier` |
| `:organization/legal-name` | string | one | | | |
| `:organization/status` | keyword | one | | yes | `:active`, `:suspended` |
| `:user/id` | uuid | one | identity | yes | |
| `:user/email` | string | one | identity | yes | normalized lowercase at the edge |
| `:user/password-hash` | string | one | | | |
| `:user/display-name` | string | one | | | |
| `:user/status` | keyword | one | | | `:active`, `:disabled` |
| `:membership/id` | uuid | one | identity | yes | |
| `:membership/user` | ref | one | | yes | |
| `:membership/organization` | ref | one | | yes | |
| `:membership/role` | keyword | one | | yes | see section 8 |
| `:membership/status` | keyword | one | | | `:active`, `:disabled` |
| `:membership/user+org+role` | tuple | one | identity | yes | tupleAttrs of the three refs/role |
| `:store-site/id` | uuid | one | identity | yes | |
| `:store-site/organization` | ref | one | | yes | must be a store org. Checked in tx fn |
| `:store-site/name` | string | one | | | |
| `:store-site/address` | string | one | | | |
| `:store-site/lat` | double | one | | | |
| `:store-site/lng` | double | one | | | |
| `:store-site/timezone` | string | one | | | IANA |
| `:driver/id` | uuid | one | identity | yes | |
| `:driver/user` | ref | one | identity | yes | one driver profile per user |
| `:driver/carrier` | ref | one | | yes | carrier organization |
| `:driver/status` | keyword | one | | yes | `:active`, `:suspended` |
| `:vehicle/id` | uuid | one | identity | yes | |
| `:vehicle/carrier` | ref | one | | yes | |
| `:vehicle/equipment-type` | keyword | one | | yes | |
| `:vehicle/plate` | string | one | | | |
| `:vehicle/status` | keyword | one | | | `:active`, `:out-of-service` |
| `:freight-request/id` | uuid | one | identity | yes | |
| `:freight-request/store` | ref | one | | yes | |
| `:freight-request/created-by` | ref | one | | | user |
| `:freight-request/status` | keyword | one | | yes | section 2 |
| `:freight-request/version` | long | one | | | CAS on every command |
| `:freight-request/cargo-description` | string | one | | | |
| `:freight-request/quantity` | string | one | | | positive decimal string |
| `:freight-request/quantity-unit` | string | one | | | |
| `:freight-request/weight-g` | long | one | | | grams. Edge converts kg |
| `:freight-request/equipment-type` | keyword | one | | yes | only interpreted vehicle key |
| `:freight-request/vehicle-requirements-edn` | string | one | | | extra keys stored, not interpreted |
| `:freight-request/instructions` | string | one | | | |
| `:freight-request/pickup-address` | string | one | | | snapshot |
| `:freight-request/pickup-lat` | double | one | | | |
| `:freight-request/pickup-lng` | double | one | | | |
| `:freight-request/pickup-timezone` | string | one | | | |
| `:freight-request/delivery-address` | string | one | | | snapshot |
| `:freight-request/delivery-lat` | double | one | | | |
| `:freight-request/delivery-lng` | double | one | | | |
| `:freight-request/delivery-timezone` | string | one | | | |
| `:freight-request/pickup-window-start` | instant | one | | | |
| `:freight-request/pickup-window-end` | instant | one | | | |
| `:freight-request/delivery-window-start` | instant | one | | | |
| `:freight-request/delivery-window-end` | instant | one | | | |
| `:freight-request/submitted-at` | instant | one | | | set while status stays `:draft` |
| `:freight-request/published-at` | instant | one | | | |
| `:freight-request/expires-at` | instant | one | | | nil skips expiry |
| `:freight-request/accepted-bid` | ref | one | | yes | |
| `:freight-request/assignment` | ref | one | | yes | |
| `:bid/id` | uuid | one | identity | yes | |
| `:bid/freight-request` | ref | one | | yes | |
| `:bid/driver` | ref | one | | yes | |
| `:bid/carrier` | ref | one | | yes | |
| `:bid/vehicle` | ref | one | | | |
| `:bid/request+driver` | tuple | one | identity | yes | |
| `:bid/amount-cents` | long | one | | | carrier pay. `> 0` |
| `:bid/currency` | keyword | one | | | `:CAD` only |
| `:bid/status` | keyword | one | | yes | |
| `:bid/revision` | long | one | | | starts at 1 |
| `:bid/expires-at` | instant | one | | | |
| `:assignment/id` | uuid | one | identity | yes | |
| `:assignment/freight-request` | ref | one | | yes | |
| `:assignment/bid` | ref | one | identity | yes | |
| `:assignment/store` | ref | one | | yes | |
| `:assignment/driver` | ref | one | | yes | |
| `:assignment/carrier` | ref | one | | yes | |
| `:assignment/vehicle` | ref | one | | | |
| `:assignment/shipment` | ref | one | | yes | |
| `:assignment/status` | keyword | one | | yes | `:confirmed`, `:cancelled`, `:failed` |
| `:assignment/carrier-amount-cents` | long | one | | | frozen |
| `:assignment/fee-cents` | long | one | | | frozen |
| `:assignment/store-amount-cents` | long | one | | | frozen sum |
| `:assignment/fee-rule-id` | keyword | one | | | |
| `:assignment/confirmed-by` | ref | one | | | |
| `:assignment/confirmed-at` | instant | one | | | |
| `:assignment/closed-at` | instant | one | | | |
| `:shipment/id` | uuid | one | identity | yes | |
| `:shipment/assignment` | ref | one | identity | yes | |
| `:shipment/freight-request` | ref | one | | yes | |
| `:shipment/store` | ref | one | | yes | |
| `:shipment/driver` | ref | one | | yes | |
| `:shipment/operational-status` | keyword | one | | yes | |
| `:shipment/closed-as` | keyword | one | | yes | `:cancelled` or absent |
| `:shipment/tracking-active` | boolean | one | | yes | |
| `:shipment/tracking-started-at` | instant | one | | | |
| `:shipment/tracking-stopped-at` | instant | one | | | |
| `:shipment/version` | long | one | | | |
| `:shipment/pod-document` | ref | one | | | |
| `:shipment/delivered-at` | instant | one | | | |
| `:shipment/verified-by` | ref | one | | | |
| `:shipment/verified-at` | instant | one | | | |
| `:shipment/current-location` | ref | one | | | |
| `:delivery-event/id` | uuid | one | identity | yes | |
| `:delivery-event/shipment` | ref | one | | yes | |
| `:delivery-event/type` | keyword | one | | | |
| `:delivery-event/actor` | ref | one | | | |
| `:delivery-event/occurred-at` | instant | one | | yes | |
| `:location-update/id` | uuid | one | identity | yes | append-only |
| `:location-update/shipment` | ref | one | | yes | |
| `:location-update/assignment` | ref | one | | | |
| `:location-update/driver` | ref | one | | yes | |
| `:location-update/driver+key` | tuple | one | identity | yes | driver id + client key |
| `:location-update/recorded-at` | instant | one | | yes | |
| `:location-update/received-at` | instant | one | | | |
| `:location-update/lat` | double | one | | | |
| `:location-update/lng` | double | one | | | |
| `:location-update/accuracy-m` | double | one | | | |
| `:location-update/speed-mps` | double | one | | | |
| `:location-update/heading-deg` | double | one | | | |
| `:document/id` | uuid | one | identity | yes | |
| `:document/owner` | ref | one | | yes | organization |
| `:document/type` | keyword | one | | yes | `:identity`, `:carrier-authority`, `:insurance`, `:vehicle-registration`, `:bill-of-lading`, `:proof-of-delivery`, `:other` |
| `:document/shipment` | ref | one | | yes | |
| `:document/driver` | ref | one | | | |
| `:document/vehicle` | ref | one | | | |
| `:document/storage-key` | string | one | | | |
| `:document/content-type` | string | one | | | |
| `:document/byte-size` | long | one | | | |
| `:document/expires-on` | instant | one | | yes | |
| `:document/uploaded-by` | ref | one | | | |
| `:payment/id` | uuid | one | identity | yes | |
| `:payment/assignment` | ref | one | | yes | |
| `:payment/shipment` | ref | one | | | |
| `:payment/direction` | keyword | one | | | `:store-charge`, `:carrier-payout` |
| `:payment/assignment+direction` | tuple | one | identity | yes | |
| `:payment/payee` | ref | one | | | |
| `:payment/payer` | ref | one | | | |
| `:payment/amount-cents` | long | one | | | |
| `:payment/tax-cents` | long | one | | | absent until GST/HST is decided |
| `:payment/status` | keyword | one | | yes | `:obligation`, `:pending`, `:posted`, `:failed`, `:void` |
| `:exception/id` | uuid | one | identity | yes | |
| `:exception/kind` | keyword | one | | yes | |
| `:exception/severity` | keyword | one | | | `:attention`, `:urgent` |
| `:exception/status` | keyword | one | | yes | `:open`, `:acknowledged`, `:resolved` |
| `:exception/shipment` | ref | one | | yes | |
| `:exception/freight-request` | ref | one | | yes | |
| `:exception/assignment` | ref | one | | | |
| `:exception/store` | ref | one | | yes | |
| `:exception/responsible-party` | keyword | one | | | `:broker`, `:broker-driver`, `:broker-store`, `:broker-carrier` |
| `:exception/description` | string | one | | | |
| `:exception/detected-at` | instant | one | | yes | |
| `:exception/acknowledged-at` | instant | one | | | |
| `:exception/acknowledged-by` | ref | one | | | |
| `:exception/resolved-at` | instant | one | | | |
| `:exception/resolved-by` | ref | one | | | |
| `:exception/resolution` | string | one | | | |
| `:exception/dedupe-key` | string | one | identity | yes | |
| `:exception-rule/kind` | keyword | one | identity | yes | |
| `:exception-rule/enabled` | boolean | one | | | default false |
| `:exception-rule/severity` | keyword | one | | | |
| `:exception-rule/threshold-ms` | long | one | | | nil means the detector stays dark |
| `:notification/id` | uuid | one | identity | yes | |
| `:notification/recipient` | ref | one | | yes | |
| `:notification/kind` | keyword | one | | | |
| `:notification/payload-edn` | string | one | | | |
| `:notification/source-event` | ref | one | | | |
| `:notification/read-at` | instant | one | | | |
| `:audit/id` | uuid | one | identity | yes | no delete API |
| `:audit/actor` | ref | one | | yes | |
| `:audit/membership` | ref | one | | | |
| `:audit/action` | keyword | one | | | |
| `:audit/entity-type` | keyword | one | | | |
| `:audit/entity-id` | uuid | one | | yes | |
| `:audit/at` | instant | one | | yes | |
| `:audit/data-edn` | string | one | | | |
| `:outbox/id` | uuid | one | identity | yes | |
| `:outbox/name` | keyword | one | | yes | |
| `:outbox/aggregate-type` | keyword | one | | | |
| `:outbox/aggregate-id` | uuid | one | | yes | |
| `:outbox/payload-edn` | string | one | | | printed by infrastructure from the pure event map |
| `:outbox/occurred-at` | instant | one | | yes | |
| `:outbox/published-at` | instant | one | | yes | absent until the dispatcher finishes |
| `:command/id` | uuid | one | identity | yes | |
| `:command/actor` | ref | one | | | |
| `:command/key` | string | one | | | |
| `:command/actor+key` | tuple | one | identity | yes | |
| `:command/name` | keyword | one | | | |
| `:command/request-hash` | string | one | | | |
| `:command/http-status` | long | one | | | |
| `:command/response-edn` | string | one | | | |
| `:fee-rule/id` | keyword | one | identity | yes | |
| `:fee-rule/params-edn` | string | one | | | formula behind it is `OPEN:` |
| `:setting/id` | keyword | one | identity | yes | `:gps.stale-after-ms` |

`:db/noHistory true` is not used. Audit, prices, and GPS points must remain in history. Current-location is a normal ref; the trail is the append-only `:location-update` entities, not the history of one attribute.

Tuple attribute install sketch:

```clojure
{:db/ident :bid/request+driver
 :db/valueType :db.type/tuple
 :db/tupleAttrs [:bid/freight-request :bid/driver]
 :db/cardinality :db.cardinality/one
 :db/unique :db.unique/identity}
```

The same pattern is used for `:membership/user+org+role`, `:command/actor+key`, `:location-update/driver+key`, and `:payment/assignment+direction`.

### 1.2 Example entity maps

These are the maps a pull or a test builds. Refs are written as lookup refs. A pull returns entity ids; the test helper normalizes them to these maps before calling domain functions. Domain functions never receive a Datahike `db`.

```clojure
{:organization/id #uuid "00000000-0000-4000-8000-000000000001"
 :organization/type :broker
 :organization/legal-name "YYC"
 :organization/status :active}

{:user/id #uuid "00000000-0000-4000-8000-0000000000aa"
 :user/email "flor@yyc.example"
 :user/display-name "Flor"
 :user/status :active}

{:membership/id #uuid "00000000-0000-4000-8000-0000000000ab"
 :membership/user [:user/id #uuid "00000000-0000-4000-8000-0000000000aa"]
 :membership/organization [:organization/id #uuid "00000000-0000-4000-8000-000000000001"]
 :membership/role :broker_dispatcher
 :membership/status :active}

{:freight-request/id #uuid "00000000-0000-4000-8000-000000000010"
 :freight-request/store [:organization/id #uuid "00000000-0000-4000-8000-000000000002"]
 :freight-request/status :open
 :freight-request/version 2
 :freight-request/cargo-description "Produce"
 :freight-request/quantity "12"
 :freight-request/quantity-unit "pallet"
 :freight-request/weight-g 4800000
 :freight-request/equipment-type :reefer
 :freight-request/pickup-window-end #inst "2026-12-15T17:00:00.000-00:00"
 :freight-request/delivery-window-end #inst "2026-12-15T22:00:00.000-00:00"
 :freight-request/submitted-at #inst "2026-12-15T14:00:00.000-00:00"
 :freight-request/published-at #inst "2026-12-15T14:05:00.000-00:00"
 :freight-request/accepted-bid nil}

{:bid/id #uuid "00000000-0000-4000-8000-000000000020"
 :bid/freight-request [:freight-request/id #uuid "00000000-0000-4000-8000-000000000010"]
 :bid/driver [:driver/id #uuid "00000000-0000-4000-8000-000000000030"]
 :bid/carrier [:organization/id #uuid "00000000-0000-4000-8000-000000000003"]
 :bid/vehicle [:vehicle/id #uuid "00000000-0000-4000-8000-000000000031"]
 :bid/amount-cents 185000
 :bid/currency :CAD
 :bid/status :submitted
 :bid/revision 1}

{:shipment/id #uuid "00000000-0000-4000-8000-000000000040"
 :shipment/operational-status :awaiting-pickup
 :shipment/closed-as nil
 :shipment/tracking-active false
 :shipment/version 0
 :shipment/driver [:driver/id #uuid "00000000-0000-4000-8000-000000000030"]
 :shipment/store [:organization/id #uuid "00000000-0000-4000-8000-000000000002"]}
```

v1 shape is one pickup, one delivery, one driver, one power unit. An owner-operator is a carrier organization with one driver. The token carries one `membership-id`. The schema allows several memberships per user. `OPEN:` whether the product enables that. Clients switch membership by obtaining a new token.

---

## 2. Pure domain functions

State tables are data. One interpreter runs them. Guards that need actor, eligibility, fee, or time are separate pure functions. The command functions call the interpreter, then the guards.

```clojure
(ns yyc.domain.transition)

(defn move [table from command]
  (if-let [to (get table [from command])]
    {:to to}
    {:error {:code :illegal-transition :from from :command command}}))
```

### 2.1 Tables

```clojure
(ns yyc.domain.freight.transitions)

(def table
  {[:draft :publish]         :open
   [:open :accept-bid]       :award-pending
   [:award-pending :confirm] :awarded
   [:award-pending :refuse]  :open
   [:awarded :reopen]        :open
   [:draft :cancel]          :cancelled
   [:open :cancel]           :cancelled
   [:award-pending :cancel]  :cancelled
   [:open :expire]           :expired
   [:award-pending :expire]  :expired})

(def live-bid-status? #{:submitted :updated})
```

```clojure
(ns yyc.domain.bidding.transitions)

(def table
  {[:submitted :revise]   :updated
   [:updated :revise]     :updated
   [:submitted :withdraw] :withdrawn
   [:updated :withdraw]   :withdrawn
   [:submitted :accept]   :accepted
   [:updated :accept]     :accepted
   [:submitted :reject]   :rejected
   [:updated :reject]     :rejected
   [:submitted :expire]   :expired
   [:updated :expire]     :expired
   [:rejected :rebid]     :submitted
   [:expired :rebid]      :submitted})

(defn release-to [bid]
  (if (= 1 (:bid/revision bid)) :submitted :updated))
```

Withdrawn bids have no `:rebid` edge in v1.

```clojure
(ns yyc.domain.dispatch.transitions)

(def table
  {[:confirmed :cancel] :cancelled
   [:confirmed :fail]   :failed})
```

An assignment entity does not exist before a successful confirm.

```clojure
(ns yyc.domain.shipment.transitions)

(def progress
  {[:awaiting-pickup :arrive-pickup]  :at-pickup
   [:at-pickup :confirm-pickup]       :picked-up
   [:picked-up :start-transit]        :in-transit
   [:in-transit :arrive-delivery]     :at-delivery
   [:at-delivery :submit-pod]         :delivered
   [:delivered :verify]               :completed})

(def tracking-off-statuses #{:delivered :completed})

(defn progress-to [shipment command]
  (cond
    (some? (:shipment/closed-as shipment))
    {:error {:code :illegal-transition
             :from (:shipment/operational-status shipment)
             :command command}}
    :else
    (yyc.domain.transition/move progress
                                (:shipment/operational-status shipment)
                                command)))
```

Tracking is orthogonal. It does not change `:shipment/operational-status`.

```clojure
(defn tracking-to [shipment command]
  (cond
    (or (some? (:shipment/closed-as shipment))
        (tracking-off-statuses (:shipment/operational-status shipment)))
    {:error {:code :illegal-transition
             :from (:shipment/operational-status shipment)
             :command command}}
    (= command :start-tracking) {:tracking-active true}
    (= command :stop-tracking)  {:tracking-active false}
    :else {:error {:code :illegal-transition
                   :from (:shipment/operational-status shipment)
                   :command command}}))
```

Entering `:delivered`, `:completed`, or `:closed-as :cancelled` forces `tracking-active` false in that command's `:changes`.

### 2.2 Shared view and idempotency

```clojure
(ns yyc.domain.command)

(defn idempotency [existing-command request-hash]
  (cond
    (nil? existing-command) :proceed
    (= (:command/request-hash existing-command) request-hash) :replay
    :else :reused))
```

Every `decide-*` function starts with `idempotency`. `:replay` returns `{:replay {:body (:command/response existing-command)}}`. `:reused` returns `{:error {:code :idempotency-key-reused}}`.

Actor map, built at the HTTP edge:

```clojure
{:user-id #uuid "…"
 :membership-id #uuid "…"
 :organization-id #uuid "…"
 :organization-type :store
 :role :store_owner
 :driver-id nil}
```

### 2.3 Eligibility

```clojure
(ns yyc.domain.bidding.eligibility)

(def required-document-types
  #{:identity :carrier-authority :insurance :vehicle-registration})

(defn unexpired? [doc now-ms]
  (or (nil? (:document/expires-on doc))
      (<= now-ms (:document/expires-on doc))))

(defn eligible?
  "Every instant in the view is epoch millis. Pull converts Datahike instants."
  [{:keys [driver carrier vehicle request documents now active-assignment?]}]
  (boolean
   (and (= :active (:driver/status driver))
        (= :active (:organization/status carrier))
        (= :carrier (:organization/type carrier))
        (= :active (:vehicle/status vehicle))
        (= (:driver/carrier driver) (:vehicle/carrier vehicle))
        (= (:freight-request/equipment-type request)
           (:vehicle/equipment-type vehicle))
        (every? (fn [doc-type]
                  (some #(and (= doc-type (:document/type %))
                              (unexpired? % now))
                        documents))
                required-document-types)
        (not active-assignment?))))
```

`active-assignment?` is true when that driver has an assignment in `:confirmed` whose shipment has no `:shipment/closed-as` and whose operational status is not `:completed`. The query side computes the flag. The predicate only reads it.

An expired document fails eligibility for a new bid. It does not cancel a confirmed assignment. When the detector is enabled it opens `:document-expired`.

Domain views use epoch millis for every instant so the same `.cljc` runs under Clojure and ClojureScript. Infrastructure converts Datahike `#inst` values at the pull boundary.

### 2.4 Fee

```clojure
(ns yyc.domain.dispatch.fee)

(defn compute
  "OPEN formula. A missing rule is a data result, not a default percent."
  [rule carrier-amount-cents]
  (cond
    (nil? rule)
    {:error {:code :fee-rule-unconfigured}}

    (not (pos? carrier-amount-cents))
    {:error {:code :validation}}

    :else
    ;; The only legal configured shape until a formula is specified:
    ;; {:fee-rule/id :flat :flat-cents <long >= 0>}
    (if (and (= :flat (:fee-rule/id rule))
             (nat-int? (:flat-cents rule)))
      {:fee-cents (:flat-cents rule)
       :fee-rule-id :flat
       :store-amount-cents (+ carrier-amount-cents (:flat-cents rule))}
      {:error {:code :fee-rule-unconfigured}})))
```

`:flat` is the only interpreter this specification defines, and only when a rule entity with that id and a `flat-cents` value has been installed on purpose. No seed installs it. Confirm without that entity returns `:fee-rule-unconfigured` and writes nothing. A percent rule is `OPEN:` and must not be guessed in `compute`.

### 2.5 Bid acceptance

Accept is a store command. It does not create an assignment or a shipment. It does not reject the other bids. While the request is `:award-pending`, submit, revise, and withdraw return `:illegal-transition`.

```clojure
(ns yyc.domain.bidding.decide
  (:require [yyc.domain.transition :as transition]
            [yyc.domain.freight.transitions :as freight]
            [yyc.domain.bidding.transitions :as bid-tx]
            [yyc.domain.bidding.eligibility :as eligibility]
            [yyc.domain.command :as command]
            [yyc.domain.authz :as authz]))

(defn accept-bid
  "Pure.
   view keys: :request :bid :actor :now :active-assignment? :documents
              :driver :carrier :vehicle :existing-command :request-hash"
  [view]
  (let [request (:request view)
        bid (:bid view)]
    (condp = (command/idempotency (:existing-command view) (:request-hash view))
      :replay {:replay {:body {:freight-request/id (:freight-request/id request)
                               :freight-request/status :award-pending}}}
      :reused {:error {:code :idempotency-key-reused}}
      :proceed
      (cond
        (not (authz/permitted? (:actor view) :bid/accept))
        {:error {:code :forbidden}}

        (not (authz/same-store? (:actor view) request))
        {:error {:code :not-found}}

        (not= (:freight-request/id request)
              (:bid/freight-request bid))
        {:error {:code :not-found}}

        :else
        (let [request-move (transition/move freight/table
                                            (:freight-request/status request)
                                            :accept-bid)
              bid-move (transition/move bid-tx/table (:bid/status bid) :accept)]
          (cond
            (:error request-move) request-move
            (:error bid-move) bid-move
            (not (eligibility/eligible? view))
            {:error {:code :eligibility-failed}}
            (some? (:freight-request/accepted-bid request))
            {:error {:code :conflict}}
            :else
            {:result {:freight-request/status :award-pending
                      :freight-request/accepted-bid (:bid/id bid)
                      :bid/status :accepted}
             :changes
             [{:op :cas
               :lookup [:freight-request/id (:freight-request/id request)]
               :attribute :freight-request/status
               :old :open
               :new :award-pending}
              {:op :cas
               :lookup [:freight-request/id (:freight-request/id request)]
               :attribute :freight-request/version
               :old (:freight-request/version request)
               :new (inc (:freight-request/version request))}
              {:op :add
               :lookup [:freight-request/id (:freight-request/id request)]
               :attribute :freight-request/accepted-bid
               :value [:bid/id (:bid/id bid)]}
              {:op :cas
               :lookup [:bid/id (:bid/id bid)]
               :attribute :bid/status
               :old (:bid/status bid)
               :new :accepted}]
             :events [{:event/name :bid.accepted
                       :event/aggregate-type :freight-request
                       :event/aggregate-id (:freight-request/id request)
                       :event/payload {:bid-id (:bid/id bid)
                                       :amount-cents (:bid/amount-cents bid)
                                       :driver-id (:bid/driver bid)}}]
             :audit [{:audit/action :bid/accept
                      :audit/entity-type :freight-request
                      :audit/entity-id (:freight-request/id request)}]}))))))
```

`same-store?` compares `:organization-id` on the actor to `:freight-request/store` on the request. A mismatch is `:not-found`, including a well-formed id from another store.

### 2.6 Assignment confirmation

Confirm is a broker command. The bid id in the command must already be `:freight-request/accepted-bid`. v1 has no substitute-bid command.

```clojure
(ns yyc.domain.dispatch.decide
  (:require [yyc.domain.transition :as transition]
            [yyc.domain.freight.transitions :as freight]
            [yyc.domain.dispatch.fee :as fee]
            [yyc.domain.bidding.eligibility :as eligibility]
            [yyc.domain.authz :as authz]
            [yyc.domain.command :as command]))

(defn confirm-assignment
  "Pure.
   view adds :other-live-bids, :fee-rule, :assignment-id, :shipment-id.
   Ids are supplied by the application so the domain stays free of uuid generation."
  [view]
  (let [request (:request view)
        bid (:bid view)]
    (condp = (command/idempotency (:existing-command view) (:request-hash view))
      :replay {:replay {:body (:command/response (:existing-command view))}}
      :reused {:error {:code :idempotency-key-reused}}
      :proceed
      (cond
        (not (authz/permitted? (:actor view) :assignment/confirm))
        {:error {:code :forbidden}}

        (not= (:freight-request/accepted-bid request) (:bid/id bid))
        {:error {:code :illegal-transition :from (:freight-request/status request)
                 :command :confirm}}

        (:error (transition/move freight/table (:freight-request/status request) :confirm))
        (transition/move freight/table (:freight-request/status request) :confirm)

        (not= :accepted (:bid/status bid))
        {:error {:code :illegal-transition :from (:bid/status bid) :command :confirm}}

        (not (eligibility/eligible? view))
        {:result {:freight-request/status :award-pending}
         :changes []
         :events [{:event/name :assignment.eligibility-failed
                   :event/aggregate-type :freight-request
                   :event/aggregate-id (:freight-request/id request)
                   :event/payload {:bid-id (:bid/id bid)}}]
         :audit [{:audit/action :assignment/eligibility-failed
                  :audit/entity-type :freight-request
                  :audit/entity-id (:freight-request/id request)}]
         :exception {:exception/kind :assignment-eligibility-failed
                     :exception/severity :urgent
                     :exception/responsible-party :broker
                     :exception/dedupe-key (str "eligibility:"
                                                (:freight-request/id request)
                                                ":" (:bid/id bid))}}

        :else
        (let [priced (fee/compute (:fee-rule view) (:bid/amount-cents bid))]
          (if (:error priced)
            priced
            {:result {:freight-request/status :awarded
                      :assignment/status :confirmed
                      :shipment/operational-status :awaiting-pickup
                      :shipment/tracking-active false
                      :assignment/carrier-amount-cents (:bid/amount-cents bid)
                      :assignment/fee-cents (:fee-cents priced)
                      :assignment/store-amount-cents (:store-amount-cents priced)
                      :assignment/fee-rule-id (:fee-rule-id priced)}
             :changes
             (into
              [{:op :cas
                :lookup [:freight-request/id (:freight-request/id request)]
                :attribute :freight-request/status
                :old :award-pending
                :new :awarded}
               {:op :cas
                :lookup [:freight-request/id (:freight-request/id request)]
                :attribute :freight-request/version
                :old (:freight-request/version request)
                :new (inc (:freight-request/version request))}
               {:op :entity
                :map {:assignment/id (:assignment-id view)
                      :assignment/freight-request [:freight-request/id (:freight-request/id request)]
                      :assignment/bid [:bid/id (:bid/id bid)]
                      :assignment/store (:freight-request/store request)
                      :assignment/driver (:bid/driver bid)
                      :assignment/carrier (:bid/carrier bid)
                      :assignment/vehicle (:bid/vehicle bid)
                      :assignment/status :confirmed
                      :assignment/carrier-amount-cents (:bid/amount-cents bid)
                      :assignment/fee-cents (:fee-cents priced)
                      :assignment/store-amount-cents (:store-amount-cents priced)
                      :assignment/fee-rule-id (:fee-rule-id priced)
                      :assignment/confirmed-by [:user/id (:user-id (:actor view))]
                      :assignment/confirmed-at (:now view)
                      :assignment/shipment [:shipment/id (:shipment-id view)]}}
               {:op :entity
                :map {:shipment/id (:shipment-id view)
                      :shipment/assignment [:assignment/id (:assignment-id view)]
                      :shipment/freight-request [:freight-request/id (:freight-request/id request)]
                      :shipment/store (:freight-request/store request)
                      :shipment/driver (:bid/driver bid)
                      :shipment/operational-status :awaiting-pickup
                      :shipment/tracking-active false
                      :shipment/version 0}}
               {:op :add
                :lookup [:freight-request/id (:freight-request/id request)]
                :attribute :freight-request/assignment
                :value [:assignment/id (:assignment-id view)]}]
              (map (fn [other]
                     {:op :cas
                      :lookup [:bid/id (:bid/id other)]
                      :attribute :bid/status
                      :old (:bid/status other)
                      :new :rejected})
                   (:other-live-bids view)))
             :events
             [{:event/name :assignment.confirmed
               :event/aggregate-type :assignment
               :event/aggregate-id (:assignment-id view)
               :event/payload {:shipment-id (:shipment-id view)
                               :freight-request-id (:freight-request/id request)
                               :carrier-amount-cents (:bid/amount-cents bid)
                               :fee-cents (:fee-cents priced)
                               :store-amount-cents (:store-amount-cents priced)
                               :currency :CAD
                               :fee-rule-id (:fee-rule-id priced)}}
              {:event/name :shipment.created
               :event/aggregate-type :shipment
               :event/aggregate-id (:shipment-id view)
               :event/payload {:operational-status :awaiting-pickup}}]
             :audit [{:audit/action :assignment/confirm
                      :audit/entity-type :assignment
                      :audit/entity-id (:assignment-id view)}]}))))))
```

Eligibility failure still commits: exception event, no assignment entity, request stays `:award-pending`. The transaction function must use a branch that does not CAS the status away from `:award-pending`. Fee failure returns before any `:changes` and the transaction function throws, so nothing is written.

Refuse CAS-es `:award-pending` → `:open`, retracts `:freight-request/accepted-bid`, and sets that bid's status with CAS to `(release-to bid)`.

Reopen is legal only from `:awarded` when the assignment status is `:cancelled` or `:failed` and the shipment is not `:completed`. It CAS-es the request to `:open` and retracts `:freight-request/accepted-bid`. The old assignment row stays.

Cancel of a request is legal from `:draft`, `:open`, and `:award-pending` for a store owner of that store, and for a broker. An awarded request is closed only through assignment `:cancel` or `:fail`.

| Assignment command | Actor | Shipment guard |
| --- | --- | --- |
| `:cancel` | broker, or the assigned driver | `:awaiting-pickup` or `:at-pickup`, and no `:shipment/closed-as` |
| `:fail` | broker | status before `:delivered`, and no `:shipment/closed-as` |

Those commands set assignment status, set `:shipment/closed-as` to `:cancelled`, force tracking off, leave `:shipment/operational-status` at its last value, and emit `:assignment.cancelled` or `:assignment.failed`. Driver cancel and broker `:fail` also emit exception kind `:assignment-needs-replacement`. They do not reopen the freight request.

Snapshot attributes on the assignment are never the target of a later `:op`.

### 2.7 Shipment commands

```clojure
(ns yyc.domain.shipment.decide
  (:require [yyc.domain.shipment.transitions :as shipment]
            [yyc.domain.authz :as authz]))

(defn advance
  "command is a progress keyword or :start-tracking / :stop-tracking.
   view keys: :shipment :actor :now :pod-document :existing-command :request-hash"
  [view command]
  (let [shipment (:shipment view)]
    (cond
      (not (authz/assigned-driver? (:actor view) shipment))
      (if (= :driver (:role (:actor view)))
        {:error {:code :forbidden}}
        {:error {:code :not-found}})

      (#{:start-tracking :stop-tracking} command)
      (let [moved (shipment/tracking-to shipment command)]
        (if (:error moved)
          moved
          {:result moved
           :changes [{:op :cas
                      :lookup [:shipment/id (:shipment/id shipment)]
                      :attribute :shipment/tracking-active
                      :old (:shipment/tracking-active shipment)
                      :new (:tracking-active moved)}
                     {:op :cas
                      :lookup [:shipment/id (:shipment/id shipment)]
                      :attribute :shipment/version
                      :old (:shipment/version shipment)
                      :new (inc (:shipment/version shipment))}]
           :events [{:event/name (if (= command :start-tracking)
                                   :shipment.tracking-started
                                   :shipment.tracking-stopped)
                     :event/aggregate-type :shipment
                     :event/aggregate-id (:shipment/id shipment)
                     :event/payload {:cause :driver}}]}))

      :else
      (let [moved (shipment/progress-to shipment command)]
        (cond
          (:error moved) moved
          (and (= command :submit-pod)
               (not= :proof-of-delivery (:document/type (:pod-document view))))
          {:error {:code :validation}}
          :else
          {:result {:shipment/operational-status (:to moved)}
           :changes [{:op :cas
                      :lookup [:shipment/id (:shipment/id shipment)]
                      :attribute :shipment/operational-status
                      :old (:shipment/operational-status shipment)
                      :new (:to moved)}
                     {:op :cas
                      :lookup [:shipment/id (:shipment/id shipment)]
                      :attribute :shipment/version
                      :old (:shipment/version shipment)
                      :new (inc (:shipment/version shipment))}]
           :events [{:event/name (shipment-event command)
                     :event/aggregate-type :shipment
                     :event/aggregate-id (:shipment/id shipment)
                     :event/payload {}}]})))))
```

`verify` is not in `advance`. It is `yyc.domain.shipment.decide/verify`, permitted only for `:assignment/confirm` roles (broker dispatcher and broker admin). It CAS-es `:delivered` → `:completed`, sets `:shipment/verified-by` and `:shipment/verified-at`, and emits `:shipment.completed` with the assignment's frozen cents. It does not create payment entities. The payment consumer does that from the event.

A store role has no progress, tracking, or verify command.

`shipment-event` is a data map:

```clojure
(def command->event
  {:arrive-pickup   :shipment.arrived-pickup
   :confirm-pickup  :shipment.picked-up
   :start-transit   :shipment.transit-started
   :arrive-delivery :shipment.arrived-delivery
   :submit-pod      :shipment.delivered
   :verify          :shipment.completed})
```

### 2.8 Exception detection

Detectors are data. An interpreter is the only function. A detector with `:enabled false` or a nil `:threshold-ms` (when `:needs-threshold true`) returns nothing.

```clojure
(ns yyc.domain.exception.rules)

(def detectors
  [{:kind :pickup-delay
    :severity :urgent
    :responsible-party :broker-driver
    :needs-threshold true
    :dedupe [:pickup-delay :shipment/id]
    :when {:type :window-exceeded
           :window :freight-request/pickup-window-end
           :statuses #{:awaiting-pickup :at-pickup}}}
   {:kind :delivery-delay
    :severity :urgent
    :responsible-party :broker-driver
    :needs-threshold true
    :dedupe [:delivery-delay :shipment/id]
    :when {:type :window-exceeded
           :window :freight-request/delivery-window-end
           :before-status :delivered}}
   {:kind :unexpected-stop
    :severity :urgent
    :responsible-party :broker
    :needs-threshold true
    :dedupe [:unexpected-stop :shipment/id :location/recorded-at]
    :when {:type :fix-older-than
           :requires-tracking true
           :statuses #{:awaiting-pickup :at-pickup :picked-up :in-transit}}}
   {:kind :missing-pod
    :severity :attention
    :responsible-party :broker-driver
    :needs-threshold true
    :dedupe [:missing-pod :shipment/id]
    :when {:type :status-held
           :status :at-delivery
           :since :delivery-event/arrived-delivery}}
   {:kind :tracking-paused
    :severity :attention
    :responsible-party :broker
    :needs-threshold false
    :dedupe [:tracking-paused :event/id]
    :when {:type :event-is
           :event :shipment.tracking-stopped
           :cause :driver}}
   {:kind :assignment-needs-replacement
    :severity :urgent
    :responsible-party :broker
    :needs-threshold false
    :dedupe [:replacement :assignment/id]
    :when {:type :event-in
           :events #{:assignment.cancelled :assignment.failed}}}
   {:kind :assignment-eligibility-failed
    :severity :urgent
    :responsible-party :broker
    :needs-threshold false
    :dedupe [:eligibility :freight-request/id :bid/id]
    :when {:type :event-is :event :assignment.eligibility-failed}}
   {:kind :payment-overdue
    :severity :attention
    :responsible-party :broker-store
    :needs-threshold true
    :dedupe [:payment-overdue :payment/id]
    :when {:type :payment-unposted}}
   {:kind :document-expired
    :severity :attention
    :responsible-party :broker-carrier
    :needs-threshold false
    :dedupe [:document-expired :document/id]
    :when {:type :document-expired}}
   {:kind :reported-problem
    :severity :attention
    :responsible-party :broker
    :needs-threshold false
    :dedupe [:reported :shipment/id :event/id]
    :when {:type :event-is :event :problem.reported}}])

(defn interpret
  "Returns an exception draft or nil. `ctx` holds :now, :shipment, :request,
   :latest-fix, :event, :rule, :payment, :document."
  [{:keys [when needs-threshold] :as detector} ctx]
  (let [rule (:rule ctx)]
    (when (and (:exception-rule/enabled rule)
               (or (not needs-threshold)
                   (some? (:exception-rule/threshold-ms rule)))
               (clause-matches? when ctx rule))
      {:exception/kind (:kind detector)
       :exception/severity (:severity detector)
       :exception/status :open
       :exception/responsible-party (:responsible-party detector)
       :exception/dedupe-key (dedupe-string (:dedupe detector) ctx)
       :exception/detected-at (:now ctx)
       :exception/shipment (get-in ctx [:shipment :shipment/id])
       :exception/freight-request (get-in ctx [:request :freight-request/id])})))
```

`clause-matches?` is a `case` on `:type`. `:window-exceeded` is `now > window + threshold-ms` and the operational status is in the set and `:shipment/closed-as` is nil. `:fix-older-than` uses the latest accepted fix. A rejected GPS point does not move that timestamp. `:payment-unposted` stays dark until phase 3 enables the rule. Speed-below-threshold is `OPEN:`. Until a number exists, `:unexpected-stop` uses fix age only.

The engine (infrastructure) runs `interpret` and asserts an exception only if `:exception/dedupe-key` is not already `:open` or `:acknowledged`. The unique identity on that attribute is the backstop. Resolving an exception does not change shipment status.

Broker attention is a pure projection over already loaded maps:

```clojure
(ns yyc.domain.attention)

(defn items [{:keys [exceptions requests shipments]}]
  (vec
   (concat
    (map exception-item (remove #(= :resolved (:exception/status %)) exceptions))
    (map award-item (filter #(= :award-pending (:freight-request/status %)) requests))
    (map pod-item (filter #(= :delivered (:shipment/operational-status %)) shipments)))))
```

`:award-pending` and POD waiting for verification are attention items. They are not exception kinds.

---

## 3. Where effects live

| Work | Function | Kind |
| --- | --- | --- |
| Decide accept, confirm, advance, verify, detect | `yyc.domain.*` | pure |
| Turn a decision into `[:db/cas]` / maps, print event EDN, add outbox and audit entities | `yyc.infrastructure.datahike.decision/decision->tx-data` | pure transform of the decision, lives in infrastructure because it knows Datahike forms |
| Pull a view from `db` | `yyc.infrastructure.datahike.pull` | effect-adjacent, no business branches |
| Registered tx fn `:yyc.tx/accept-bid` and siblings | `yyc.infrastructure.datahike.tx-fns` | called by Datahike. Body is pull + pure decide + `decision->tx-data`, or throw |
| `transact` | `yyc.infrastructure.datahike.transact/run-decision!` | effect |
| Outbox listen and HTTP/WebSocket publish | `yyc.infrastructure.outbox.dispatcher` | effect |
| Object storage PUT/GET | `yyc.infrastructure.storage` | effect |
| Sign a document URL after `authz/visible?` | application, then storage | effect |
| Reagent `fetch` | `yyc.broker.effects`, `yyc.store.effects`, `yyc.driver.effects` | effect |
| Render attention, map, forms | `*.views` | pure |

`decision->tx-data` appends, for every decision that is not `:replay` and not `:error`:

- one `:outbox` entity per event, `:outbox/payload-edn` is `(pr-str payload-with-name)`
- one `:audit` entity per audit map
- one `:command` entity when the command carries an idempotency key
- the exception draft when present

`:replay` short-circuits inside the tx fn by throwing `{:yyc/replay stored}` before new asserts, or by returning the stored body without new domain CAS. The implementation must not append a second outbox row on replay.

Transaction function registration uses Datahike `:db/fn`. The function closes over nothing except namespace vars. It receives `[db command]`.

```clojure
(defn accept-bid-tx [db command]
  (let [view (pull/accept-view db command)
        decision (decide/accept-bid view)]
    (cond
      (:replay decision) (throw (ex-info "replay" {:yyc/replay (:replay decision)}))
      (:error decision) (throw (ex-info "rejected" {:yyc/error decision}))
      :else (decision-tx/decision->tx-data decision command))))
```

Application namespace is one function per command:

```clojure
(ns yyc.application.bidding)

(defn accept-bid! [{:keys [conn]} command]
  (tx/run-decision! conn :yyc.tx/accept-bid command))
```

No `if status` in application or in Reitit handlers.

Clock and new ids:

```clojure
(defn accept-bid-handler [deps req]
  (let [command (-> (coerce/accept-bid req)
                    (assoc :now ((:now deps))
                           :actor (auth/actor req)))]
    (http/from-decision (app/accept-bid! deps command))))
```

`confirm-assignment!` asks the id generator in the application layer for `:assignment-id` and `:shipment-id` before `transact`, and puts them on the command. The tx fn uses those ids. A replay returns the stored body and does not mint a second assignment. The tx fn checks idempotency before it trusts the new ids.

GPS ingest is the volume exception. The pure authorizer and freshness functions still live in `yyc.domain.gps`. The effect writes `:location-update` entities and updates `:shipment/current-location` in one transaction. It does not write an outbox row per point. After commit, the tx listener pushes a WebSocket frame. If the process dies after commit and before the frame, the next GET reads Datahike. A listener plus a startup sweep of outbox rows with no `:outbox/published-at` is the dispatcher. `d/listen` is that startup hook.

v1 runs one API process. Fanout is in-process from the tx report to local WebSocket sessions. A second API node needs an infrastructure pub/sub adapter. That adapter is not a source of truth and is not part of v1.

File bytes never enter Datahike. The document entity stores `:document/storage-key` only.

---

## 4. Reitit routes

Backend ring handler: `yyc.interface.api.routes/handler`. Middleware order: exception-to-error-body, authenticate JWT to an actor, then the route. Coercion is the edge. Routes do not import `yyc.domain.freight.transitions`.

Base: `/api/v1`.

| Method and path | Name | Application fn | Who |
| --- | --- | --- | --- |
| `POST /freight-requests` | `:freight/create` | `yyc.application.freight/create!` | store owner, store staff |
| `PATCH /freight-requests/{id}` | `:freight/update` | `update!` | store, draft only |
| `POST /freight-requests/{id}/submission` | `:freight/submit` | `submit!` | store. Sets submitted-at. Status stays `:draft` |
| `POST /freight-requests/{id}/publication` | `:freight/publish` | `publish!` | broker |
| `POST /freight-requests/{id}/cancellation` | `:freight/cancel` | `cancel!` | store owner or broker |
| `GET /freight-requests/{id}` | `:freight/get` | `get-one` | scoped |
| `GET /freight-requests` | `:freight/list` | `list` | store: own. broker: all |
| `GET /loads` | `:loads/list` | `yyc.application.bidding/loads` | eligible driver. No other drivers' prices |
| `POST /freight-requests/{id}/bids` | `:bids/create` | `submit-bid!` | driver |
| `PATCH /bids/{id}` | `:bids/revise` | `revise-bid!` | owning driver |
| `POST /bids/{id}/withdrawal` | `:bids/withdraw` | `withdraw-bid!` | owning driver |
| `POST /bids/{id}/rebid` | `:bids/rebid` | `rebid!` | owning driver, request `:open` |
| `GET /bids/{id}` | `:bids/get` | `get-bid` | owning driver, that store, broker |
| `GET /freight-requests/{id}/bids` | `:bids/list` | `list-bids` | that store, broker. Driver: not-found |
| `POST /freight-requests/{id}/bid-acceptance` | `:bids/accept` | `accept-bid!` | store owner |
| `POST /freight-requests/{id}/assignment-confirmation` | `:assignments/confirm` | `confirm-assignment!` | broker |
| `POST /freight-requests/{id}/assignment-refusal` | `:assignments/refuse` | `refuse-assignment!` | broker |
| `POST /freight-requests/{id}/reopening` | `:assignments/reopen` | `reopen!` | broker |
| `GET /assignments/{id}` | `:assignments/get` | `get-assignment` | broker, store, carrier, assigned driver |
| `POST /assignments/{id}/cancellation` | `:assignments/cancel` | `cancel-assignment!` | broker or assigned driver |
| `POST /assignments/{id}/failure` | `:assignments/fail` | `fail-assignment!` | broker |
| `GET /shipments` | `:shipments/list` | `list-shipments` | scoped |
| `GET /shipments/{id}` | `:shipments/get` | `get-shipment` | scoped |
| `POST /shipments/{id}/tracking/start` | `:shipments/track-start` | `advance! :start-tracking` | assigned driver |
| `POST /shipments/{id}/tracking/stop` | `:shipments/track-stop` | `advance! :stop-tracking` | assigned driver |
| `POST /shipments/{id}/arrival-at-pickup` | `:shipments/arrive-pickup` | `advance!` | assigned driver |
| `POST /shipments/{id}/pickup-confirmation` | `:shipments/pickup` | `advance!` | assigned driver |
| `POST /shipments/{id}/transit-start` | `:shipments/transit` | `advance!` | assigned driver |
| `POST /shipments/{id}/arrival-at-delivery` | `:shipments/arrive-delivery` | `advance!` | assigned driver |
| `POST /shipments/{id}/proof-of-delivery` | `:shipments/pod` | `advance! :submit-pod` | assigned driver |
| `POST /shipments/{id}/verification` | `:shipments/verify` | `verify!` | broker |
| `GET /shipments/{id}/eta` | `:shipments/eta` | `eta` | scoped. `{:source :unconfigured}` until a router exists |
| `POST /gps/locations` | `:gps/ingest` | `yyc.application.gps/ingest!` | driver role only |
| `GET /shipments/{id}/location` | `:gps/current` | `current-location` | scoped |
| `GET /shipments/{id}/location/history` | `:gps/history` | `location-history` | scoped |
| `GET /fleet/locations` | `:gps/fleet` | `fleet-locations` | broker |
| `GET /exceptions` | `:exceptions/list` | `list-exceptions` | scoped |
| `POST /exceptions` | `:exceptions/report` | `report!` | store owner or assigned driver. Kind is only `:reported-problem` |
| `POST /exceptions/{id}/acknowledgement` | `:exceptions/ack` | `acknowledge!` | broker |
| `POST /exceptions/{id}/resolution` | `:exceptions/resolve` | `resolve!` | broker |
| `GET /broker/attention` | `:broker/attention` | `attention` | broker |
| `GET /ws` | `:ws` | websocket effect | same token as HTTP |

Mutating POSTs require header `Idempotency-Key` and body field `expectedVersion` when the aggregate already exists. The CAS on `:freight-request/version` or `:shipment/version` uses that number as `:old`.

WebSocket client frames are data:

```clojure
{:type :subscribe :channel :shipment :shipment-id #uuid "…"}
{:type :subscribe :channel :fleet}
{:type :subscribe :channel :attention}
```

Subscribe calls `yyc.domain.authz/visible?`. Failure sends `{:type :error :code :not-found}` or `:forbidden` and no further frames. Channels:

| Channel | Frame events |
| --- | --- |
| `:shipment` | `:location.updated`, `:shipment.status-changed` |
| `:fleet` | `:location.updated` for fleet shipments |
| `:attention` | `:exception.opened`, `:exception.resolved`, plus a refresh after accept, confirm, refuse, and POD |

SSE is not a v1 route. Poll `GET /broker/attention` and `GET /shipments/{id}/location` when a socket is unavailable.

### Frontend Reitit

Each app has its own route tree and its own shadow-cljs build. Views import `yyc.domain.authz` and `yyc.domain.gps.freshness` to hide controls and label pins. They do not import `yyc.domain.bidding.decide` to "pre-accept" in the client and then PATCH a status. The POST is the decision.

Broker names, all under `yyc.broker.routes`:

| Path | View |
| --- | --- |
| `/` | attention home |
| `/dispatch` | dispatch board |
| `/fleet` | fleet map |
| `/bidding` | bids on open and award-pending requests |
| `/stores` | store orgs |
| `/drivers` | drivers, carriers, vehicles |
| `/finance` | phase 3 |
| `/documents` | phase 2 |
| `/messages` | phase 2 |
| `/reports` | phase 3 |
| `/assistant` | phase 4, renders recommendation maps only |
| `/settings` | exception rules, broker admin |

Store names, `yyc.store.routes`: `/`, `/requests`, `/requests/new`, `/requests/:id/bids`, `/shipments`, `/shipments/:id`, `/shipments/:id/map`, `/documents`, `/payments`.

Driver names, `yyc.driver.routes`: `/`, `/loads`, `/loads/:id`, `/bids`, `/shipments/:id`, `/shipments/:id/navigate`, `/pod`, `/payments`.

Only the driver build requests browser geolocation, and only on the navigate view after the shipment GET shows `:shipment/tracking-active` true or the driver invokes start. The broker and store builds do not call `navigator.geolocation`.

Shared Reagent components live in `yyc.ui` and take data. They do not close over a global db.

---

## 5. Events

A domain `:events` vector is the catalog. Infrastructure writes one `:outbox` entity in the same Datahike transaction as the `:changes`. The dispatcher reads tx reports, publishes, then transacts `:outbox/published-at`. Consumers key off `:outbox/id`.

GPS has no outbox event. `:location.updated` is a WebSocket frame after the location transaction commits. It is not an `:outbox/name`.

| `:event/name` | Producer decision | Consumers |
| --- | --- | --- |
| `:freight-request.submitted` | submit | notification |
| `:freight-request.published` | publish | notification to eligible drivers |
| `:freight-request.cancelled` | cancel | bidding freeze, notification |
| `:freight-request.expired` | expire worker | bidding |
| `:freight-request.reopened` | reopen | notification |
| `:bid.submitted` | submit-bid | store and broker notification |
| `:bid.updated` | revise | store and broker |
| `:bid.withdrawn` | withdraw | store and broker |
| `:bid.accepted` | accept-bid | attention, broker notification |
| `:bid.rejected` | confirm | losing driver. Payload has no competing price |
| `:bid.expired` | expire worker | that driver |
| `:assignment.eligibility-failed` | confirm | exception interpreter |
| `:assignment.refused` | refuse | store, driver, attention |
| `:assignment.confirmed` | confirm | store, driver, attention. Payload holds the frozen cents |
| `:assignment.cancelled` | cancel assignment | exception, tracking off, notification |
| `:assignment.failed` | fail | exception, tracking off, notification |
| `:shipment.created` | confirm | realtime |
| `:shipment.tracking-started` | advance | realtime, exception |
| `:shipment.tracking-stopped` | advance | realtime, exception |
| `:shipment.arrived-pickup` | advance | realtime |
| `:shipment.picked-up` | advance | realtime, store notification |
| `:shipment.transit-started` | advance | realtime |
| `:shipment.arrived-delivery` | advance | realtime, store notification |
| `:shipment.delivered` | submit-pod | attention, broker notification |
| `:shipment.completed` | verify | payment consumer, notification |
| `:shipment.cancelled` | assignment cancel/fail | realtime |
| `:exception.opened` | exception engine | attention socket |
| `:exception.acknowledged` | acknowledge | attention |
| `:exception.resolved` | resolve | attention |
| `:problem.reported` | report | exception interpreter |
| `:payment.obligation-recorded` | payment consumer | finance read |
| `:payment.posted` | phase 3 capture | notification, overdue detector |

Payload of `:assignment.confirmed` and `:shipment.completed` includes `:carrier-amount-cents`, `:fee-cents`, `:store-amount-cents`, `:currency`, and `:fee-rule-id`. The payment consumer inserts two payment entities, `:obligation`, idempotent on `:payment/assignment+direction`. It copies cents from the event. It does not call `fee/compute`. `:payment/tax-cents` stays absent.

Notification delivery re-checks `authz/visible?` and bid visibility. A driver notification about a bid is only for that driver's bid.

Startup sweep query: outbox entities with an id and no `:outbox/published-at` (`missing?`). Publish, then CAS or add `published-at`.

---

## 6. Project structure

```
yyc-platform/
  deps.edn
  shadow-cljs.edn
  src/cljc/yyc/domain/
    transition.cljc
    command.cljc
    authz.cljc
    attention.cljc
    freight/transitions.cljc
    freight/decide.cljc
    bidding/transitions.cljc
    bidding/eligibility.cljc
    bidding/decide.cljc
    dispatch/transitions.cljc
    dispatch/fee.cljc
    dispatch/decide.cljc
    shipment/transitions.cljc
    shipment/decide.cljc
    exception/rules.cljc
    gps/freshness.cljc
    gps/authorize.cljc
  src/clj/yyc/application/
    freight.clj
    bidding.clj
    dispatch.clj
    shipment.clj
    gps.clj
    exception.clj
    attention.clj
  src/clj/yyc/infrastructure/
    datahike/schema.clj
    datahike/conn.clj
    datahike/pull.clj
    datahike/decision.clj
    datahike/tx_fns.clj
    datahike/transact.clj
    outbox/dispatcher.clj
    http/server.clj
    ws/hub.clj
    storage/s3.clj
    clock.clj
    ids.clj
  src/clj/yyc/interface/api/
    routes.clj
    coerce.clj
    http.clj
    middleware/auth.clj
  src/cljs/yyc/ui/                 ;; dumb reagent components
  src/cljs/yyc/broker/
    main.cljs
    routes.cljs
    views.cljs
    effects.cljs
  src/cljs/yyc/store/
  src/cljs/yyc/driver/
  test/cljc/yyc/domain/
  test/clj/yyc/infrastructure/
  test/clj/yyc/interface/
  test/cljs/yyc/ui/
```

`deps.edn` paths: `"src/cljc"`, `"src/clj"`. Test paths mirror them. Alias `:test` adds `test.check`.

`shadow-cljs.edn` has three browser builds (`:broker`, `:store`, `:driver`). Each `:modules` init is that app's `main/init`. All three compile `src/cljc` and `src/cljs`. None compile `src/clj`.

Libraries: Datahike, Reitit (ring and frontend), Ring, Reagent, shadow-cljs, `clojure.test`, `clojure.test.check`. No JDBC driver. No second rule implementation in JavaScript.

Writer rules:

| Entities | Only writer |
| --- | --- |
| Freight request status, except confirm/refuse/reopen | `:yyc.tx` freight fns |
| Accept bid | `:yyc.tx/accept-bid` |
| Assignment and shipment birth | `:yyc.tx/confirm-assignment` |
| Shipment progress and tracking flag | `:yyc.tx/advance-shipment` and `:yyc.tx/verify-shipment` |
| Payment obligation | outbox consumer calling `:yyc.tx/record-obligation` |
| AI | no tx fn. Phase 4 returns a recommendation map. A human POST runs the normal tx fn. The audit actor is that human |

---

## 7. Test plan

Domain tests use plain maps and `clojure.test`. They do not start Datahike. Property tests use `clojure.test.check`. Integration tests use an in-memory Datahike (`datahike:mem://…`) created per test and deleted after.

### 7.1 Unit

One assertion per table edge, legal and illegal.

```clojure
(deftest accept-does-not-create-an-assignment
  (let [decision (accept-bid (accept-view :open :submitted))]
    (is (= :award-pending (get-in decision [:result :freight-request/status])))
    (is (not-any? #(= :entity (:op %)) (:changes decision)))
    (is (= [:bid.accepted] (map :event/name (:events decision))))))

(deftest confirm-rejects-a-different-bid
  (let [view (-> (confirm-view)
                 (assoc-in [:request :freight-request/accepted-bid] (random-uuid)))]
    (is (= :illegal-transition (:code (:error (confirm-assignment view)))))))

(deftest confirm-without-fee-rule-has-no-changes
  (let [decision (confirm-assignment (assoc (confirm-view) :fee-rule nil))]
    (is (= :fee-rule-unconfigured (:code (:error decision))))
    (is (nil? (:changes decision)))))

(deftest skip-transit-is-illegal
  (is (= :illegal-transition
         (:code (:error (advance (shipment-view :awaiting-pickup) :start-transit))))))

(deftest store-mismatch-is-not-found
  (let [view (accept-view :open :submitted)]
    (is (= :not-found
           (:code (:error (accept-bid (assoc-in view [:actor :organization-id] (random-uuid)))))))))
```

Also required as unit tests: eligibility fails closed when `:insurance` is missing. Eligibility failure on confirm returns an exception draft and an empty assignment. `fee/compute` never returns a percentage. `attention/items` includes `:award-pending` and `:delivered`. `idempotency` distinguishes proceed, replay, and reused. Tracking start from `:delivered` is illegal. Progress after `:shipment/closed-as` is set is illegal.

### 7.2 Property

```clojure
(defspec move-matches-the-table
  200
  (prop/for-all [from (gen/elements freight-statuses)
                 command (gen/elements freight-commands)]
    (let [got (transition/move freight/table from command)
          want (get freight/table [from command])]
      (if want
        (= want (:to got))
        (= :illegal-transition (:code (:error got)))))))
```

The same spec is bound to the bid table, the assignment table, and `shipment/progress`.

```clojure
(defspec fold-accepts-one-bid
  100
  (prop/for-all [bid-ids (gen/vector-distinct gen/uuid {:min-elements 2 :max-elements 6})]
    (let [start (open-request-with-bids bid-ids)
          ;; Folding the pure decisions in sequence, each seeing the previous result.
          end (reduce (fn [req bid-id]
                        (let [d (accept-bid (view req bid-id))]
                          (if (:error d) req (apply-result req d))))
                      start
                      bid-ids)]
      (and (= :award-pending (:freight-request/status end))
           (= 1 (count (filter #(= :accepted (:bid/status %)) (:bids end))))))))
```

This property is sequential. It does not replace the integration race.

```clojure
(defspec permissions-match-the-matrix
  300
  (prop/for-all [role (gen/elements roles)
                 permission (gen/elements (keys permission-table))]
    (= (contains? (permission-table permission) role)
       (authz/permitted? {:role role} permission))))
```

```clojure
(defspec hidden-resources-are-not-found
  200
  (prop/for-all [actor (gen/one-of [store-actor-gen driver-actor-gen])
                 resource (gen/one-of [request-gen shipment-gen bid-gen])]
    (let [code (authz/scope-code actor resource)]
      (or (visible-by-construction? actor resource)
          (= :not-found code)))))
```

Invariant spec on a pure command fold (generate a legal command list, fold a reducer that applies only `:ok` decisions):

- at most one bid in `:accepted`
- `:freight-request/assignment` is present iff status is `:awarded` and assignment status is `:confirmed`
- `store-amount-cents = carrier-amount-cents + fee-cents` whenever an assignment exists
- `tracking-active` is false when status is `:delivered` or `:completed` or `closed-as` is set
- a store id never changes on a request

### 7.3 Integration

Datahike mem db, schema transacted, tx fns installed.

| Test | Expect |
| --- | --- |
| Two threads `accept-bid` on different bids of one `:open` request | One `:award-pending`. The other `:conflict` or `:illegal-transition`. Zero `:assignment/id` |
| Two threads `confirm-assignment` | One assignment, one shipment. The other `:conflict` |
| Confirm and refuse in parallel | No assignment whose request is `:open` |
| Same idempotency key and body, twice | One outbox event. Second result `:replay` |
| Same key, different body | `:idempotency-key-reused` |
| Throw after building tx-data, before transact returns | Use a tx fn that throws. Assert the request status is unchanged and no outbox entity exists |
| GPS duplicate `:location-update/driver+key` | One location entity |
| Store A `GET` store B shipment, location, and bid list | `404` |
| Broker and store `POST /gps/locations` | `403` |
| Driver GPS when tracking is false | `422` with `:illegal-transition` |
| WebSocket subscribe store A to store B shipment | one error frame, then a location tx for B is not delivered to A |
| Edit fee rule after confirm | assignment cents unchanged |
| Two deliveries of the same `:shipment.completed` outbox id | one payment per direction |

HTTP tests drive the Reitit handler, not the tx fn directly, for the eighteen authorization cases. The cases are the ones in section 8.

Frontend tests are Reagent component tests: given an attention vector, the home view renders those titles. They do not boot Datahike.

---

## 8. Permissions as data

```clojure
(ns yyc.domain.authz)

(def roles
  #{:broker_admin :broker_dispatcher :store_owner :store_staff :carrier_admin :driver})

(def permission-table
  {:freight/publish              #{:broker_admin :broker_dispatcher}
   :freight/cancel               #{:broker_admin :broker_dispatcher :store_owner}
   :freight/create               #{:store_owner :store_staff}
   :freight/submit               #{:store_owner :store_staff}
   :bid/accept                   #{:store_owner}
   :bid/submit                   #{:driver}
   :bid/revise                   #{:driver}
   :bid/withdraw                 #{:driver}
   :bid/rebid                    #{:driver}
   :assignment/confirm           #{:broker_admin :broker_dispatcher}
   :assignment/refuse            #{:broker_admin :broker_dispatcher}
   :assignment/reopen            #{:broker_admin :broker_dispatcher}
   :assignment/fail              #{:broker_admin :broker_dispatcher}
   :assignment/cancel            #{:broker_admin :broker_dispatcher :driver}
   :shipment/advance             #{:driver}
   :shipment/verify              #{:broker_admin :broker_dispatcher}
   :gps/ingest                   #{:driver}
   :gps/fleet                    #{:broker_admin :broker_dispatcher}
   :exception/acknowledge        #{:broker_admin :broker_dispatcher}
   :exception/resolve            #{:broker_admin :broker_dispatcher}
   :exception/report             #{:store_owner :driver}
   :settings/write               #{:broker_admin}
   :document/carrier-write       #{:carrier_admin}})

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
  "resource is a map with :store-id and optional :driver-id, :carrier-id, :kind."
  [actor resource]
  (or (broker? actor)
      (same-store? actor resource)
      (and (= :carrier (:organization-type actor))
           (= (:organization-id actor) (:carrier-id resource)))
      (assigned-driver? actor resource)))

(defn scope-code
  "Returns :ok, :forbidden, or :not-found.
   Same-org role denial is :forbidden. Cross-org is :not-found."
  [actor permission resource]
  (cond
    (and resource (not (visible? actor resource))) :not-found
    (not (permitted? actor permission)) :forbidden
    :else :ok))
```

Freight request maps used with `visible?` include `:store-id` copied from `:freight-request/store` by the pull helper. Domain authz reads `:store-id` so it is not coupled to a ref form. Pull fills both.

Bid list for a driver is `:not-found` even for the driver's own request. The driver reads one bid by id, and only if `:driver-id` matches. That special case is data:

```clojure
(def collection-rules
  {:bids/list {:driver :not-found}})
```

`scope-code` consults `collection-rules` before `visible?` when the permission is `:bids/list`.

Concrete results:

| Call | Code |
| --- | --- |
| Store A reads store B shipment, location, history, or document | `:not-found` |
| Store A subscribes to store B's shipment channel | `:not-found` |
| Store subscribes to `:fleet` | `:forbidden` |
| Store staff accepts a bid | `:forbidden` |
| Driver reads another driver's bid | `:not-found` |
| Driver lists bids on a load | `:not-found` |
| Driver posts GPS for another driver's shipment | `:not-found` |
| Driver posts GPS while tracking is inactive | `:illegal-transition` |
| Broker or store posts GPS | `:forbidden` |
| Broker reads fleet | `:ok` |
| Broker confirms a bid id other than the accepted bid | `:illegal-transition` |
| Carrier admin submits a bid with that token | `:forbidden` |

A token names one membership. A person who is both carrier admin and driver uses the driver token to bid.

---

## 9. GPS freshness and authorization

```clojure
(ns yyc.domain.gps.authorize)

(defn authorize-point [actor shipment]
  (cond
    (not= :driver (:role actor))
    {:error {:code :forbidden}}

    (not= (:driver-id actor) (:driver-id shipment))
    {:error {:code :not-found}}

    (or (some? (:shipment/closed-as shipment))
        (#{:delivered :completed} (:shipment/operational-status shipment))
        (not (:shipment/tracking-active shipment)))
    {:error {:code :illegal-transition
             :from (:shipment/operational-status shipment)
             :command :ingest-gps}}

    :else {:ok true}))
```

```clojure
(ns yyc.domain.gps.freshness)

(defn classify
  "now, recorded-at, and threshold-ms are epoch millis.
   threshold-ms nil means the setting is not configured."
  [recorded-at now tracking-active? threshold-ms]
  (cond
    (nil? threshold-ms) :unconfigured
    (nil? recorded-at) :none
    (not tracking-active?) :last-known
    (< (+ recorded-at threshold-ms) now) :stale
    :else :live))
```

| Freshness | Map behavior |
| --- | --- |
| `:unconfigured` | Return lat/lng and this keyword. Do not present the truck as live |
| `:none` | No accepted fix |
| `:live` | Tracking is on and the fix is inside `gps.stale-after-ms` |
| `:stale` | Tracking is on and the fix is older. Show the last point with a stale marker. Do not invent a coordinate |
| `:last-known` | Tracking is off and a point exists. Same `visible?` as the live point |

Fleet membership is data: `closed-as` nil, operational status not `:completed`, `tracking-active` true.

Ingest effect, after `authorize-point` inside the tx fn:

- ignore a point whose idempotency tuple already exists (count it as a duplicate)
- `OPEN-DEFAULT:` reject `recorded-at` more than `120000` ms ahead of `:now`, or more than `86400000` ms behind
- `OPEN-DEFAULT:` at most 50 points per request
- assert a `:location-update` entity and set `:shipment/current-location`

`GET` current location reads `:shipment/current-location` from Datahike and runs `classify`. The WebSocket hub may cache the frame. A cache miss reads Datahike. The hub never emits a coordinate that is not in Datahike.

`OPEN-DEFAULT:` rate limits are unset. A dropped HTTP call is not an unexpected stop. The detector reads the latest stored `:location-update/recorded-at`.

History GET returns location-update maps for that shipment, `recorded-at` ascending, same `visible?` as the shipment.

---

## 10. TDD implementation order

Write the failing test, then the pure function, then the effect. Do not open a Reagent screen for a command that has no property test and no Datahike race test.

| Step | First tests | Then build | Done when |
| --- | --- | --- | --- |
| 1 | Table property specs, `accept-bid` unit tests, eligibility unit tests, authz property | `src/cljc/yyc/domain` freight, bidding, authz | `clojure -M:test` for domain is green. No `datahike.api` require in `src/cljc` |
| 2 | `confirm-assignment` unit tests including fee missing, wrong bid, eligibility failure | `yyc.domain.dispatch` | Confirm decision contains frozen cents and no later op targets those attributes |
| 3 | Shipment progress and tracking unit tests, freshness unit tests, `authorize-point` unit tests | `yyc.domain.shipment`, `yyc.domain.gps` | Illegal skips and cross-store GPS are red tests that turned green |
| 4 | Exception interpreter unit tests, attention projection tests | `yyc.domain.exception.rules`, `yyc.domain.attention` | Disabled rule and nil threshold produce nil |
| 5 | Schema install test. `decision->tx-data` unit test on a fixture decision. One-thread accept integration | Datahike schema, pull, tx fn, `run-decision!` | Accept from the tx fn matches the pure result |
| 6 | The two-thread accept test and the two-thread confirm test | CAS paths and unique tuples | The losing thread leaves no second assignment |
| 7 | Reitit handler tests for auth cases and the happy path through verify | `yyc.interface.api` | Store B shipment id returns 404 through HTTP |
| 8 | Idempotency and outbox rollback integration | command entity, listener, startup sweep | A failed transact leaves no outbox entity. Replay does not duplicate it |
| 9 | GPS ingest integration and WebSocket scope test | gps effect, ws hub | Broker token cannot ingest. Store A receives no frame for store B |
| 10 | Broker, store, and driver views fed with maps | Reagent + frontend Reitit | Home view test renders attention items. Driver build is the only one with a geolocation call site |
| 11 | Payment consumer test from a fixture `:shipment.completed` | payment tx fn | Second delivery does not insert a second direction row. `tax-cents` absent |
| 12 | Recommendation fixture | `yyc.domain.ai` pure text in, map out, no transact | Applying it is a normal command whose audit actor is the human |

Phase grouping for product scope:

| Product phase | Steps |
| --- | --- |
| 1. Foundation | Steps 1–8. Screens: attention counts, dispatch, bidding, stores, drivers. No map yet |
| 2. Movement | Steps 9–10 for map, documents, exception engine, notifications |
| 3. Money | Step 11, finance and report views |
| 4. AI | Step 12 |

The home screen in step 10 lists award approvals and POD verification before any GPS exception exists. Exception kinds that need a threshold stay disabled until operations set `threshold-ms`.

---

## 11. Open decisions

| # | Decision | Until it is made |
| --- | --- | --- |
| 1 | Fee formula other than an explicit flat rule | `compute` returns `:fee-rule-unconfigured`. Nothing is installed by migration |
| 2 | Bid and request lifetime | Absent `:expires-at` skips the worker |
| 3 | Cancellation fees | Cancel writes no payment |
| 4 | Broker confirms a bid the store did not accept | No command |
| 5 | Store dispute after `:completed` | No edge out of `:completed` |
| 6 | Thresholds, inactivity speed, stale-after | Detector returns nil. `classify` returns `:unconfigured` |
| 7 | Retention | No purge |
| 8 | GST/HST | `:payment/tax-cents` is not asserted |
| 9 | Cross-border | No customs attributes |
| 10 | Several memberships per person | Schema allows them. Token carries one |
| 11 | Vehicle rules beyond `:equipment-type` | Extra EDN is stored and ignored |
| 12 | Routing vendor | ETA returns `{:source :unconfigured}` |
| 13 | GPS skew, batch size, rate | Defaults in section 9 are marked `OPEN-DEFAULT`. They may be tightened by config. They must not be copied into detectors |
| 14 | Rebid after withdraw | No table edge |

Storage that is decided: CAD cents as longs, epoch millis in domain views, IANA timezone strings on stops, weight in grams, one active broker enforced in the create-organization tx fn, cross-org reads as `:not-found`, outbox entities in the same transaction as the decision, GPS points outside the outbox, AI with no transact path.
