(ns yyc.application.exception
  (:require [yyc.application.support :as support]
            [yyc.domain.authz :as authz]
            [yyc.infrastructure.datahike.pull :as pull]
            [yyc.infrastructure.ids :as ids]))

(defn list-exceptions [conn actor]
  {:result (->> (pull/list-exceptions @conn)
                (filter #(or (nil? (:store-id %))
                             (authz/visible? actor %)))
                vec)})

(defn report! [conn actor key raw body]
  (or (support/require-key key)
      (support/missing (pull/shipment @conn (:shipment-id body)))
      (when (and (:kind body) (not= :reported-problem (:kind body)))
        {:error {:code :validation :field :kind}})
      (support/run! conn :yyc.tx/report-exception
                    (support/command actor key raw :exceptions/report
                                     {:shipment-id (:shipment-id body)
                                      :description (:description body)
                                      :event-id (ids/new-id)}))))

(defn acknowledge! [conn actor key raw id _body]
  (or (support/require-key key)
      (support/missing (pull/exception @conn id))
      (support/run! conn :yyc.tx/acknowledge-exception
                    (support/command actor key raw :exceptions/ack
                                     {:exception-id id}))))

(defn resolve! [conn actor key raw id body]
  (or (support/require-key key)
      (support/missing (pull/exception @conn id))
      (support/run! conn :yyc.tx/resolve-exception
                    (support/command actor key raw :exceptions/resolve
                                     {:exception-id id
                                      :resolution (:resolution body)}))))
