(ns yyc.application.admin
  (:require [buddy.hashers :as hashers]
            [yyc.application.support :as support]
            [yyc.domain.authz :as authz]
            [yyc.infrastructure.datahike.pull :as pull]
            [yyc.infrastructure.ids :as ids]
            [yyc.infrastructure.storage.s3 :as storage]))

(defn- public-doc [doc]
  (dissoc doc :document/storage-key))

(defn organizations [conn actor]
  (or (when-not (or (authz/broker? actor) (:organization-id actor))
        {:error {:code :forbidden}})
      {:result (cond->> (pull/list-organizations @conn)
                 (not (authz/broker? actor))
                 (filterv #(= (:organization/id %) (:organization-id actor))))}))

(defn create-organization! [conn actor key raw body]
  (or (support/require-key key)
      (support/run! conn :yyc.tx/create-organization
                    (support/command actor key raw :organization/create
                                     {:organization {:organization/id (or (:organization-id body) (ids/new-id))
                                                     :organization/type (:organization-type body)
                                                     :organization/legal-name (:legal-name body)
                                                     :organization/status (or (:status body) :active)}}))))

(defn register-party! [conn actor key raw body]
  (or (support/require-key key)
      (support/run! conn :yyc.tx/register-party
                    (support/command actor key raw :party/register
                                     {:party {:user/id (ids/new-id)
                                              :membership/id (ids/new-id)
                                              :driver/id (when (= :driver (:role body)) (ids/new-id))
                                              :user/email (:email body)
                                              :user/password-hash (hashers/derive (or (:password body) ""))
                                              :user/display-name (:display-name body)
                                              :membership/role (:role body)
                                              :organization/id (:organization-id body)}}))))

(defn register-vehicle! [conn actor key raw body]
  (or (support/require-key key)
      (support/run! conn :yyc.tx/register-vehicle
                    (support/command actor key raw :vehicle/register
                                     {:vehicle {:vehicle/id (ids/new-id)
                                                :vehicle/carrier (:carrier-id body)
                                                :vehicle/equipment-type (:equipment-type body)
                                                :vehicle/plate (:plate body)}}))))

(defn drivers [conn actor]
  (or (when-not (authz/broker? actor)
        {:error {:code :forbidden}})
      {:result {:drivers (pull/list-drivers @conn)
                :vehicles (pull/list-vehicles @conn)
                :carriers (filterv #(= :carrier (:organization/type %))
                                   (pull/list-organizations @conn))}}))

(defn payments [conn actor]
  {:result (->> (pull/list-payments @conn)
                (filter (fn [row]
                          (let [assignment (pull/assignment @conn (:assignment-id row))]
                            (or (authz/broker? actor)
                                (and assignment
                                     (or (and (= :store (:organization-type actor))
                                              (= (:organization-id actor) (:store-id assignment)))
                                         (and (= :carrier (:organization-type actor))
                                              (= (:organization-id actor) (:carrier-id assignment)))
                                         (and (= :driver (:role actor))
                                              (= (:driver-id actor) (:driver-id assignment)))))))))
                vec)})

(defn documents [conn actor]
  {:result (->> (pull/list-documents @conn)
                (filter #(authz/visible? actor (assoc % :carrier-id (:owner-id %))))
                (mapv public-doc))})

(defn upload-document! [conn storage-path actor key raw body]
  (or (support/require-key key)
      (let [bytes (storage/decode-base64 (:content-base64 body))
            doc-id (ids/new-id)
            storage-key (str doc-id "/" (or (:filename body) "file"))]
        (if (or (nil? bytes) (zero? (alength bytes)))
          {:error {:code :validation :field :content-base64}}
          (do
            (storage/put-bytes! storage-path storage-key bytes)
            (support/run! conn :yyc.tx/register-document
                      (support/command actor key raw :document/register
                                       {:document {:document/id doc-id
                                                   :document/owner (or (:owner-id body)
                                                                       (:organization-id actor))
                                                   :document/type (:document-type body)
                                                   :document/shipment (:shipment-id body)
                                                   :document/driver (:driver-id body)
                                                   :document/vehicle (:vehicle-id body)
                                                   :document/storage-key storage-key
                                                   :document/content-type (:content-type body)
                                                   :document/byte-size (alength bytes)
                                                   :document/expires-on (:expires-on body)
                                                   :document/filename (:filename body)}})))))))

(defn document-content [conn storage-path actor id]
  (if-let [doc (pull/document @conn id)]
    (or (support/guard actor nil (assoc doc :carrier-id (:owner-id doc)))
        (if-let [bytes (storage/get-bytes storage-path (:document/storage-key doc))]
          {:result {:document/id id
                    :content-type (:document/content-type doc)
                    :filename (:document/filename doc)
                    :content-base64 (storage/encode-base64 bytes)}}
          {:error {:code :not-found}}))
    {:error {:code :not-found}}))

(defn notifications [conn actor]
  {:result (->> (pull/notifications-for @conn (:user-id actor))
                (filter (fn [note]
                          (let [payload (:payload note)]
                            (or (authz/broker? actor)
                                (authz/visible? actor {:store-id (:store-id payload)
                                                       :driver-id (:driver-id payload)
                                                       :carrier-id (:carrier-id payload)})))))
                vec)})

(defn mark-read! [conn actor key raw id _body]
  (or (support/require-key key)
      (support/run! conn :yyc.tx/mark-notification
                    (support/command actor key raw :notification/read
                                     {:notification-id id}))))

(defn report [conn actor]
  (or (when-not (or (authz/broker? actor) (= :store (:organization-type actor)))
        {:error {:code :forbidden}})
      (let [requests (->> (pull/list-freight @conn) (filter #(authz/visible? actor %)))
            shipments (->> (pull/list-shipments @conn) (filter #(authz/visible? actor %)))]
        {:result {:freight (frequencies (map :freight-request/status requests))
                  :shipments (frequencies (map :shipment/operational-status shipments))
                  :open-exceptions (count (remove #(= :resolved (:exception/status %))
                                                  (filter #(authz/visible? actor %)
                                                          (pull/list-exceptions @conn))))
                  :payments (count (:result (payments conn actor)))}})))

(defn settings [conn actor]
  (or (support/guard actor :settings/write)
      {:result {:fee-rule (pull/fee-rule @conn)
                :stale-after-ms (pull/stale-after-ms @conn)
                :exception-rules (pull/exception-rules @conn)}}))

(defn install-fee-rule! [conn actor key raw body]
  (or (support/require-key key)
      (support/run! conn :yyc.tx/install-fee-rule
                    (support/command actor key raw :settings/fee-rule
                                     {:fee-rule {:fee-rule/id (:fee-rule-id body)
                                                 :flat-cents (:flat-cents body)}}))))

(defn install-exception-rule! [conn actor key raw kind body]
  (or (support/require-key key)
      (support/run! conn :yyc.tx/install-exception-rule
                    (support/command actor key raw :settings/exception-rule
                                     {:exception-rule/kind kind
                                      :exception-rule/enabled (:enabled body)
                                      :exception-rule/threshold-ms (:threshold-ms body)}))))

(defn install-gps-setting! [conn actor key raw body]
  (or (support/require-key key)
      (support/run! conn :yyc.tx/install-setting
                    (support/command actor key raw :settings/gps
                                     {:threshold (:threshold-ms body)}))))
