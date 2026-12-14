(ns yyc.application.shipment
  (:require [yyc.application.support :as support]
            [yyc.domain.authz :as authz]
            [yyc.infrastructure.datahike.pull :as pull]
            [yyc.infrastructure.ids :as ids]))

(defn list-shipments [conn actor]
  (if (or (authz/broker? actor)
          (= :store (:organization-type actor))
          (= :driver (:role actor))
          (= :carrier (:organization-type actor)))
    {:result (->> (pull/list-shipments @conn)
                  (filter #(authz/visible? actor %))
                  vec)}
    {:error {:code :forbidden}}))

(defn get-shipment [conn actor id]
  (if-let [row (pull/shipment @conn id)]
    (or (support/guard actor nil row)
        {:result row})
    {:error {:code :not-found}}))

(defn advance! [conn actor key raw id progress body]
  (or (support/require-key key)
      (support/require-version (:expected-version body))
      (support/missing (pull/shipment @conn id))
      (support/run! conn :yyc.tx/advance-shipment
                    (support/command actor key raw progress
                                     {:shipment-id id
                                      :progress progress
                                      :expected-version (:expected-version body)
                                      :document-id (:document-id body)
                                      :delivery-event-id (ids/new-id)}))))

(defn verify! [conn actor key raw id body]
  (or (support/require-key key)
      (support/require-version (:expected-version body))
      (support/missing (pull/shipment @conn id))
      (support/run! conn :yyc.tx/verify-shipment
                    (support/command actor key raw :shipments/verify
                                     {:shipment-id id
                                      :expected-version (:expected-version body)
                                      :delivery-event-id (ids/new-id)}))))

(defn eta [conn actor id]
  (if-let [row (pull/shipment @conn id)]
    (or (support/guard actor nil row)
        {:result {:source :unconfigured :shipment-id id}})
    {:error {:code :not-found}}))
