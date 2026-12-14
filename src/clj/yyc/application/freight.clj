(ns yyc.application.freight
  (:require [yyc.application.support :as support]
            [yyc.domain.authz :as authz]
            [yyc.infrastructure.datahike.pull :as pull]))

(defn create! [conn actor key raw body]
  (or (support/require-key key)
      (let [draft (support/normalize-draft body)]
        (support/run! conn :yyc.tx/create-freight
                      (merge (support/command actor key raw :freight/create)
                             draft
                             {:request-id (or (:request-id body) ((:id-fn (support/command actor key raw :freight/create))))})))))

(defn- with-id [command id-key id]
  (assoc command id-key id))

(defn update! [conn actor key raw id body]
  (or (support/require-key key)
      (support/require-version (:expected-version body))
      (support/missing (pull/freight @conn id))
      (support/run! conn :yyc.tx/update-freight
                    (assoc (support/command actor key raw :freight/update
                                            {:freight-request-id id
                                             :expected-version (:expected-version body)
                                             :patch (support/normalize-draft body)})
                           :freight-request-id id))))

(defn submit! [conn actor key raw id body]
  (or (support/require-key key)
      (support/require-version (:expected-version body))
      (support/missing (pull/freight @conn id))
      (support/run! conn :yyc.tx/submit-freight
                    (support/command actor key raw :freight/submit
                                     {:freight-request-id id
                                      :expected-version (:expected-version body)}))))

(defn publish! [conn actor key raw id body]
  (or (support/require-key key)
      (support/require-version (:expected-version body))
      (support/missing (pull/freight @conn id))
      (support/run! conn :yyc.tx/publish-freight
                    (support/command actor key raw :freight/publish
                                     {:freight-request-id id
                                      :expected-version (:expected-version body)}))))

(defn cancel! [conn actor key raw id body]
  (or (support/require-key key)
      (support/require-version (:expected-version body))
      (support/missing (pull/freight @conn id))
      (support/run! conn :yyc.tx/cancel-freight
                    (support/command actor key raw :freight/cancel
                                     {:freight-request-id id
                                      :expected-version (:expected-version body)}))))

(defn get-one [conn actor id]
  (if-let [row (pull/freight @conn id)]
    (or (support/guard actor nil row)
        {:result row})
    {:error {:code :not-found}}))

(defn list-requests [conn actor]
  (if (or (authz/broker? actor) (= :store (:organization-type actor)))
    {:result (->> (pull/list-freight @conn)
                  (filter #(authz/visible? actor %))
                  vec)}
    {:error {:code :forbidden}}))
