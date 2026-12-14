(ns yyc.application.gps
  (:require [yyc.application.support :as support]
            [yyc.domain.authz :as authz]
            [yyc.infrastructure.clock :as clock]
            [yyc.infrastructure.datahike.pull :as pull]
            [yyc.infrastructure.ws.hub :as hub]))

(defn ingest! [conn actor key raw body]
  (or (support/require-key key)
      (support/missing (pull/shipment @conn (:shipment-id body)))
      (let [outcome (support/run! conn :yyc.tx/ingest-gps
                                  (support/command actor key raw :gps/ingest
                                                   {:shipment-id (:shipment-id body)
                                                    :points (:points body)}))]
        (when-let [latest (get-in outcome [:result :latest])]
          (hub/publish! conn {:type :location.updated
                              :shipment-id (:shipment-id body)
                              :recorded-at (:recorded-at latest)
                              :lat (:lat latest)
                              :lng (:lng latest)
                              :accuracy-m (:accuracy-m latest)
                              :speed-mps (:speed-mps latest)
                              :heading-deg (:heading-deg latest)}))
        outcome)))

(defn current-location [conn actor id]
  (if-let [ship (pull/shipment @conn id)]
    (or (support/guard actor nil ship)
        {:result (pull/current-location-view @conn id (clock/now-ms))})
    {:error {:code :not-found}}))

(defn location-history [conn actor id]
  (if-let [ship (pull/shipment @conn id)]
    (or (support/guard actor nil ship)
        {:result (pull/location-history @conn id)})
    {:error {:code :not-found}}))

(defn fleet-locations [conn actor]
  (or (support/guard actor :gps/fleet)
      {:result (pull/fleet @conn (clock/now-ms))}))
