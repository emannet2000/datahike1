# YYC Platform 3 — Architecture Baseline

**Product:** YYC Trucking Brokerage Platform
**Operating context:** Calgary, Canada. v1 is a single brokerage, YYC, run as one broker organization.
**Status:** Fixed architecture for implementation. Refines Technical System Specification v1.0.
**Persona:** Flor is the example broker. The role is Broker. The product must not hard-code a person.

This document is the working architecture. Where it and TSS v1.0 disagree, this document wins. Items in [Open decisions](#13-open-decisions) are not implementation choices. Code must not invent them.

Illustrative shipment numbers and sample home-screen counts are not data requirements.

---

## 1. Design principle

The Broker App is an exception-driven, AI-assisted operating workspace with human control.

YYC detects and organizes exceptions. AI investigates and recommends. The broker reviews and approves consequential decisions. YYC executes only authorized actions. Every consequential action is stored in the audit history and emitted as a business event.

The broker home screen answers one question: what requires attention now. The Live Fleet Map and the Dispatch Board support that work. The map is not the whole Broker App.

Until the AI phase ships, detection is rule-based. The home screen still works without AI.

---

## 2. Three applications, one platform

One shared backend. Three workspaces. One business data model.

| App | Job | Map role |
| --- | --- | --- |
| Broker | Operate the brokerage: requests, pricing, drivers, stores, documents, money, exceptions | Fleet map of all active assigned trucks |
| Store Owner | Request freight, compare bids, manage own shipments, pay, track own freight | Shipment map of that store's assigned truck only |
| Driver | Find loads, bid, run assigned deliveries, navigate, send GPS, submit proof of delivery | Navigation map. This is the only GPS source |

All three apps may display maps. Only the Driver App requests device GPS permission and collects coordinates. Broker and Store receive location from the YYC backend. Frontend filtering is not the access control.

### Live map rules

- The fleet map shows trucks on active assigned shipments. A driver with no active assignment is not a fleet-map truck.
- The broker uses the map to see movement, stops, delays, route progress, and destinations, and to decide who to contact.
- The store map shows that store's assigned shipment, pickup and delivery progress, and a backend ETA.
- The driver sees pickup and delivery destinations and uses the map for navigation.
- The driver starts tracking for an authorized active assignment and stops it when the job is finished. Completion or cancellation also stops tracking.
- The backend accepts a location update only for the authenticated driver, on an assignment whose tracking is active.
- Broker visibility is all active shipments YYC operates. Store visibility is that store's own shipment. The same rules apply to live positions and retained history.

ETA is computed by the backend from the current fix, the truck route, and the delivery window. The store device does not calculate the authoritative ETA.

---

## 3. Broker workspace

Desktop navigation:

1. Dashboard — Operations Center (home)
2. Dispatch Board
3. Live Fleet Map
4. Bidding and Pricing
5. Stores
6. Drivers and Carriers
7. Finance
8. Documents
9. Communications
10. Reports
11. AI Assistant
12. Settings

Exception Management is the home screen's attention list, not a hidden side tool. The broker must not have to open every module to find problems.

| Module | Responsibility |
| --- | --- |
| Operations Dashboard | Active deliveries, pending bids, exceptions, work awaiting assignment, fees snapshot, daily summary |
| Dispatch Board | Review requests, publish loads, approve or refuse the store's selected bid, monitor lifecycle, reassign only after cancellation |
| Live Fleet Map | Active trucks, positions, routes, delayed or stopped trucks, destinations |
| Bidding and Pricing | Published requests, private bids, comparison, brokerage fee preview, broker approval |
| Stores | Store organizations, sites, shipment history, payments, communication |
| Drivers and Carriers | Profiles, vehicles, availability, documents, eligibility, performance |
| Finance | Store charges, carrier payouts, brokerage commission, balances, invoices, receipts |
| Documents | Bills of lading, delivery receipts, proof of delivery, carrier and vehicle documents, attachments |
| Communications | Store messages, driver messages, delivery notifications, announcements, history |
| Reports | Delivery performance, driver performance, store activity, revenue, trends |
| AI Assistant | Summaries, delay investigation, driver recommendations, pricing flags, dispatch recommendations, operational questions |
| Settings | Organization settings and exception thresholds |

Store and Driver workspaces stay within the modules in TSS v1.0. They do not gain broker fleet visibility.

---

## 4. Tenancy and identity

v1 has one broker organization: YYC. It has many store organizations and many carrier organizations.

| Concept | Rule |
| --- | --- |
| Organization | Type is `broker`, `store`, or `carrier` |
| Store site | A place belonging to a store organization. A freight request names sites or explicit addresses |
| User | Login identity |
| Membership | Links a user to one organization with a role |
| Driver | Operational profile for a user in one carrier organization |
| Vehicle | Truck attached to a carrier and usable by a driver |
| Carrier | The carrier organization is the contracting carrier. An owner-operator is a carrier organization with one driver |

Authorization is enforced in the backend on every read and write, including WebSocket subscriptions and document URLs.

v1 permissions that must exist as real checks: publish request, submit bid, accept bid, approve assignment, refuse assignment, cancel, view fleet location, view own shipment location, submit proof of delivery, verify proof of delivery, record payment.

A store user reads only that store organization's records and shipments tied to them. A carrier user reads that carrier's drivers, vehicles, bids, and assignments. The broker organization reads and operates across the stores and carriers on the platform.

---

## 5. Shared backend

Modular monolith. PostgreSQL is the only system of record. Redis may cache, hold ephemeral presence, and support realtime and workers. A committed business fact is written to PostgreSQL before any Redis publish or WebSocket send. Losing Redis must not lose an assignment, a bid, a price, a payment, or a location-visibility decision.

Services inside the monolith:

- Identity and authorization
- Freight
- Bidding
- Dispatch and assignment
- Shipments
- GPS and location
- Exceptions
- Documents
- Notifications
- Payments
- AI

Business events and audit events are different records.

- A business event is the outbox fact that something happened. Workers use it for notifications, exception evaluation, realtime, and later payments.
- An audit event is the immutable record of who performed an action, when, and on which entity.
- Application users cannot delete either record.

---

## 6. Business entities

These stay separate. They are stages, not alternate names for one record.

| Entity | Responsibility |
| --- | --- |
| Organization, Membership, Role, Permission, User | Identity, tenancy, authorization |
| Store site | Customer place |
| Driver, Vehicle | People and trucks that can be eligible |
| Freight Request | The store's ask. Not a bid, not a job |
| Freight Bid | One driver's private price offer |
| Assignment | The confirmed contract: parties, frozen price, fee, status |
| Shipment | The delivery operation created with the assignment |
| GPS Location | One driver fix for one active assignment |
| Shipment Event | Pickup, transit, arrival, and other operational facts |
| Document | File and metadata. Includes BOL, receipt, carrier, and vehicle files |
| Proof of Delivery | The driver's completion submission and the broker's verification decision |
| Exception | A problem that passed the rules and needs an owner |
| Invoice, Payment, Brokerage Fee | Money. The fee is also snapshotted on the assignment at confirmation |
| Notification | Alert or message delivery |
| Audit Event, Business Event | History and outbox |
| AI Recommendation | Advice. It does not change business records by itself |

v1 freight shape is one pickup, one delivery, one driver, and one power unit. One request has many bids, at most one store-accepted bid, and at most one confirmed assignment. Confirmation creates one shipment. Multi-stop, relay, and partial-load models require a specification change.

There is no Trip entity. The shipment is the trip.

### State sets

Freight Request: `draft`, `submitted`, `published`, `store_accepted`, `assigned`, `cancelled`, `expired`

Freight Bid: `submitted`, `withdrawn`, `accepted`, `rejected`, `expired`

Assignment: `confirmed`, `cancelled`, `failed`

Shipment: `assigned`, `en_route_to_pickup`, `picked_up`, `in_transit`, `arrived`, `pod_submitted`, `completed`, `cancelled`

Exception: `open`, `acknowledged`, `resolved`

Tracking is on only in `picked_up` and `in_transit`. Entering `completed` or `cancelled` turns tracking off.

### Commercial snapshot

The assignment stores the frozen commercial snapshot in CAD:

- carrier amount
- brokerage fee
- store amount
- the configured rule id used to compute the fee

The snapshot is copied by later invoices. It is not recalculated from a changed fee schedule. The original amounts are never edited in place.

The driver bid means the carrier's pay. The store amount is the carrier amount plus the brokerage fee. The fee formula itself is still an open decision. Confirmation must display the computed fee to the broker before approval.

---

## 7. Freight workflow and authority

1. A store user creates a freight request: pickup, delivery, cargo description, quantity, weight, vehicle requirements, pickup schedule, delivery requirements, instructions.
2. The broker reviews the request and publishes it. Eligible drivers can see it. Eligibility is a yes or no gate: active driver, active carrier, vehicle matches the request, required documents are unexpired, and the driver has no other active assignment.
3. An eligible driver submits a private bid. Other drivers cannot read competing bids. The store can read bids on its own request. The broker can read all bids on requests YYC operates. AI comparison uses only that same authorized set.
4. The store accepts one bid. That records the selection and moves the request to `store_accepted`. It does not create an assignment, does not freeze the fee, and does not start GPS.
5. The platform runs the eligibility check again. A failed check does not create an assignment. The broker sees the failure.
6. The broker approves or refuses that selected bid. The broker does not substitute a different bid at approval.
7. Approval writes the assignment and the shipment, freezes the snapshot, rejects every other bid, emits the business event, and notifies the store and the driver.
8. Refusal returns the request to `published` and clears the store selection. Nothing is frozen.
9. The driver runs the shipment: en route to pickup, pickup confirmed, in transit, arrived, proof of delivery submitted.
10. The broker verifies proof of delivery. Verification moves the shipment to `completed` and records the payment obligation. It does not, by itself, move money.
11. Payment execution happens in the finance phase, against the frozen snapshot, and only after completion unless a later specification adds an earlier settlement product.

Two users accepting different bids is a conflict. One request can hold only one accepted bid. The database constraint is the control.

One freight request can have only one `confirmed` assignment.

Reassignment is a new assignment after the current assignment is `cancelled` or `failed`. The old snapshot remains. The replacement has its own bid, approval, and snapshot.

The broker's Dispatch Board actions for this workflow are publish, approve, refuse, and reassign after cancellation. They are not a second, silent pricing path.

---

## 8. GPS data flow

```
Driver App
  device permission and fixes
        |
        v
GPS API
  authenticate driver, active assignment, tracking status
        |
        v
PostgreSQL location history
        |
        +--> Redis / WebSocket fanout
                |
                +--> Broker map: all active YYC shipments
                +--> Store map: that store's shipment
```

A fix stores driver, assignment, shipment, coordinates, timestamp, and accuracy. Old fixes stay in history. The map marks a fix stale using the configured stale threshold. A stale flag does not invent a new position.

---

## 9. Exceptions

Not every event becomes an exception. A configurable rule with a threshold and a severity decides. Rules are data, so operations can tune them without a schema change.

| Trigger | Exception | Responsible party |
| --- | --- | --- |
| Driver cancels | Assignment needs replacement | Broker |
| Pickup window passed | Pickup delay | Broker and driver |
| Tracking on and movement below the inactivity threshold | Unexpected stop | Broker |
| Delivery window passed | Delivery delay | Broker and driver |
| Completed arrival without proof of delivery inside the waiting threshold | Missing proof of delivery | Broker and driver |
| Store payment past due | Payment overdue | Broker and store. Finance phase supplies the data |
| Required carrier or vehicle document expired | Eligibility hold | Broker and carrier |
| Store or driver reports a problem | Reported problem | Broker |

Each exception stores id, related entity, severity, description, detection time, responsible party, status, and resolution. Acknowledgement and resolution are authorized broker actions and are audited.

Payment-overdue rules stay inactive until payments exist. Expired-document rules affect new eligibility immediately. They do not silently cancel a confirmed assignment. They open an exception.

The home screen lists open exceptions and other attention items, including bids the store has accepted that still need broker approval, and proof of delivery waiting for verification.

---

## 10. AI boundary

AI is a separate intelligence layer. It reads verified business data. It writes recommendations. It does not write freight, bids, assignments, shipments, prices, payments, identities, or delivery completion.

| Task | AI | Business system |
| --- | --- | --- |
| Delayed deliveries | Investigates | Holds actual shipment status |
| Driver suggestions | Recommends | Checks eligibility |
| Bid comparison | Analyzes the authorized bid set | Store accepts, broker approves |
| Unusual pricing | Flags | Fee rule and snapshot |
| Reassignment | Suggests | Cancel plus a new approved assignment |
| Daily summary | Drafts | Supplies the figures |
| Payments and delivery completion | No autonomous action | Human authorization, then the normal command |

Applying a recommendation in a later phase calls the same command a person would call, and stores the human authorization on the audit event.

---

## 11. Reliability

The platform prevents duplicate assignments, duplicate payments, cross-organization reads, illegal state jumps, lost committed events, and completion without verification.

Use a database transaction for any command that changes more than one of request, bid, assignment, and shipment. Use an idempotency key on submit bid, accept bid, approve assignment, refuse assignment, cancel, pickup, start transit, submit proof of delivery, verify proof of delivery, and every payment command. Use the transactional outbox for business events.

WebSocket subscriptions use the same resource authorization as the read API. After a disconnect, the client reloads current location from PostgreSQL.

---

## 12. Implementation order

Build the backend in this order. Do not skip the snapshot, the state rules, or the outbox in order to draw screens.

| Order | Component | Notes |
| --- | --- | --- |
| 1 | Identity, organizations, permissions | Three apps, one broker org |
| 2 | Shared entities and state transitions | Including assignment snapshot fields |
| 3 | Freight requests | Store create, broker publish |
| 4 | Bidding | Private bids, store acceptance |
| 5 | Assignment | Broker approve or refuse |
| 6 | Shipment lifecycle | Through verified completion |
| 7 | GPS and live maps | After shipments exist |
| 8 | Exception engine and broker home | Rules, not AI |
| 9 | Documents and proof of delivery | Verification completes the shipment |
| 10 | Notifications and communication | Can start as outbox consumers earlier |
| 11 | Payments, invoices, reports | Obligations may be recorded at verification. Money movement waits |
| 12 | AI assistant | Recommendations only |

Broker screens follow the same order. Phase 1 screens are Dashboard counts that do not need GPS, Dispatch Board, Bidding, Stores, and Drivers and Carriers. Phase 2 adds Live Fleet Map, Documents, and Communications. Phase 3 adds Finance and Reports. Phase 4 adds the AI Assistant.

---

## 13. Open decisions

These remain unspecified. A later specification update has to set them before the related code is written.

1. Brokerage fee formula: percent, flat, or per-organization contract. Who can change the schedule.
2. Bid withdrawal, bid replacement, and bid expiry.
3. Store cancellation and broker cancellation: legal states, effect on the request, and whether any fee is charged.
4. Whether the broker may ever approve a bid the store did not select.
5. Store dispute after the broker verifies proof of delivery.
6. Numeric exception thresholds and the stale-GPS threshold. Retention period for GPS, documents, messages, and audit.
7. GST/HST treatment, before invoices are built.
8. Domestic Canada only, or cross-border freight.
9. Whether one user may hold memberships in more than one organization.
10. Structured vehicle-requirement vocabulary beyond free text.

Baseline assumptions until that update, so schema types stay stable: amounts in CAD, timestamps in UTC, an IANA timezone on each stop, weight in kilograms. These are storage rules, not the unresolved fee formula.

---

## 14. What changed from TSS v1.0

- Live map roles are fixed: broker fleet, store own shipment, driver as the only GPS collector.
- The broker home is exception-driven. The map supports dispatch. It does not replace it.
- v1 tenancy is one YYC broker organization plus many store and carrier organizations.
- Store acceptance and broker approval are both required. Approval is the act that creates the assignment, the shipment, and the frozen snapshot.
- The driver bid is the carrier amount. The store pays that amount plus the brokerage fee.
- The broker verifies proof of delivery. Verification records the payment obligation and completes the shipment.
- Reassignment replaces a cancelled or failed assignment. It does not edit the frozen snapshot.
- Exception creation is rule-based and configurable.
- Business events and audit events are both required and are not the same record.
- AI remains advisory. The home screen does not wait for AI.
