(ns yyc.interface.api.routes
  (:require [org.httpkit.server :as http-kit]
            [reitit.ring :as ring]
            [ring.middleware.params :refer [wrap-params]]
            [yyc.application.admin :as admin]
            [yyc.application.attention :as attention]
            [yyc.application.bidding :as bidding]
            [yyc.application.dispatch :as dispatch]
            [yyc.application.exception :as exception]
            [yyc.application.freight :as freight]
            [yyc.application.gps :as gps]
            [yyc.application.session :as session]
            [yyc.application.shipment :as shipment]
            [yyc.interface.api.coerce :as coerce]
            [yyc.interface.api.http :as http]
            [yyc.interface.api.middleware.auth :as auth]
            [yyc.infrastructure.ws.hub :as hub]))

(defn- uuid-of [s]
  (when (string? s)
    (try (parse-uuid s) (catch Throwable _ nil))))

(defn- path-uuid [req]
  (uuid-of (get-in req [:path-params :id])))

(defn- missing []
  (http/error-response {:code :not-found}))

(defn- key-of [req]
  (get-in req [:headers "idempotency-key"]))

(defn- mutate [f ctx req & args]
  (http/respond (apply f (:conn ctx) (:actor req) (key-of req) (:raw-body req) (concat args [(:body-params req)]))))

(defn- read [f ctx req & args]
  (http/respond (apply f (:conn ctx) (:actor req) args)))

(defn- ws [ctx req]
  (http-kit/with-channel req channel
    (let [client {:actor (:actor req)
                  :subs (atom #{})
                  :send (fn [frame]
                          (http-kit/send! channel (coerce/write-json frame)))}]
      (hub/register! client)
      (http-kit/on-receive channel
                           (fn [raw]
                             (when-let [message (try (coerce/read-json raw) (catch Throwable _ nil))]
                               (hub/on-message (:conn ctx) client message))))
      (http-kit/on-close channel (fn [_] (hub/unregister! client))))))

(defn- app-routes [ctx]
  [["/api/v1"
    {:middleware [[wrap-params]
                  [auth/wrap-json]
                  [#(auth/wrap-auth % ctx)]]}
    ["/session" {:post (fn [req] (http/respond (session/login (:conn ctx) (:jwt-secret ctx) (:body-params req))))
                 :get (fn [req] (http/respond {:result (:actor req)}))}]
    ["/freight-requests" {:post (fn [req] (mutate freight/create! ctx req))
                          :get (fn [req] (read freight/list-requests ctx req))}]
    ["/freight-requests/{id}" {:get (fn [req] (if-let [id (path-uuid req)] (read freight/get-one ctx req id) (missing)))
                               :patch (fn [req] (if-let [id (path-uuid req)] (mutate freight/update! ctx req id) (missing)))}]
    ["/freight-requests/{id}/submission" {:post (fn [req] (if-let [id (path-uuid req)] (mutate freight/submit! ctx req id) (missing)))}]
    ["/freight-requests/{id}/publication" {:post (fn [req] (if-let [id (path-uuid req)] (mutate freight/publish! ctx req id) (missing)))}]
    ["/freight-requests/{id}/cancellation" {:post (fn [req] (if-let [id (path-uuid req)] (mutate freight/cancel! ctx req id) (missing)))}]
    ["/loads" {:get (fn [req] (read bidding/loads ctx req))}]
    ["/freight-requests/{id}/bids" {:post (fn [req] (if-let [id (path-uuid req)] (mutate bidding/submit-bid! ctx req id) (missing)))
                                    :get (fn [req] (if-let [id (path-uuid req)] (read bidding/list-bids ctx req id) (missing)))}]
    ["/bids/{id}" {:get (fn [req] (if-let [id (path-uuid req)] (read bidding/get-bid ctx req id) (missing)))
                   :patch (fn [req] (if-let [id (path-uuid req)] (mutate bidding/revise-bid! ctx req id) (missing)))}]
    ["/bids/{id}/withdrawal" {:post (fn [req] (if-let [id (path-uuid req)] (mutate bidding/withdraw-bid! ctx req id) (missing)))}]
    ["/bids/{id}/rebid" {:post (fn [req] (if-let [id (path-uuid req)] (mutate bidding/rebid! ctx req id) (missing)))}]
    ["/freight-requests/{id}/bid-acceptance" {:post (fn [req] (if-let [id (path-uuid req)] (mutate bidding/accept-bid! ctx req id) (missing)))}]
    ["/freight-requests/{id}/assignment-confirmation" {:post (fn [req] (if-let [id (path-uuid req)] (mutate dispatch/confirm-assignment! ctx req id) (missing)))}]
    ["/freight-requests/{id}/assignment-refusal" {:post (fn [req] (if-let [id (path-uuid req)] (mutate dispatch/refuse-assignment! ctx req id) (missing)))}]
    ["/freight-requests/{id}/reopening" {:post (fn [req] (if-let [id (path-uuid req)] (mutate dispatch/reopen! ctx req id) (missing)))}]
    ["/assignments/{id}" {:get (fn [req] (if-let [id (path-uuid req)] (read dispatch/get-assignment ctx req id) (missing)))}]
    ["/assignments/{id}/cancellation" {:post (fn [req] (if-let [id (path-uuid req)] (mutate dispatch/cancel-assignment! ctx req id) (missing)))}]
    ["/assignments/{id}/failure" {:post (fn [req] (if-let [id (path-uuid req)] (mutate dispatch/fail-assignment! ctx req id) (missing)))}]
    ["/shipments" {:get (fn [req] (read shipment/list-shipments ctx req))}]
    ["/shipments/{id}" {:get (fn [req] (if-let [id (path-uuid req)] (read shipment/get-shipment ctx req id) (missing)))}]
    ["/shipments/{id}/tracking/start" {:post (fn [req] (if-let [id (path-uuid req)] (mutate #(shipment/advance! %1 %2 %3 %4 %5 :start-tracking %6) ctx req id) (missing)))}]
    ["/shipments/{id}/tracking/stop" {:post (fn [req] (if-let [id (path-uuid req)] (mutate #(shipment/advance! %1 %2 %3 %4 %5 :stop-tracking %6) ctx req id) (missing)))}]
    ["/shipments/{id}/arrival-at-pickup" {:post (fn [req] (if-let [id (path-uuid req)] (mutate #(shipment/advance! %1 %2 %3 %4 %5 :arrive-pickup %6) ctx req id) (missing)))}]
    ["/shipments/{id}/pickup-confirmation" {:post (fn [req] (if-let [id (path-uuid req)] (mutate #(shipment/advance! %1 %2 %3 %4 %5 :confirm-pickup %6) ctx req id) (missing)))}]
    ["/shipments/{id}/transit-start" {:post (fn [req] (if-let [id (path-uuid req)] (mutate #(shipment/advance! %1 %2 %3 %4 %5 :start-transit %6) ctx req id) (missing)))}]
    ["/shipments/{id}/arrival-at-delivery" {:post (fn [req] (if-let [id (path-uuid req)] (mutate #(shipment/advance! %1 %2 %3 %4 %5 :arrive-delivery %6) ctx req id) (missing)))}]
    ["/shipments/{id}/proof-of-delivery" {:post (fn [req] (if-let [id (path-uuid req)] (mutate #(shipment/advance! %1 %2 %3 %4 %5 :submit-pod %6) ctx req id) (missing)))}]
    ["/shipments/{id}/verification" {:post (fn [req] (if-let [id (path-uuid req)] (mutate shipment/verify! ctx req id) (missing)))}]
    ["/shipments/{id}/eta" {:get (fn [req] (if-let [id (path-uuid req)] (read shipment/eta ctx req id) (missing)))}]
    ["/gps/locations" {:post (fn [req] (mutate gps/ingest! ctx req))}]
    ["/shipments/{id}/location" {:get (fn [req] (if-let [id (path-uuid req)] (read gps/current-location ctx req id) (missing)))}]
    ["/shipments/{id}/location/history" {:get (fn [req] (if-let [id (path-uuid req)] (read gps/location-history ctx req id) (missing)))}]
    ["/fleet/locations" {:get (fn [req] (read gps/fleet-locations ctx req))}]
    ["/exceptions" {:get (fn [req] (read exception/list-exceptions ctx req))
                    :post (fn [req] (mutate exception/report! ctx req))}]
    ["/exceptions/{id}/acknowledgement" {:post (fn [req] (if-let [id (path-uuid req)] (mutate exception/acknowledge! ctx req id) (missing)))}]
    ["/exceptions/{id}/resolution" {:post (fn [req] (if-let [id (path-uuid req)] (mutate exception/resolve! ctx req id) (missing)))}]
    ["/broker/attention" {:get (fn [req] (read attention/attention ctx req))}]
    ["/assistant/recommendation" {:post (fn [req] (http/respond (attention/recommend (:conn ctx) (:actor req) (:body-params req))))}]
    ["/organizations" {:get (fn [req] (read admin/organizations ctx req))
                       :post (fn [req] (mutate admin/create-organization! ctx req))}]
    ["/drivers" {:get (fn [req] (read admin/drivers ctx req))
                 :post (fn [req] (mutate admin/register-party! ctx req))}]
    ["/vehicles" {:post (fn [req] (mutate admin/register-vehicle! ctx req))}]
    ["/documents" {:get (fn [req] (read admin/documents ctx req))
                   :post (fn [req] (http/respond (admin/upload-document! (:conn ctx) (:storage-path ctx) (:actor req) (key-of req) (:raw-body req) (:body-params req))))}]
    ["/documents/{id}" {:get (fn [req]
                               (if-let [id (path-uuid req)]
                                 (http/respond (admin/document-content (:conn ctx) (:storage-path ctx) (:actor req) id))
                                 (missing)))}]
    ["/payments" {:get (fn [req] (read admin/payments ctx req))}]
    ["/notifications" {:get (fn [req] (read admin/notifications ctx req))}]
    ["/notifications/{id}/read" {:post (fn [req] (if-let [id (path-uuid req)] (mutate admin/mark-read! ctx req id) (missing)))}]
    ["/reports/summary" {:get (fn [req] (read admin/report ctx req))}]
    ["/settings" {:get (fn [req] (read admin/settings ctx req))}]
    ["/settings/fee-rule" {:put (fn [req] (mutate admin/install-fee-rule! ctx req))}]
    ["/settings/exception-rules/{kind}" {:put (fn [req]
                                               (if-let [kind (some-> (get-in req [:path-params :kind]) not-empty keyword)]
                                                 (mutate admin/install-exception-rule! ctx req kind)
                                                 (missing)))}]
    ["/settings/gps" {:put (fn [req] (mutate admin/install-gps-setting! ctx req))}]
    ["/ws" {:get (fn [req] (ws ctx req))}]]])

(defn handler
  "Ring handler. Middleware order: errors, params, JSON, authenticate, route."
  [ctx]
  (ring/ring-handler
   (ring/router (app-routes ctx)
                {:data {:middleware [[auth/wrap-errors]]}})
   (fn [_]
     {:status 404
      :headers {"content-type" "application/json; charset=utf-8"}
      :body (coerce/write-json {:error {:code "not-found" :message "No such route."}})})))
