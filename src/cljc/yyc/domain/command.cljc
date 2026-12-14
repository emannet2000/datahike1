(ns yyc.domain.command)

(defn idempotency
  "Same actor and key with the same request hash is a replay. A different hash is reuse."
  [existing-command request-hash]
  (cond
    (nil? existing-command) :proceed
    (= (:command/request-hash existing-command) request-hash) :replay
    :else :reused))

(defn begin
  "Every decide function starts here. :replay and :reused are final."
  [view]
  (case (idempotency (:existing-command view) (:request-hash view))
    :replay {:replay {:http-status 200
                      :body (:command/response (:existing-command view))}}
    :reused {:error {:code :idempotency-key-reused}}
    :proceed nil))

(defn version-conflict
  "Client expectedVersion is the CAS precondition. Nil means the caller did not send one."
  [actual expected]
  (when (and (some? expected) (not= actual expected))
    {:error {:code :conflict}}))
