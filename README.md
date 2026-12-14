# YYC Brokerage

Calgary freight brokerage. One Clojure service stores the workflow in Datahike. Three browser apps share that service: broker at `/`, store at `/store`, driver at `/driver`.

## Run

```bash
clojure -M:test
clojure -M:cljs release broker store driver
clojure -M:run
```

The service listens on port 8080. The database file is `.data/yyc`. Uploaded files stay in `.data/files`. Set `PORT`, `YYC_DB_PATH`, `YYC_STORAGE_PATH`, and `YYC_JWT_SECRET` to override the defaults.

Demo password for every seeded user: `yyc-demo`

| Email | Membership |
| --- | --- |
| flor@yyc.example | broker admin |
| ned@yyc.example | broker dispatcher |
| ada@market.example | store owner, Market Fresh |
| mia@market.example | store staff |
| sam@northline.example | driver, eligible |
| kai@northline.example | driver, eligible |
| lee@northline.example | driver, missing insurance |
| cara@northline.example | carrier admin |

No fee rule is installed. Flor sets a flat fee under Settings before she can confirm an accepted bid. A missing or non-flat rule leaves the request in `award-pending`.

Market Fresh already has one submitted draft and one open request with bids from Sam and Kai.
