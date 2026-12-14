# YYC Platform 3 — Technical System Specification

**Product:** YYC Trucking Brokerage Platform
**Version:** TSS v1.1
**Stack status:** Superseded for implementation by `docs/YYC-PLATFORM-3-DATAHIKE-TSS.md`.
**Backend:** Clojure. The Datahike specification replaces PostgreSQL, Redis-as-required, and the namespace layout in this file.
**Store of record in this historical draft:** PostgreSQL

Domain states, who may confirm an assignment, GPS roles, and `OPEN:` product decisions in this file still apply when the Datahike specification does not restate them. Do not implement the SQL schema.
**Context:** one YYC broker organization, many store organizations, many carrier organizations. Canada. Amounts in CAD cents. Timestamps in UTC. Stop timezones are IANA names. Weight is kilograms.

This specification is the implementation contract. `docs/YYC-PLATFORM-3-ARCHITECTURE.md` remains the product baseline. Where the two disagree, this file wins for state names, GPS start, and the Clojure backend. Those supersessions are listed in section 1.

`OPEN:` means a product decision is missing. Code must not pick a value. `OPEN-DEFAULT:` is a starting value the schema can store, and it stays configurable. It is not a business approval.

Frontends call commands. They do not encode transition tables, fee math, eligibility, or visibility.

---

## 1. Supersessions

| Topic | Rule in this TSS |
| --- | --- |
| Language | Clojure. The Node.js sentence in TSS v1.0 is retired. |
| FreightRequest states | `draft`, `open`, `award_pending`, `awarded`, `expired`, `cancelled` |
| Bid states | `submitted`, `updated`, `withdrawn`, `accepted`, `rejected`, `expired` |
| Assignment states | `confirmed`, `cancelled`, `failed`. The row is created only at broker confirmation. |
| Shipment progress | `awaiting_pickup`, `at_pickup`, `picked_up`, `in_transit`, `at_delivery`, `delivered`, `completed` |
| Exception | Never a shipment status. Rows live in `exception`. |
| Cancelled shipment | `closed_as = cancelled`. `operational_status` stays at the last progress value. |
| GPS on | Driver command `start-tracking` while the shipment is before `delivered`. |
| GPS off | Driver `stop-tracking`, or the transition into `delivered`, `completed`, or `closed_as = cancelled`. |
| Ready for broker publish | `draft` plus `submitted_at` set. There is no extra request status. |

Name map from the architecture baseline:

| Baseline name | This TSS |
| --- | --- |
| `published` | `open` |
| `store_accepted` | `award_pending` |
| `assigned` (request) | `awarded` |
| `pod_submitted` | `delivered` |
| `completed` | `completed` |
| tracking only after pickup | tracking from `start-tracking` onward, until delivery or cancel |

v1 freight shape is unchanged: one pickup, one delivery, one driver, one power unit. One request has many bids, at most one accepted bid, and at most one `confirmed` assignment. Confirmation creates one shipment. There is no Trip type. The shipment is the trip.

---

## 2. Logical model and PostgreSQL schema

### 2.1 Identity and tenancy

An organization has many users through memberships. A membership carries one role in one organization. A request is authorized as that membership only. The server does not union roles across memberships.

`OPEN:` whether one human may hold more than one membership. The table allows it. The access token names exactly one `membership_id`.

| Table | Responsibility |
| --- | --- |
| `organization` | Broker, store, or carrier company |
| `app_user` | Login identity |
| `membership` | User + organization + role |
| `store_site` | Named place belonging to a store organization |
| `driver` | Operational profile. One user, one carrier organization |
| `vehicle` | Power unit belonging to a carrier |
| `document` | File metadata for carrier, vehicle, shipment, or POD |

```sql
CREATE EXTENSION IF NOT EXISTS citext;

CREATE TABLE organization (
  id            uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  org_type      text NOT NULL CHECK (org_type IN ('broker', 'store', 'carrier')),
  legal_name    text NOT NULL,
  status        text NOT NULL CHECK (status IN ('active', 'suspended')),
  created_at    timestamptz NOT NULL
);

-- v1 is a single active brokerage.
CREATE UNIQUE INDEX organization_one_active_broker
  ON organization (org_type)
  WHERE org_type = 'broker' AND status = 'active';

CREATE TABLE app_user (
  id            uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  email         citext NOT NULL UNIQUE,
  password_hash text NOT NULL,
  display_name  text NOT NULL,
  status        text NOT NULL CHECK (status IN ('active', 'disabled')),
  created_at    timestamptz NOT NULL
);

CREATE TABLE membership (
  id               uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  user_id          uuid NOT NULL REFERENCES app_user (id),
  organization_id  uuid NOT NULL REFERENCES organization (id),
  role             text NOT NULL CHECK (role IN (
                     'broker_admin', 'broker_dispatcher',
                     'store_owner', 'store_staff',
                     'carrier_admin', 'driver')),
  status           text NOT NULL CHECK (status IN ('active', 'disabled')),
  created_at       timestamptz NOT NULL,
  UNIQUE (user_id, organization_id, role)
);

CREATE INDEX membership_user_idx ON membership (user_id) WHERE status = 'active';
CREATE INDEX membership_org_idx ON membership (organization_id, role);

CREATE TABLE store_site (
  id               uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  organization_id  uuid NOT NULL REFERENCES organization (id),
  name             text NOT NULL,
  address          text NOT NULL,
  lat              double precision NOT NULL,
  lng              double precision NOT NULL,
  timezone         text NOT NULL,
  created_at       timestamptz NOT NULL
);

CREATE TABLE driver (
  id                       uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  user_id                  uuid NOT NULL UNIQUE REFERENCES app_user (id),
  carrier_organization_id  uuid NOT NULL REFERENCES organization (id),
  status                   text NOT NULL CHECK (status IN ('active', 'suspended')),
  created_at               timestamptz NOT NULL
);

CREATE TABLE vehicle (
  id                       uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  carrier_organization_id  uuid NOT NULL REFERENCES organization (id),
  equipment_type           text NOT NULL,
  plate                    text NOT NULL,
  status                   text NOT NULL CHECK (status IN ('active', 'out_of_service')),
  created_at               timestamptz NOT NULL
);
```

Owner-operator: a `carrier` organization with one `driver`.

Role meanings:

| Role | Holds |
| --- | --- |
| `broker_admin` | Broker commands plus settings and exception-rule edits |
| `broker_dispatcher` | Broker operational commands. No settings writes |
| `store_owner` | Create and submit requests, accept a bid, read own shipments |
| `store_staff` | Create and submit requests, read own shipments. Cannot accept or cancel |
| `carrier_admin` | Vehicles and carrier documents for that carrier |
| `driver` | Requires a `driver` row for the same user and carrier organization |

### 2.2 Freight, bids, assignment, shipment

These four aggregates stay separate.

The driver bid amount is the carrier pay. The store amount is `carrier_amount_cents + fee_cents`. The fee formula is `OPEN:`. Confirmation stores the snapshot it actually used. Later invoices copy the snapshot.

```sql
CREATE TABLE freight_request (
  id                     uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  store_organization_id  uuid NOT NULL REFERENCES organization (id),
  created_by             uuid NOT NULL REFERENCES app_user (id),
  status                 text NOT NULL CHECK (status IN (
                           'draft', 'open', 'award_pending', 'awarded',
                           'expired', 'cancelled')),
  version                integer NOT NULL DEFAULT 0 CHECK (version >= 0),
  cargo_description      text NOT NULL,
  quantity               numeric(12, 3) NOT NULL CHECK (quantity > 0),
  quantity_unit          text NOT NULL,
  weight_kg              numeric(10, 3) NOT NULL CHECK (weight_kg > 0),
  vehicle_requirements   jsonb NOT NULL DEFAULT '{}'::jsonb,
  instructions           text,
  pickup_address         text NOT NULL,
  pickup_lat             double precision NOT NULL,
  pickup_lng             double precision NOT NULL,
  pickup_timezone        text NOT NULL,
  delivery_address       text NOT NULL,
  delivery_lat           double precision NOT NULL,
  delivery_lng           double precision NOT NULL,
  delivery_timezone      text NOT NULL,
  pickup_window_start    timestamptz NOT NULL,
  pickup_window_end      timestamptz NOT NULL,
  delivery_window_start  timestamptz NOT NULL,
  delivery_window_end    timestamptz NOT NULL,
  submitted_at           timestamptz,
  published_at           timestamptz,
  expires_at             timestamptz,
  accepted_bid_id        uuid,
  created_at             timestamptz NOT NULL,
  updated_at             timestamptz NOT NULL,
  CHECK (pickup_window_start < pickup_window_end),
  CHECK (delivery_window_start < delivery_window_end),
  CHECK (
    (status IN ('award_pending', 'awarded') AND accepted_bid_id IS NOT NULL)
    OR
    (status NOT IN ('award_pending', 'awarded') AND accepted_bid_id IS NULL)
  ),
  CHECK (status = 'draft' OR submitted_at IS NOT NULL),
  CHECK (status NOT IN ('open', 'award_pending', 'awarded') OR published_at IS NOT NULL)
);

CREATE INDEX freight_request_store_idx
  ON freight_request (store_organization_id, status, created_at DESC);
CREATE INDEX freight_request_open_idx
  ON freight_request (published_at DESC) WHERE status = 'open';

CREATE TABLE bid (
  id                       uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  freight_request_id       uuid NOT NULL REFERENCES freight_request (id),
  driver_id                uuid NOT NULL REFERENCES driver (id),
  carrier_organization_id  uuid NOT NULL REFERENCES organization (id),
  vehicle_id               uuid NOT NULL REFERENCES vehicle (id),
  amount_cents             bigint NOT NULL CHECK (amount_cents > 0),
  currency                 char(3) NOT NULL DEFAULT 'CAD' CHECK (currency = 'CAD'),
  status                   text NOT NULL CHECK (status IN (
                             'submitted', 'updated', 'withdrawn',
                             'accepted', 'rejected', 'expired')),
  revision                 integer NOT NULL DEFAULT 1 CHECK (revision >= 1),
  expires_at               timestamptz,
  created_at               timestamptz NOT NULL,
  updated_at               timestamptz NOT NULL,
  UNIQUE (freight_request_id, driver_id)
);

ALTER TABLE freight_request
  ADD CONSTRAINT freight_request_accepted_bid_fk
  FOREIGN KEY (accepted_bid_id) REFERENCES bid (id);

CREATE UNIQUE INDEX bid_one_accepted_per_request
  ON bid (freight_request_id) WHERE status = 'accepted';
CREATE INDEX bid_request_idx ON bid (freight_request_id, status);
CREATE INDEX bid_driver_idx ON bid (driver_id, status);

CREATE TABLE assignment (
  id                       uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  freight_request_id       uuid NOT NULL REFERENCES freight_request (id),
  bid_id                   uuid NOT NULL UNIQUE REFERENCES bid (id),
  store_organization_id    uuid NOT NULL REFERENCES organization (id),
  driver_id                uuid NOT NULL REFERENCES driver (id),
  carrier_organization_id  uuid NOT NULL REFERENCES organization (id),
  vehicle_id               uuid NOT NULL REFERENCES vehicle (id),
  status                   text NOT NULL CHECK (status IN ('confirmed', 'cancelled', 'failed')),
  carrier_amount_cents     bigint NOT NULL CHECK (carrier_amount_cents > 0),
  fee_cents                bigint NOT NULL CHECK (fee_cents >= 0),
  store_amount_cents       bigint NOT NULL CHECK (store_amount_cents > 0),
  currency                 char(3) NOT NULL CHECK (currency = 'CAD'),
  fee_rule_id              text NOT NULL,
  confirmed_by             uuid NOT NULL REFERENCES app_user (id),
  confirmed_at             timestamptz NOT NULL,
  closed_at                timestamptz,
  CHECK (store_amount_cents = carrier_amount_cents + fee_cents)
);

CREATE UNIQUE INDEX assignment_one_confirmed_per_request
  ON assignment (freight_request_id) WHERE status = 'confirmed';
CREATE INDEX assignment_driver_active_idx
  ON assignment (driver_id) WHERE status = 'confirmed';

CREATE TABLE shipment (
  id                     uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  assignment_id          uuid NOT NULL UNIQUE REFERENCES assignment (id),
  freight_request_id     uuid NOT NULL REFERENCES freight_request (id),
  store_organization_id  uuid NOT NULL REFERENCES organization (id),
  driver_id              uuid NOT NULL REFERENCES driver (id),
  operational_status     text NOT NULL CHECK (operational_status IN (
                           'awaiting_pickup', 'at_pickup', 'picked_up',
                           'in_transit', 'at_delivery', 'delivered', 'completed')),
  closed_as              text CHECK (closed_as IN ('cancelled')),
  tracking_active        boolean NOT NULL DEFAULT false,
  tracking_started_at    timestamptz,
  tracking_stopped_at    timestamptz,
  version                integer NOT NULL DEFAULT 0 CHECK (version >= 0),
  pod_document_id        uuid,
  delivered_at           timestamptz,
  verified_by            uuid REFERENCES app_user (id),
  verified_at            timestamptz,
  created_at             timestamptz NOT NULL,
  updated_at             timestamptz NOT NULL,
  CHECK (closed_as IS NULL OR tracking_active = false),
  CHECK (operational_status NOT IN ('delivered', 'completed') OR tracking_active = false),
  CHECK (operational_status <> 'delivered' OR (pod_document_id IS NOT NULL AND delivered_at IS NOT NULL)),
  CHECK (operational_status <> 'completed' OR (verified_by IS NOT NULL AND verified_at IS NOT NULL))
);

CREATE INDEX shipment_store_idx
  ON shipment (store_organization_id, operational_status);
CREATE INDEX shipment_driver_idx ON shipment (driver_id);
CREATE INDEX shipment_fleet_idx
  ON shipment (updated_at DESC)
  WHERE closed_as IS NULL AND operational_status <> 'completed';
```

Address columns on `freight_request` are a snapshot. Later edits to `store_site` do not rewrite them.

`vehicle_requirements` is jsonb. v1 equality rule: when `equipment_type` is present, the bid vehicle's `equipment_type` must equal it. Any other key is stored and is not interpreted. `OPEN:` the rest of the vehicle vocabulary.

`expires_at` on requests and bids may be null. A null value means the expiry worker skips the row. `OPEN:` the default lifetime.

### 2.3 Movement, documents, money, control

```sql
CREATE TABLE delivery_event (
  id            uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  shipment_id   uuid NOT NULL REFERENCES shipment (id),
  event_type    text NOT NULL,
  actor_user_id uuid REFERENCES app_user (id),
  occurred_at   timestamptz NOT NULL,
  payload       jsonb NOT NULL DEFAULT '{}'::jsonb
);

CREATE INDEX delivery_event_shipment_idx
  ON delivery_event (shipment_id, occurred_at);

CREATE TABLE location_update (
  id              uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  shipment_id     uuid NOT NULL REFERENCES shipment (id),
  assignment_id   uuid NOT NULL REFERENCES assignment (id),
  driver_id       uuid NOT NULL REFERENCES driver (id),
  recorded_at     timestamptz NOT NULL,
  received_at     timestamptz NOT NULL,
  lat             double precision NOT NULL,
  lng             double precision NOT NULL,
  accuracy_m      numeric(8, 2),
  speed_mps       numeric(8, 3),
  heading_deg     numeric(5, 2),
  idempotency_key text NOT NULL,
  UNIQUE (driver_id, idempotency_key)
);

CREATE INDEX location_update_shipment_idx
  ON location_update (shipment_id, recorded_at DESC);

-- One current pointer per shipment. History stays in location_update.
CREATE TABLE shipment_location_current (
  shipment_id         uuid PRIMARY KEY REFERENCES shipment (id),
  location_update_id  uuid NOT NULL REFERENCES location_update (id),
  recorded_at         timestamptz NOT NULL,
  lat                 double precision NOT NULL,
  lng                 double precision NOT NULL,
  accuracy_m          numeric(8, 2),
  speed_mps           numeric(8, 3),
  heading_deg         numeric(5, 2)
);

CREATE TABLE document (
  id               uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  owner_org_id     uuid NOT NULL REFERENCES organization (id),
  doc_type         text NOT NULL CHECK (doc_type IN (
                     'identity', 'carrier_authority', 'insurance',
                     'vehicle_registration', 'bill_of_lading',
                     'proof_of_delivery', 'other')),
  shipment_id      uuid REFERENCES shipment (id),
  driver_id        uuid REFERENCES driver (id),
  vehicle_id       uuid REFERENCES vehicle (id),
  storage_key      text NOT NULL,
  content_type     text NOT NULL,
  byte_size        bigint NOT NULL CHECK (byte_size > 0),
  expires_on       date,
  uploaded_by      uuid NOT NULL REFERENCES app_user (id),
  created_at       timestamptz NOT NULL
);

ALTER TABLE shipment
  ADD CONSTRAINT shipment_pod_document_fk
  FOREIGN KEY (pod_document_id) REFERENCES document (id);

CREATE TABLE payment (
  id              uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  assignment_id   uuid NOT NULL REFERENCES assignment (id),
  shipment_id     uuid NOT NULL REFERENCES shipment (id),
  direction       text NOT NULL CHECK (direction IN ('store_charge', 'carrier_payout')),
  payee_org_id    uuid NOT NULL REFERENCES organization (id),
  payer_org_id    uuid NOT NULL REFERENCES organization (id),
  amount_cents    bigint NOT NULL CHECK (amount_cents > 0),
  tax_cents       bigint,
  currency        char(3) NOT NULL CHECK (currency = 'CAD'),
  status          text NOT NULL CHECK (status IN (
                    'obligation', 'pending', 'posted', 'failed', 'void')),
  idempotency_key text NOT NULL UNIQUE,
  created_at      timestamptz NOT NULL,
  posted_at       timestamptz,
  UNIQUE (assignment_id, direction)
);

CREATE TABLE exception (
  id                   uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  kind                 text NOT NULL,
  severity             text NOT NULL CHECK (severity IN ('attention', 'urgent')),
  status               text NOT NULL CHECK (status IN ('open', 'acknowledged', 'resolved')),
  shipment_id          uuid REFERENCES shipment (id),
  freight_request_id   uuid REFERENCES freight_request (id),
  assignment_id        uuid REFERENCES assignment (id),
  store_organization_id uuid REFERENCES organization (id),
  responsible_party    text NOT NULL CHECK (responsible_party IN (
                         'broker', 'broker_driver', 'broker_store', 'broker_carrier')),
  description          text NOT NULL,
  detected_at          timestamptz NOT NULL,
  acknowledged_at      timestamptz,
  acknowledged_by      uuid REFERENCES app_user (id),
  resolved_at          timestamptz,
  resolved_by          uuid REFERENCES app_user (id),
  resolution           text,
  source_event_id      uuid,
  dedupe_key           text NOT NULL UNIQUE
);

CREATE INDEX exception_open_idx
  ON exception (detected_at DESC) WHERE status <> 'resolved';

CREATE TABLE exception_rule (
  kind             text PRIMARY KEY,
  enabled          boolean NOT NULL DEFAULT false,
  severity         text NOT NULL CHECK (severity IN ('attention', 'urgent')),
  threshold        interval,
  updated_by       uuid REFERENCES app_user (id),
  updated_at       timestamptz NOT NULL
);

CREATE TABLE notification (
  id               uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  recipient_user_id uuid NOT NULL REFERENCES app_user (id),
  kind             text NOT NULL,
  payload          jsonb NOT NULL,
  source_event_id  uuid,
  created_at       timestamptz NOT NULL,
  read_at          timestamptz
);

CREATE TABLE audit_event (
  id             uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  actor_user_id  uuid REFERENCES app_user (id),
  membership_id  uuid REFERENCES membership (id),
  action         text NOT NULL,
  entity_type    text NOT NULL,
  entity_id      uuid NOT NULL,
  at             timestamptz NOT NULL,
  data           jsonb NOT NULL
);

CREATE TABLE outbox_event (
  id              uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  event_name      text NOT NULL,
  aggregate_type  text NOT NULL,
  aggregate_id    uuid NOT NULL,
  payload         jsonb NOT NULL,
  occurred_at     timestamptz NOT NULL,
  published_at    timestamptz
);

CREATE INDEX outbox_unpublished_idx
  ON outbox_event (occurred_at) WHERE published_at IS NULL;

CREATE TABLE command_idempotency (
  idempotency_key  text NOT NULL,
  actor_user_id    uuid NOT NULL REFERENCES app_user (id),
  command          text NOT NULL,
  request_hash     text NOT NULL,
  http_status      integer NOT NULL,
  response_body    jsonb NOT NULL,
  created_at       timestamptz NOT NULL,
  PRIMARY KEY (actor_user_id, idempotency_key)
);
```

Application database roles have no `DELETE` on `audit_event` or `outbox_event`.

`payment.tax_cents` stays null until tax is specified. `OPEN:` GST/HST place of supply. The payment worker must not invent a tax rate. It leaves `tax_cents` null.

`exception_rule.enabled` defaults false. A detector with a null `threshold` or `enabled = false` does not open exceptions. `OPEN:` the numeric thresholds. Seeds exist so operations can set them without a migration:

| kind | severity seed | threshold |
| --- | --- | --- |
| `pickup_delay` | urgent | `OPEN:` |
| `delivery_delay` | urgent | `OPEN:` |
| `unexpected_stop` | urgent | `OPEN:` |
| `missing_pod` | attention | `OPEN:` |
| `tracking_paused` | attention | none (event-driven) |
| `assignment_needs_replacement` | urgent | none (event-driven) |
| `assignment_eligibility_failed` | urgent | none (event-driven) |
| `payment_overdue` | attention | `OPEN:` and disabled until payments post |
| `document_expired` | attention | none (date comparison) |
| `reported_problem` | attention | none (human report) |

GPS display staleness is a separate setting, `gps.stale_after` (`interval`, null until set). It is not an exception by itself. `OPEN-DEFAULT:` 3 minutes, only after operations confirm it.

`OPEN:` retention for GPS history, documents, notifications, and audit. Until set, jobs do not delete those rows.

### 2.4 Relationship rules

```
organization 1—* membership *—1 app_user
organization(store) 1—* store_site
organization(carrier) 1—* driver
organization(carrier) 1—* vehicle
store organization 1—* freight_request
freight_request 1—* bid
freight_request 1—0..1 accepted bid          (partial unique)
freight_request 1—0..1 confirmed assignment  (partial unique)
bid 1—0..1 assignment
assignment 1—1 shipment
shipment 1—* delivery_event
shipment 1—* location_update
shipment 1—0..1 shipment_location_current
shipment 1—* exception
assignment 1—* payment   (at most one row per direction)
```

---

## 3. State transitions

Transitions are pure. They take the current record and a command keyword. They return the new status or an error. They do not read the clock or the database. Guards run in the command, before the transition, with an explicit `now` and actor.

```clojure
(ns yyc.domain.transition
  "Shared result shape for every transition function.")

(defn ok [status]
  {:status status})

(defn illegal [from command]
  {:error :illegal-transition :from from :command command})
```

Command order inside one database transaction:

1. Resolve idempotency. Same actor + key + same request hash returns the stored response. Same key + different hash returns `409 idempotency-key-reused`.
2. Authorize the actor for this command and this resource.
3. Lock the aggregate row with `SELECT … FOR UPDATE`.
4. Run guards.
5. Run the pure transition.
6. Update the aggregate `version` by 1. The client sends `expectedVersion`. Mismatch returns `409 conflict` and writes nothing.
7. Insert `audit_event` and `outbox_event` in the same transaction.
8. Commit. Redis and WebSocket publish happen after commit, from the outbox dispatcher.

### 3.1 FreightRequest

```clojure
(ns yyc.freight.transitions)

(def commands
  {[:draft :publish]          :open
   [:open :accept-bid]        :award-pending
   [:award-pending :confirm]  :awarded
   [:award-pending :refuse]   :open
   [:awarded :reopen]         :open
   [:draft :cancel]           :cancelled
   [:open :cancel]            :cancelled
   [:award-pending :cancel]   :cancelled
   [:open :expire]            :expired
   [:award-pending :expire]   :expired})

(defn transition [request command]
  (if-let [to (get commands [(:status request) command])]
    {:status to}
    {:error :illegal-transition :from (:status request) :command command}))
```

| Command | Actor | Guards |
| --- | --- | --- |
| `:publish` | broker dispatcher or admin | `submitted_at` is set. Pickup window end is still in the future. |
| `:accept-bid` | store owner of this request | Request is `open`. Bid is on this request and is `submitted` or `updated`. Bid driver is eligible. |
| `:confirm` | broker dispatcher or admin | Request is `award_pending`. `accepted_bid_id` equals the bid in the command. Eligibility passes again. Fee rule is configured. |
| `:refuse` | broker dispatcher or admin | Request is `award_pending`. |
| `:reopen` | broker dispatcher or admin | Request is `awarded`. The confirmed assignment is now `cancelled` or `failed`. Shipment is not `completed`. |
| `:cancel` | store owner on `draft`, `open`, `award_pending`. Broker on those same states. | Awarded requests use assignment cancel, not this command. |
| `:expire` | system worker | `expires_at` is not null and `expires_at <= now`. |

`accept-bid` sets `accepted_bid_id` and the bid status to `accepted` in the same transaction. It does not insert an assignment or a shipment. It does not reject the other bids. While the request is `award_pending`, bid submit, revise, and withdraw are rejected.

`refuse` clears `accepted_bid_id` and releases that bid to `submitted` when `revision = 1`, otherwise to `updated`.

`reopen` also clears `accepted_bid_id` in the same update. The check constraint requires a null accepted bid whenever the status is not `award_pending` or `awarded`.

`confirm` is specified in section 3.3. It is the only command that creates an assignment.

Store accept and broker confirm are different commits. A crash between them leaves `award_pending` and zero assignment rows.

`OPEN:` cancellation fees. v1 records no fee on cancel.

### 3.2 Bid

Live statuses are `submitted` and `updated`. Only live bids can be accepted.

```clojure
(ns yyc.bidding.transitions)

(def live? #{:submitted :updated})

(def commands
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
   [:accepted :release]   :submitted   ;; command fn overrides to :updated when revision > 1
   [:rejected :rebid]     :submitted
   [:expired :rebid]      :submitted})

(defn transition [bid command]
  (if-let [to (get commands [(:status bid) command])]
    {:status to}
    {:error :illegal-transition :from (:status bid) :command command}))
```

| Command | Actor | Guards |
| --- | --- | --- |
| create (`submitted`) | driver | Request is `open`. Caller is an eligible driver. One row per `(freight_request_id, driver_id)`. |
| `:revise` | that driver | Request is `open`. New `amount_cents > 0`. `revision` increases by 1. |
| `:withdraw` | that driver | Request is `open`. |
| `:accept` | store owner, via freight command | See freight `:accept-bid`. |
| `:reject` | system, inside confirm | Every live bid other than the accepted bid. |
| `:expire` | system worker | `expires_at <= now`. |
| `:release` | system, inside refuse | Returns the accepted bid to a live status. |
| `:rebid` | that driver | Request is `open` again after `:reopen`. Inserts no second row. Same unique key. |

Other drivers never receive bid payloads for a request they do not own. A driver reads only their own bid.

`OPEN:` whether a withdrawn bid may be rebid. v1 does not offer that command. The driver row stays `withdrawn` for that request.

### 3.3 Assignment

The assignment row does not exist before a successful confirm.

```clojure
(ns yyc.dispatch.transitions)

(def commands
  {[:confirmed :cancel] :cancelled
   [:confirmed :fail]   :failed})

(defn transition [assignment command]
  (if-let [to (get commands [(:status assignment) command])]
    {:status to}
    {:error :illegal-transition :from (:status assignment) :command command}))
```

`confirm-assignment` transaction, in this order, on the locked freight request:

1. Status is `award_pending`, version matches, `accepted_bid_id` is the command's bid.
2. Bid status is `accepted`.
3. Eligibility runs again. On failure: write audit, write outbox `assignment.eligibility-failed`, open exception `assignment_eligibility_failed`, commit. No assignment row. Request stays `award_pending`.
4. Fee rule is loaded. If none is configured, abort with `422 fee-rule-unconfigured`. Write nothing.
5. Insert `assignment` with status `confirmed` and the snapshot: `carrier_amount_cents` from the bid, `fee_cents` from the rule, `store_amount_cents` as their sum, `fee_rule_id` as the rule that ran.
6. Insert `shipment` with `operational_status = awaiting_pickup`, `tracking_active = false`.
7. Set the request to `awarded`.
8. Reject every other live bid on the request.
9. Insert `delivery_event` `shipment.created`, audit, and outbox `assignment.confirmed` plus `shipment.created`.

The broker cannot send a different bid id than `accepted_bid_id`. `OPEN:` a future override command. v1 has no such command.

| Command | Actor | Guards |
| --- | --- | --- |
| `:cancel` | broker, or the assigned driver | Shipment `operational_status` is `awaiting_pickup` or `at_pickup`, and `closed_as` is null. |
| `:fail` | broker | Shipment is before `delivered`, and `closed_as` is null. Used for breakdown or an unusable assignment after pickup has started. |

Cancel and fail, in the same transaction: set assignment status, set shipment `closed_as = cancelled` and `tracking_active = false`, leave `operational_status` unchanged, write the delivery event. Driver cancel and broker `:fail` also open `assignment_needs_replacement`. They do not reopen the freight request. The broker uses `:reopen` for that.

Snapshot columns are not updated after insert.

### 3.4 Shipment

```clojure
(ns yyc.shipment.transitions)

(def progress
  {[:awaiting-pickup :arrive-pickup]   :at-pickup
   [:at-pickup :confirm-pickup]        :picked-up
   [:picked-up :start-transit]         :in-transit
   [:in-transit :arrive-delivery]      :at-delivery
   [:at-delivery :submit-pod]          :delivered
   [:delivered :verify]                :completed})

(defn transition [shipment command]
  (cond
    (some? (:closed-as shipment))
    {:error :illegal-transition :from (:operational-status shipment) :command command}

    :else
    (if-let [to (get progress [(:operational-status shipment) command])]
      {:operational-status to}
      {:error :illegal-transition :from (:operational-status shipment) :command command})))
```

| Command | Actor | Effect besides status |
| --- | --- | --- |
| `:start-tracking` | assigned driver | No status change. Sets `tracking_active` true and `tracking_started_at` if null. Legal while `closed_as` is null and status is before `delivered`. |
| `:stop-tracking` | assigned driver | No status change. Sets `tracking_active` false. Legal in the same window. Opens `tracking_paused` when the rule is enabled. |
| `:arrive-pickup` | assigned driver | Progress only. |
| `:confirm-pickup` | assigned driver | Progress only. |
| `:start-transit` | assigned driver | Progress only. |
| `:arrive-delivery` | assigned driver | Progress only. |
| `:submit-pod` | assigned driver | Requires a `proof_of_delivery` document id owned by this shipment. Sets `pod_document_id`, `delivered_at`, and forces tracking off. |
| `:verify` | broker dispatcher or admin | Sets `verified_by` and `verified_at`. Emits `shipment.completed` with the frozen amounts. Does not insert `payment` rows. |

Tracking commands are pure over the boolean, separate from `progress`:

```clojure
(defn tracking-transition [shipment command]
  (cond
    (or (some? (:closed-as shipment))
        (#{:delivered :completed} (:operational-status shipment)))
    {:error :illegal-transition :from (:operational-status shipment) :command command}

    (= command :start-tracking) {:tracking-active true}
    (= command :stop-tracking)  {:tracking-active false}
    :else {:error :illegal-transition :from (:operational-status shipment) :command command}))
```

A store user has no shipment progress command and no tracking command.

`OPEN:` store dispute after verify. v1 has no dispute transition. `completed` is terminal.

### 3.5 Eligibility

```clojure
(ns yyc.bidding.eligibility)

(defn eligible?
  "Pure. `active-assignment?` is precomputed by the query side."
  [{:keys [driver carrier vehicle request documents now active-assignment?]}]
  (and (= :active (:status driver))
       (= :active (:status carrier))
       (= :active (:status vehicle))
       (= (:carrier-organization-id driver)
          (:carrier-organization-id vehicle))
       (= (get-in request [:vehicle-requirements :equipment-type])
          (:equipment-type vehicle))
       (every? #(or (nil? (:expires-on %))
                    (not (.before (:expires-on %) now)))
               documents)
       (not active-assignment?)))
```

`active-assignment?` is true when this driver has an assignment in `confirmed` whose shipment has `closed_as` null and `operational_status` other than `completed`.

Required document types for eligibility: `identity`, `carrier_authority`, `insurance`, `vehicle_registration`. A missing type fails eligibility. An expired document fails eligibility and, when the rule is enabled, opens `document_expired`. It does not cancel a confirmed assignment.

---

## 4. HTTP and live APIs

Base path: `/api/v1`. JSON object keys are camelCase on the wire. Namespace code uses kebab-case keywords. The HTTP edge converts both ways.

Authentication: `Authorization: Bearer <jwt>`. The token carries `sub` (user id) and `membership_id`. A disabled user or membership is `401`.

Mutating commands require `Idempotency-Key` and `expectedVersion` where the resource already exists.

Error body:

```json
{ "error": { "code": "conflict", "message": "Version mismatch.", "details": {} } }
```

| HTTP | code | When |
| --- | --- | --- |
| 400 | `validation` | Malformed body |
| 401 | `unauthenticated` | Missing or bad token |
| 403 | `forbidden` | Actor is real and the resource is in their scope, but the role cannot run the command |
| 404 | `not-found` | Unknown id, or the resource is outside the actor's organization scope |
| 409 | `conflict` | Version mismatch or lost a uniqueness race |
| 409 | `idempotency-key-reused` | Same key, different body |
| 422 | `illegal-transition` | Command is illegal for this status |
| 422 | `eligibility-failed` | Publish or bid guard failed eligibility. Confirm keeps the request pending and uses the exception path instead of this code |
| 422 | `fee-rule-unconfigured` | Confirm and no fee rule |

A store that guesses another store's shipment id receives `404`, including location, documents, and WebSocket subscribe. The same rule applies to a driver guessing another driver's bid.

### 4.1 Freight requests

`POST /api/v1/freight-requests` — `store_owner`, `store_staff`. Creates `draft`.

```json
{
  "cargoDescription": "Produce",
  "quantity": "12",
  "quantityUnit": "pallet",
  "weightKg": "4800",
  "vehicleRequirements": { "equipmentType": "reefer" },
  "instructions": "Dock 4",
  "pickup": {
    "address": "123 4 Ave SW, Calgary",
    "lat": 51.0447, "lng": -114.0719, "timezone": "America/Edmonton",
    "windowStart": "2026-12-15T15:00:00Z",
    "windowEnd": "2026-12-15T17:00:00Z"
  },
  "delivery": {
    "address": "1 Warehouse Rd, Airdrie",
    "lat": 51.2917, "lng": -114.0147, "timezone": "America/Edmonton",
    "windowStart": "2026-12-15T19:00:00Z",
    "windowEnd": "2026-12-15T22:00:00Z"
  }
}
```

Response `201`:

```json
{
  "id": "uuid",
  "status": "draft",
  "version": 0,
  "storeOrganizationId": "uuid",
  "submittedAt": null,
  "acceptedBidId": null
}
```

| Method and path | Actor | Result |
| --- | --- | --- |
| `PATCH /api/v1/freight-requests/{id}` | store owner or staff | Updates a `draft`. Same body fields. |
| `POST /api/v1/freight-requests/{id}/submission` | store owner or staff | Sets `submitted_at`. Status stays `draft`. |
| `POST /api/v1/freight-requests/{id}/publication` | broker | `draft` → `open`. |
| `POST /api/v1/freight-requests/{id}/cancellation` | store owner or broker | See transition table. |
| `POST /api/v1/freight-requests/{id}/bid-acceptance` | store owner | Body `{ "bidId", "expectedVersion" }`. `open` → `award_pending`. |
| `POST /api/v1/freight-requests/{id}/assignment-confirmation` | broker | Body `{ "bidId", "expectedVersion" }`. |
| `POST /api/v1/freight-requests/{id}/assignment-refusal` | broker | `award_pending` → `open`. |
| `POST /api/v1/freight-requests/{id}/reopening` | broker | `awarded` → `open` under the reopen guards. |
| `GET /api/v1/freight-requests/{id}` | store of that request, broker, driver only when status is `open` and the driver is eligible | |
| `GET /api/v1/freight-requests?status=&cursor=&limit=` | store: own org. broker: all. driver: use `/loads` instead | `limit` default 50, max 200 |

Driver list of biddable work:

`GET /api/v1/loads` — eligible `open` requests. The payload has no bid amounts from any driver, including the caller. The caller's own bid id is returned as `myBidId` or null.

### 4.2 Bids

`POST /api/v1/freight-requests/{id}/bids` — driver.

```json
{ "amountCents": 185000, "vehicleId": "uuid" }
```

Response `201`: `{ "id", "status": "submitted", "revision": 1, "amountCents": 185000, "currency": "CAD" }`.

| Method and path | Actor | Result |
| --- | --- | --- |
| `PATCH /api/v1/bids/{id}` | owning driver | Body `{ "amountCents" }`. Status becomes `updated`. |
| `POST /api/v1/bids/{id}/withdrawal` | owning driver | |
| `POST /api/v1/bids/{id}/rebid` | owning driver | Only from `rejected` or `expired`, and only when the request is `open`. |
| `GET /api/v1/bids/{id}` | owning driver, the request's store, broker | |
| `GET /api/v1/freight-requests/{id}/bids` | that store, and broker | Drivers receive `404` for this collection. |

### 4.3 Assignments

| Method and path | Actor | Result |
| --- | --- | --- |
| `GET /api/v1/assignments/{id}` | broker, the store org, the carrier org, the assigned driver | |
| `POST /api/v1/assignments/{id}/cancellation` | broker or assigned driver | Guarded by shipment status. |
| `POST /api/v1/assignments/{id}/failure` | broker | |

Confirmation response `201`:

```json
{
  "assignment": {
    "id": "uuid",
    "status": "confirmed",
    "freightRequestId": "uuid",
    "bidId": "uuid",
    "shipmentId": "uuid",
    "carrierAmountCents": 185000,
    "feeCents": 15000,
    "storeAmountCents": 200000,
    "currency": "CAD",
    "feeRuleId": "uuid-or-code"
  },
  "shipment": {
    "id": "uuid",
    "operationalStatus": "awaiting_pickup",
    "closedAs": null,
    "trackingActive": false,
    "version": 0
  },
  "freightRequest": { "id": "uuid", "status": "awarded", "version": 4 }
}
```

`feeCents` in the example is illustrative. The configured rule produces the real number.

### 4.4 Shipments

| Method and path | Actor | Body |
| --- | --- | --- |
| `GET /api/v1/shipments?cursor=&limit=` | broker: all. store: own org. driver: own assignments | |
| `GET /api/v1/shipments/{id}` | broker, owning store, assigned driver, assigned carrier | |
| `POST /api/v1/shipments/{id}/tracking/start` | assigned driver | `{ "expectedVersion" }` |
| `POST /api/v1/shipments/{id}/tracking/stop` | assigned driver | `{ "expectedVersion" }` |
| `POST /api/v1/shipments/{id}/arrival-at-pickup` | assigned driver | `{ "expectedVersion" }` |
| `POST /api/v1/shipments/{id}/pickup-confirmation` | assigned driver | `{ "expectedVersion" }` |
| `POST /api/v1/shipments/{id}/transit-start` | assigned driver | `{ "expectedVersion" }` |
| `POST /api/v1/shipments/{id}/arrival-at-delivery` | assigned driver | `{ "expectedVersion" }` |
| `POST /api/v1/shipments/{id}/proof-of-delivery` | assigned driver | `{ "expectedVersion", "documentId" }` |
| `POST /api/v1/shipments/{id}/verification` | broker | `{ "expectedVersion" }` |

Shipment response always includes:

```json
{
  "id": "uuid",
  "assignmentId": "uuid",
  "freightRequestId": "uuid",
  "storeOrganizationId": "uuid",
  "driverId": "uuid",
  "operationalStatus": "in_transit",
  "closedAs": null,
  "trackingActive": true,
  "version": 6,
  "openExceptionCount": 1
}
```

`GET /api/v1/shipments/{id}/eta` returns `{ "estimatedArrival": null, "computedAt": null, "source": "unconfigured" }` until a routing provider exists. `OPEN:` truck-routing vendor. The store client does not compute the authoritative ETA.

### 4.5 GPS

`POST /api/v1/gps/locations` — role `driver` only. Broker and store tokens receive `403`.

```json
{
  "shipmentId": "uuid",
  "points": [
    {
      "idempotencyKey": "device-seq-1001",
      "recordedAt": "2026-12-15T16:04:11Z",
      "lat": 51.05,
      "lng": -114.07,
      "accuracyM": 8,
      "speedMps": 12.4,
      "headingDeg": 90
    }
  ]
}
```

`OPEN-DEFAULT:` at most 50 points per call. `OPEN-DEFAULT:` reject a point whose `recordedAt` is more than 2 minutes ahead of server `now`, or more than 24 hours behind. Dropped or rejected points are not inactivity. Inactivity reads accepted fixes only.

Response `202`:

```json
{ "accepted": 1, "duplicates": 0, "rejected": [] }
```

| Method and path | Actor |
| --- | --- |
| `GET /api/v1/shipments/{id}/location` | broker, owning store, assigned driver |
| `GET /api/v1/shipments/{id}/location/history?from=&to=` | same |

Current location response:

```json
{
  "shipmentId": "uuid",
  "freshness": "live",
  "recordedAt": "2026-12-15T16:04:11Z",
  "lat": 51.05,
  "lng": -114.07,
  "accuracyM": 8,
  "speedMps": 12.4,
  "headingDeg": 90
}
```

`freshness` is `none`, `live`, `stale`, or `last_known`. See section 8.

`GET /api/v1/fleet/locations` — broker only. One current pointer per shipment that is on the fleet map (section 8).

### 4.6 Exceptions and the broker home

| Method and path | Actor |
| --- | --- |
| `GET /api/v1/exceptions?status=open` | broker: all. store: rows with their `store_organization_id`. driver: rows for their shipments |
| `POST /api/v1/exceptions/{id}/acknowledgement` | broker. Body `{ "expectedVersion" }` is not used. Status `open` → `acknowledged`. |
| `POST /api/v1/exceptions/{id}/resolution` | broker. Body `{ "resolution" }`. Status must be `acknowledged`. |
| `POST /api/v1/exceptions` | store owner or assigned driver. Kind is only `reported_problem`. Body `{ "shipmentId", "description" }`. |
| `GET /api/v1/broker/attention` | broker |

Attention is the home screen. It is a read model, not a new aggregate.

```json
{
  "items": [
    {
      "kind": "exception",
      "severity": "urgent",
      "exceptionId": "uuid",
      "exceptionKind": "delivery_delay",
      "shipmentId": "uuid",
      "detectedAt": "2026-12-15T18:02:00Z",
      "title": "Delivery delay"
    },
    {
      "kind": "award_pending",
      "severity": "attention",
      "freightRequestId": "uuid",
      "acceptedBidId": "uuid",
      "detectedAt": "2026-12-15T17:40:00Z",
      "title": "Assignment needs approval"
    },
    {
      "kind": "pod_awaiting_verification",
      "severity": "attention",
      "shipmentId": "uuid",
      "detectedAt": "2026-12-15T19:10:00Z",
      "title": "Proof of delivery needs verification"
    }
  ]
}
```

Sources: open and acknowledged exceptions, requests in `award_pending`, shipments in `delivered`.

### 4.7 WebSocket

`GET /api/v1/ws` upgraded with the same bearer token.

Client frames:

```json
{ "type": "subscribe", "channel": "shipment", "shipmentId": "uuid" }
{ "type": "subscribe", "channel": "fleet" }
{ "type": "subscribe", "channel": "attention" }
{ "type": "unsubscribe", "channel": "shipment", "shipmentId": "uuid" }
```

Server frames:

```json
{ "type": "event", "channel": "shipment", "event": "location.updated", "payload": {} }
{ "type": "error", "code": "not-found" }
```

| Channel | Who may subscribe | Pushed events |
| --- | --- | --- |
| `shipment` | same actors as `GET /shipments/{id}` | `location.updated`, `shipment.status-changed` |
| `fleet` | broker | `location.updated` for fleet-map shipments |
| `attention` | broker | `exception.opened`, `exception.resolved`, and attention refresh after bid acceptance, confirm, refuse, and POD |

Subscribe uses the same scope function as the GET. A failed subscribe sends `not-found` or `forbidden` and sends no further frames for that channel.

SSE is not a v1 endpoint. Clients that cannot hold a socket poll `GET /broker/attention` and `GET /shipments/{id}/location`.

After a disconnect, the client loads current location from PostgreSQL. The socket is not a replay log.

---

## 5. Event catalog

Lifecycle commands write `outbox_event` in the same transaction as the aggregate change. A dispatcher publishes unpublished rows after commit, then sets `published_at`. Consumers are idempotent on `outbox_event.id`.

GPS points do not enter the outbox. A fix is inserted into `location_update` and upserted into `shipment_location_current` in one transaction. After commit the ingest process publishes Redis. If Redis is down, the fix remains in PostgreSQL and the next `GET` serves it. This split is deliberate. One outbox row per GPS fix will not be added.

Redis loss must not drop an assignment, bid, price, payment obligation, or the fact that a location was stored.

| Event | Producer | Consumers | Payload sketch |
| --- | --- | --- | --- |
| `freight-request.submitted` | freight | notification, audit projection | `{freightRequestId, storeOrganizationId}` |
| `freight-request.published` | freight | notification (eligible drivers), audit | `{freightRequestId}` |
| `freight-request.cancelled` | freight | notification, bidding (expire live bids) | `{freightRequestId, actorUserId}` |
| `freight-request.expired` | freight worker | bidding | `{freightRequestId}` |
| `freight-request.reopened` | dispatch | notification | `{freightRequestId}` |
| `bid.submitted` | bidding | notification (store, broker) | `{bidId, freightRequestId, driverId, amountCents}` |
| `bid.updated` | bidding | notification (store, broker) | `{bidId, amountCents, revision}` |
| `bid.withdrawn` | bidding | notification (store, broker) | `{bidId}` |
| `bid.accepted` | freight accept command | attention, notification (broker) | `{bidId, freightRequestId, amountCents}` |
| `bid.rejected` | dispatch confirm | notification (losing drivers) | `{bidId, freightRequestId, reason}` |
| `bid.expired` | bidding worker | notification | `{bidId}` |
| `assignment.eligibility-failed` | dispatch | exception engine, attention | `{freightRequestId, bidId, reasons[]}` |
| `assignment.refused` | dispatch | notification (store, driver), attention | `{freightRequestId, bidId}` |
| `assignment.confirmed` | dispatch | notification (store, driver), attention | `{assignmentId, shipmentId, snapshot}` |
| `assignment.cancelled` | dispatch | exception engine, GPS stop, notification | `{assignmentId, shipmentId, actorRole}` |
| `assignment.failed` | dispatch | exception engine, GPS stop, notification | `{assignmentId, shipmentId}` |
| `shipment.created` | dispatch | realtime | `{shipmentId, operationalStatus}` |
| `shipment.tracking-started` | shipment | realtime, exception engine | `{shipmentId, at}` |
| `shipment.tracking-stopped` | shipment | realtime, exception engine | `{shipmentId, at, cause}` |
| `shipment.arrived-pickup` | shipment | realtime, exception engine | `{shipmentId, at}` |
| `shipment.picked-up` | shipment | realtime, notification (store) | `{shipmentId, at}` |
| `shipment.transit-started` | shipment | realtime | `{shipmentId, at}` |
| `shipment.arrived-delivery` | shipment | realtime, notification (store) | `{shipmentId, at}` |
| `shipment.delivered` | shipment | attention, notification (broker) | `{shipmentId, documentId, at}` |
| `shipment.completed` | shipment | payment consumer, notification | `{shipmentId, assignmentId, carrierAmountCents, feeCents, storeAmountCents, currency}` |
| `shipment.cancelled` | dispatch | realtime, notification | `{shipmentId, operationalStatus}` |
| `exception.opened` | exception | attention websocket, notification | `{exceptionId, kind, severity, shipmentId}` |
| `exception.acknowledged` | exception | attention | `{exceptionId, actorUserId}` |
| `exception.resolved` | exception | attention | `{exceptionId, actorUserId}` |
| `payment.obligation-recorded` | payment consumer | finance read model | `{paymentId, assignmentId, direction, amountCents}` |
| `payment.posted` | payment, phase 3 | notification, exception engine | `{paymentId, assignmentId, direction}` |

`bid.*` payloads are delivered only to consumers that are allowed to see that bid. The notification consumer applies the same scope rules as GET. Losing-driver `bid.rejected` contains no competing prices.

`shipment.completed` is the settlement trigger. The payment consumer inserts `store_charge` and `carrier_payout` in status `obligation`, idempotent on `(assignment_id, direction)`, copying amounts from the event. It does not recompute the fee. Capture (`pending` / `posted`) is phase 3 and is a separate command.

Outbox payload for `assignment.confirmed` includes the snapshot so a consumer never reads a later, mutated price. The price columns are immutable anyway. The payload still carries them.

---

## 6. Exception detection

The engine consumes business events and a one-minute timer. It evaluates `exception_rule`. It inserts one `exception` row per `dedupe_key`. A repeated detection for an open or acknowledged row does not insert a second row.

| Source | Kind | Opens when | Severity seed | Responsible party | dedupe key |
| --- | --- | --- | --- | --- | --- |
| timer | `pickup_delay` | rule enabled, threshold set, `now > pickup_window_end + threshold`, shipment in `awaiting_pickup` or `at_pickup`, not closed | urgent | `broker_driver` | `pickup_delay:{shipmentId}` |
| timer | `delivery_delay` | rule enabled, threshold set, `now > delivery_window_end + threshold`, status before `delivered`, not closed | urgent | `broker_driver` | `delivery_delay:{shipmentId}` |
| timer | `unexpected_stop` | rule enabled, threshold set, tracking active, status in `picked_up` or `in_transit` or `at_pickup` or `awaiting_pickup`, latest accepted fix older than threshold, or speed below the rule's speed floor for that long | urgent | `broker` | `unexpected_stop:{shipmentId}:{windowStart}` |
| timer | `missing_pod` | rule enabled, threshold set, status `at_delivery`, `now > arrived_at + threshold` | attention | `broker_driver` | `missing_pod:{shipmentId}` |
| `shipment.tracking-stopped` with cause `driver` | `tracking_paused` | rule enabled, status before `delivered` | attention | `broker` | `tracking_paused:{shipmentId}:{eventId}` |
| `assignment.cancelled` by driver, or `assignment.failed` | `assignment_needs_replacement` | always on for this event | urgent | `broker` | `replacement:{assignmentId}` |
| `assignment.eligibility-failed` | `assignment_eligibility_failed` | always on for this event | urgent | `broker` | `eligibility:{freightRequestId}:{bidId}` |
| timer, phase 3 | `payment_overdue` | rule enabled and a `store_charge` is `obligation` or `pending` past threshold. Detector stays disabled until then | attention | `broker_store` | `payment_overdue:{paymentId}` |
| timer | `document_expired` | required eligibility document `expires_on < today` for an active driver | attention | `broker_carrier` | `document_expired:{documentId}` |
| `POST /exceptions` | `reported_problem` | store owner or assigned driver submitted a description | attention | `broker` | `reported:{shipmentId}:{eventId}` |

`unexpected_stop` speed floor is `OPEN:`. The column can be added to `exception_rule` as `speed_mps_max numeric` when the number is chosen. Until then the detector uses age of the latest fix only, and only if `threshold` is set.

Resolution is a broker action with a non-empty `resolution` string. The actor, time, and text are stored. Resolving an exception does not change shipment status.

---

## 7. Authorization matrix

```clojure
(ns yyc.authz.permissions)

(def broker-ops #{:broker_admin :broker_dispatcher})
(def broker-settings #{:broker_admin})
```

Scope helper, used by every query and subscribe:

```clojure
(defn same-store? [actor shipment-or-request]
  (and (= :store (:organization-type actor))
       (= (:organization-id actor)
          (:store-organization-id shipment-or-request))))

(defn assigned-driver? [actor shipment]
  (and (= :driver (:role actor))
       (= (:driver-id actor) (:driver-id shipment))))
```

| Action | broker_admin | broker_dispatcher | store_owner | store_staff | carrier_admin | driver |
| --- | --- | --- | --- | --- | --- | --- |
| Publish, confirm, refuse, reopen, fail assignment | yes | yes | | | | |
| Edit exception rules and fee rule records | yes | | | | | |
| Acknowledge and resolve exceptions | yes | yes | | | | |
| Verify POD | yes | yes | | | | |
| Fleet location and fleet socket | yes | yes | | | | |
| Create and edit own draft | | | yes | yes | | |
| Submit own draft | | | yes | yes | | |
| Accept bid on own request | | | yes | | | |
| Cancel own request before award | | | yes | | | |
| Read own request, bids, shipment, location | | | yes | yes | | |
| Report a problem on own shipment | | | yes | | | |
| Manage own carrier vehicles and documents | | | | | yes | |
| Read own carrier assignments | | | | | yes | |
| Submit, revise, withdraw, rebid own bid | | | | | | yes |
| Start and stop tracking, progress commands, POD | | | | | | assigned only |
| Report a problem on assigned shipment | | | | | | yes |
| Post GPS | | | | | | assigned and tracking on |

Empty cells are denied.

Concrete cases:

| # | Call | Result |
| --- | --- | --- |
| 1 | Store A `GET /shipments/{storeBShipment}` | `404` |
| 2 | Store A `GET /shipments/{storeBShipment}/location` | `404` |
| 3 | Store A WebSocket `subscribe shipment` for store B | error frame `not-found`, no events |
| 4 | Store A `subscribe fleet` | error frame `forbidden` |
| 5 | Store staff `POST …/bid-acceptance` | `403` |
| 6 | Store owner accept on a request in another org | `404` |
| 7 | Driver A `GET /bids/{driverBBid}` | `404` |
| 8 | Driver A `GET /freight-requests/{id}/bids` | `404` |
| 9 | Driver A `POST /gps/locations` for driver B's shipment | `404` |
| 10 | Driver A GPS while `tracking_active` is false | `422 illegal-transition` |
| 11 | Broker token `POST /gps/locations` | `403` |
| 12 | Store token `POST /gps/locations` | `403` |
| 13 | Broker `GET /fleet/locations` | `200` and only fleet-map shipments |
| 14 | Broker confirm with a bid id other than `accepted_bid_id` | `422 illegal-transition` |
| 15 | Two store owners accept two bids at once | one `200`, the other `409`. Partial unique index is the backstop |
| 16 | Two brokers confirm the same request at once | one `201`, the other `409`. Partial unique index on confirmed assignment |
| 17 | Driver progress command after `closed_as = cancelled` | `422 illegal-transition` |
| 18 | Carrier admin `POST /bids` | `403` unless that user also acts through a driver membership. v1 tokens carry one membership, so a carrier admin token cannot bid |

Document download URLs are signed by the backend after the same scope check as `GET /shipments/{id}` or the carrier document check. A raw object-storage URL is not given to the client.

---

## 8. GPS data flow and freshness

```
Driver App
  permission and fixes
        |
        v
POST /api/v1/gps/locations
  membership role = driver
  shipment.driver_id = actor.driver-id
  tracking_active = true
  closed_as is null
  status before delivered
        |
        v
PostgreSQL
  location_update  +  shipment_location_current
        |
        | after commit
        v
Redis pub/sub  ----> WebSocket
                       fleet     broker memberships
                       shipment  owning store, assigned driver, broker
```

Broker and store apps never request device GPS permission.

Fleet map membership: `closed_as` is null, `operational_status` is not `completed`, and `tracking_active` is true. A driver without a tracking shipment is absent.

```clojure
(ns yyc.gps.freshness)

(defn classify
  "threshold is a java.time.Duration from gps.stale_after.
   A fix is stale when recorded-at + threshold is before now.
   Returns :unconfigured when the setting is null."
  [fix now tracking-active? threshold]
  (cond
    (nil? threshold) :unconfigured
    (nil? fix) :none
    (not tracking-active?) :last-known
    (.isBefore (.plus (:recorded-at fix) threshold) now) :stale
    :else :live))
```

| freshness | Meaning for the map |
| --- | --- |
| `unconfigured` | Setting missing. Return the coordinates and this token. Do not label the truck live. |
| `none` | No accepted fix. |
| `live` | Tracking is on and `recorded_at + stale_after >= now`. |
| `stale` | Tracking is on and the latest fix is older than `stale_after`. Show the last coordinates with a stale marker. Do not invent a position. |
| `last_known` | Tracking is off and a fix exists. History remains authorized under the same scope. |

`GET` reads PostgreSQL `shipment_location_current`. Redis may cache that row. A cache miss reads PostgreSQL. The cache is never the source of a point PostgreSQL does not have.

History `GET` reads `location_update` ordered by `recorded_at`. The same scope function applies.

---

## 9. Clojure project structure

```
yyc-platform/
  deps.edn
  resources/migrations/          ;; ordered SQL
  src/yyc/
    system.clj                   ;; Integrant: db, redis, http, outbox worker
    config.clj
    clock.clj                    ;; protocol, so tests pass now
    http/
      routes.clj                 ;; Reitit. Verbs only. No transition tables.
      coerce.clj                 ;; camelCase JSON <-> kebab keywords
      middleware/auth.clj        ;; JWT -> actor map
      middleware/idempotency.clj
      middleware/errors.clj
    authz/
      permissions.clj            ;; pure allow?
      scope.clj                  ;; pure same-store? / 404 vs 403
    identity/
      queries.clj
    freight/
      transitions.clj            ;; pure
      commands.clj               ;; the only writer of freight_request
      queries.clj
    bidding/
      transitions.clj
      eligibility.clj
      commands.clj
      queries.clj
    dispatch/
      transitions.clj
      fee.clj                    ;; pure compute. Unconfigured rule returns error.
      commands.clj               ;; confirm, refuse, cancel, fail, reopen
    shipment/
      transitions.clj
      commands.clj
    gps/
      freshness.clj              ;; pure
      ingest.clj
      queries.clj
      stream.clj                 ;; Redis fanout after commit
    exception/
      rules.clj                  ;; pure: event or snapshot -> exception draft or nil
      engine.clj                 ;; inserts, dedupe
      commands.clj               ;; acknowledge, resolve, report
    document/
      commands.clj
      queries.clj
    payment/
      consumer.clj               ;; shipment.completed -> obligation rows
      commands.clj               ;; phase 3 capture
    notification/
      consumer.clj
    outbox/
      insert.clj
      dispatcher.clj
    audit/
      insert.clj
    ai/
      read.clj                   ;; queries only
      recommend.clj              ;; returns data. No jdbc writes.
    db/
      datasource.clj
  test/yyc/                      ;; mirrors src
```

Library default: Clojure, Integrant, Reitit, next.jdbc, a Redis client, and a JWT library. This stack is a recommendation. Swapping Integrant or Reitit does not change the namespace boundaries.

Writer rules:

- `yyc.freight.commands` is the only writer of `freight_request`, except the status update to `awarded` / back to `open` performed inside `yyc.dispatch.commands`.
- `yyc.dispatch.commands/confirm-assignment` is the only function that inserts `assignment` and `shipment` together.
- `yyc.shipment.commands` is the only writer of shipment progress and tracking flags.
- `yyc.payment.consumer` is the only inserter of `payment` obligation rows.
- `yyc.ai.*` has no write connection to those tables. Applying a recommendation in a later phase calls the same command a human calls and records the human actor on the audit row.

`yyc.dispatch.fee/compute` signature:

```clojure
(defn compute
  "Returns {:fee-cents n :fee-rule-id id} or {:error :fee-rule-unconfigured}.
   Must be pure. OPEN: the formula behind a configured rule."
  [rule carrier-amount-cents])
```

Actor map built at the edge:

```clojure
{:user-id #uuid "…"
 :membership-id #uuid "…"
 :organization-id #uuid "…"
 :organization-type :broker
 :role :broker_dispatcher
 :driver-id nil}
```

---

## 10. Testing requirements

Tests call pure functions with plain maps. Command tests run against PostgreSQL, not an in-memory substitute, so partial unique indexes and `FOR UPDATE` are real.

### 10.1 Domain unit tests

Every legal edge and every illegal edge in the four command tables, including:

- accept does not yield an assignment map
- confirm from any status other than `award_pending` is illegal
- shipment progress skips (`awaiting_pickup` + `:start-transit`) are illegal
- progress after `closed_as` is set is illegal
- `:verify` from `at_delivery` is illegal
- tracking start from `delivered` is illegal
- `eligible?` fails closed on a missing document type
- `classify` covers `none`, `live`, `stale`, `last-known`, `unconfigured`
- `compute` with no rule returns `:fee-rule-unconfigured` and does not return a percentage

### 10.2 Concurrency

Use two connections and a barrier.

| Case | Expected |
| --- | --- |
| Two accepts of different bids on one `open` request | One commit. The other `409` or a unique-index failure mapped to `409`. One bid `accepted`. Request `award_pending`. Zero assignment rows. |
| Accept and withdraw of the same bid | One commit. The loser sees `conflict` or `illegal-transition`. |
| Two confirms of the same `award_pending` request | One assignment. One shipment. The other `409`. |
| Confirm and refuse in parallel | One of them commits. The database never contains an assignment whose request is `open`. |
| Double submit of the same idempotency key and body | One row. Second call returns the stored response. |
| Same idempotency key, different body | `409 idempotency-key-reused`. |
| GPS duplicate `idempotencyKey` for one driver | One `location_update` row. Response counts a duplicate. |

### 10.3 Authorization

The eighteen cases in section 7 run as HTTP tests against the handlers with a real database. Add:

- a store cannot read another store's freight request, bid collection, document, or location history
- a driver token cannot subscribe to `fleet` or `attention`
- a confirmed snapshot's `carrier_amount_cents` is unchanged after a later fee-rule edit
- `shipment.completed` outbox payload amounts equal the assignment columns

### 10.4 Outbox and failure

- Force a throw after the aggregate update and before commit. The test asserts no aggregate change and no outbox row.
- Commit, then fail the dispatcher before `published_at` is set. Restart the dispatcher. Consumers observe one logical delivery (idempotent on event id).
- Roll back a GPS insert. Redis must not have been published. The test can use a fake publisher that records calls and is invoked only after commit.

### 10.5 What else is required before production use

| Area | Minimum |
| --- | --- |
| API | One happy-path test per command in section 4, asserting status codes and the response fields in this spec |
| Eligibility | Expired document blocks a new bid and does not cancel an existing confirmed assignment |
| Payment idempotency | Two deliveries of `shipment.completed` insert one row per direction |
| WebSocket | Store A does not receive a location frame for store B after a racey subscribe |
| E2E | Store create → broker publish → two private bids → store accept → broker confirm → start tracking → pickup → transit → POD → broker verify. Assert one assignment, frozen amounts, and tracking off at `delivered` |

---

## 11. Implementation roadmap

Each phase leaves the transition tables, scope checks, and outbox in place. Later phases add consumers. They do not fork a second writer.

| Phase | Build | Done when |
| --- | --- | --- |
| 1. Foundation | `identity`, `authz`, `freight`, `bidding`, `dispatch`, `shipment` progress through `delivered` and `verify`, outbox, audit, idempotency. Broker attention read model for `award_pending` and `pod_awaiting_verification`. Screens: dashboard counts, dispatch, bidding, stores, drivers and carriers. | Concurrency and authorization suites pass. Confirm writes one snapshot. AI and GPS are absent. |
| 2. Movement | `gps`, fleet and shipment sockets, `document`, `exception` engine and home list, notification consumer. | Driver ingest rejected for other roles. Store B cannot observe store A. Exceptions dedupe. |
| 3. Money and reports | `payment` consumer obligations, capture commands, invoices, overdue detector, reports. | Replay of `shipment.completed` does not double-insert. Tax stays null while GST/HST is open. |
| 4. AI | `yyc.ai` read and recommend. Human approval calls phase 1–3 commands. | A recommendation fixture cannot update a shipment, bid, payment, or status without a command call whose actor is the human. |

Broker UI order matches the phases. The home screen in phase 1 already lists award approvals and POD verification. GPS exceptions appear in phase 2. The home screen does not wait for phase 4.

---

## 12. Open decisions

Code stops at the error or the disabled rule. It does not fill these in.

| # | Decision | Current behavior until it is made |
| --- | --- | --- |
| 1 | Brokerage fee formula and who may edit it | `compute` returns `:fee-rule-unconfigured`. Confirm writes nothing. |
| 2 | Bid lifetime and request lifetime | Null `expires_at` skips the expiry worker. |
| 3 | Cancellation fees | Cancel writes no charge. |
| 4 | Broker approving a bid the store did not accept | No command. |
| 5 | Store dispute after verification | `completed` has no outbound transition. |
| 6 | Exception thresholds, inactivity speed floor, `gps.stale_after` | Detectors with null threshold or `enabled = false` do not fire. Freshness returns `unconfigured`. |
| 7 | Retention for GPS, documents, messages, audit | No purge job. |
| 8 | GST/HST | `tax_cents` stays null. Capture must not compute tax. |
| 9 | Domestic Canada only, or cross-border | Schema has no border fields. Do not add customs columns in passing. |
| 10 | One user, many memberships | Table allows many. Token carries one. Clients switch membership by a new token. |
| 11 | Vehicle requirements beyond `equipment_type` | Extra JSON keys are stored and ignored by `eligible?`. |
| 12 | Truck-routing vendor | ETA endpoint returns `source: unconfigured`. |
| 13 | GPS future-skew, max age, batch size, ingest rate | `OPEN-DEFAULT:` 2 minutes future, 24 hours past, 50 points. Rate-limit numbers are unset. A dropped request is not inactivity. |
| 14 | Rebid after withdraw | Not allowed in v1. |

Storage rules that are already decided: CAD, integer cents, UTC, IANA timezone on each stop, kilograms, one active broker organization, 404 outside scope, transactional outbox for lifecycle events, GPS fixes outside the outbox, AI unable to write aggregates.
