(ns yyc.application.bidding
  (:require [yyc.application.support :as support]
            [yyc.domain.authz :as authz]
            [yyc.infrastructure.datahike.pull :as pull]
            [yyc.infrastructure.ids :as ids]))

(defn loads [conn actor]
  (if (authz/permitted? actor :bid/submit)
    {:result (pull/loads-for @conn (:driver-id actor))}
    {:error {:code :forbidden}}))

(defn submit-bid! [conn actor key raw request-id body]
  (or (support/require-key key)
      (support/missing (pull/freight @conn request-id))
      (support/run! conn :yyc.tx/submit-bid
                    (support/command actor key raw :bids/create
                                     {:freight-request-id request-id
                                      :bid-id (or (:bid-id body) (ids/new-id))
                                      :amount-cents (:amount-cents body)
                                      :vehicle-id (:vehicle-id body)
                                      :expires-at (:expires-at body)}))))

(defn revise-bid! [conn actor key raw id body]
  (or (support/require-key key)
      (support/require-version (:expected-version body))
      (support/missing (pull/bid @conn id))
      (support/run! conn :yyc.tx/revise-bid
                    (support/command actor key raw :bids/revise
                                     {:bid-id id
                                      :amount-cents (:amount-cents body)
                                      :expected-version (:expected-version body)}))))

(defn withdraw-bid! [conn actor key raw id body]
  (or (support/require-key key)
      (support/missing (pull/bid @conn id))
      (support/run! conn :yyc.tx/withdraw-bid
                    (support/command actor key raw :bids/withdraw {:bid-id id}))))

(defn rebid! [conn actor key raw id body]
  (or (support/require-key key)
      (support/missing (pull/bid @conn id))
      (support/run! conn :yyc.tx/rebid
                    (support/command actor key raw :bids/rebid
                                     {:bid-id id
                                      :amount-cents (:amount-cents body)}))))

(defn get-bid [conn actor id]
  (if-let [row (pull/bid @conn id)]
    (if (and (= :driver (:role actor))
             (not= (:driver-id actor) (:driver-id row)))
      {:error {:code :not-found}}
      (or (support/guard actor nil row)
          {:result row}))
    {:error {:code :not-found}}))

(defn list-bids [conn actor request-id]
  (let [request (pull/freight @conn request-id)]
    (or (support/missing request)
        (support/guard actor :bids/list request)
        {:result (mapv #(dissoc % :bid/request-hash) (pull/bids-on @conn request-id))})))

(defn accept-bid! [conn actor key raw request-id body]
  (or (support/require-key key)
      (support/require-version (:expected-version body))
      (support/missing (pull/freight @conn request-id))
      (support/missing (pull/bid @conn (:bid-id body)))
      (support/run! conn :yyc.tx/accept-bid
                    (support/command actor key raw :bids/accept
                                     {:freight-request-id request-id
                                      :bid-id (:bid-id body)
                                      :expected-version (:expected-version body)}))))
