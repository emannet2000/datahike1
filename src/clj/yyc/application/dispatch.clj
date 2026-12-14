(ns yyc.application.dispatch
  (:require [yyc.application.support :as support]
            [yyc.infrastructure.datahike.pull :as pull]
            [yyc.infrastructure.ids :as ids]))

(defn confirm-assignment! [conn actor key raw request-id body]
  (or (support/require-key key)
      (support/require-version (:expected-version body))
      (support/missing (pull/freight @conn request-id))
      (support/run! conn :yyc.tx/confirm-assignment
                    (support/command actor key raw :assignments/confirm
                                     {:freight-request-id request-id
                                      :bid-id (:bid-id body)
                                      :expected-version (:expected-version body)
                                      :assignment-id (or (:assignment-id body) (ids/new-id))
                                      :shipment-id (or (:shipment-id body) (ids/new-id))
                                      :delivery-event-id (ids/new-id)}))))

(defn refuse-assignment! [conn actor key raw request-id body]
  (or (support/require-key key)
      (support/require-version (:expected-version body))
      (support/missing (pull/freight @conn request-id))
      (support/run! conn :yyc.tx/refuse-assignment
                    (support/command actor key raw :assignments/refuse
                                     {:freight-request-id request-id
                                      :bid-id (:bid-id body)
                                      :expected-version (:expected-version body)}))))

(defn reopen! [conn actor key raw request-id body]
  (or (support/require-key key)
      (support/require-version (:expected-version body))
      (support/missing (pull/freight @conn request-id))
      (support/run! conn :yyc.tx/reopen
                    (support/command actor key raw :assignments/reopen
                                     {:freight-request-id request-id
                                      :expected-version (:expected-version body)}))))

(defn get-assignment [conn actor id]
  (if-let [row (pull/assignment @conn id)]
    (or (support/guard actor nil row)
        {:result row})
    {:error {:code :not-found}}))

(defn cancel-assignment! [conn actor key raw id body]
  (or (support/require-key key)
      (support/missing (pull/assignment @conn id))
      (support/run! conn :yyc.tx/close-assignment
                    (support/command actor key raw :assignments/cancel
                                     {:assignment-id id
                                      :close-command :cancel}))))

(defn fail-assignment! [conn actor key raw id body]
  (or (support/require-key key)
      (support/missing (pull/assignment @conn id))
      (support/run! conn :yyc.tx/close-assignment
                    (support/command actor key raw :assignments/fail
                                     {:assignment-id id
                                      :close-command :fail}))))
