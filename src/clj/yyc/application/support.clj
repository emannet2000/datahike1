(ns yyc.application.support
  (:require [clojure.string :as str]
            [yyc.domain.authz :as authz]
            [yyc.infrastructure.clock :as clock]
            [yyc.infrastructure.datahike.transact :as tx]
            [yyc.infrastructure.ids :as ids]))

(defn command
  ([actor idempotency-key raw-body name]
   (command actor idempotency-key raw-body name {}))
  ([actor idempotency-key raw-body name extra]
   (merge {:actor actor
           :now (clock/now-ms)
           :idempotency-key idempotency-key
           :request-hash (or raw-body "")
           :command/name name
           :id-fn ids/new-id}
          extra)))

(defn run! [conn ident command]
  (tx/run-decision! conn ident command))

(defn require-key [idempotency-key]
  (when (str/blank? idempotency-key)
    {:error {:code :validation
             :field :idempotency-key
             :message "Idempotency-Key is required."}}))

(defn require-version [expected]
  (when (nil? expected)
    {:error {:code :validation
             :field :expected-version
             :message "expectedVersion is required."}}))

(defn missing [entity]
  (when (nil? entity)
    {:error {:code :not-found}}))

(defn guard
  ([actor permission]
   (guard actor permission {:store-id (:organization-id actor)
                            :driver-id (:driver-id actor)
                            :carrier-id (:organization-id actor)}))
  ([actor permission resource]
   (case (if permission
           (authz/scope-code actor permission resource)
           (authz/scope-code actor resource))
     :ok nil
     :forbidden {:error {:code :forbidden}}
     :not-found {:error {:code :not-found}})))

(defn first-error [& checks]
  (some identity checks))

(defn kg->g [kg]
  (when (number? kg)
    (long (Math/round (* 1000.0 (double kg))))))

(defn normalize-draft [body]
  (let [grams (or (:weight-g body) (kg->g (:weight-kg body)))]
    (cond-> (dissoc body :weight-kg :expected-version)
      grams (assoc :weight-g grams))))
