(ns yyc.infrastructure.ws.hub
  "In-process fanout. The hub only forwards coordinates that are already in the payload
   it was given. It does not invent a position."
  (:require [yyc.domain.authz :as authz]
            [yyc.domain.gps.freshness :as freshness]
            [yyc.infrastructure.datahike.pull :as pull]))

(defonce clients (atom #{}))

(defn register! [client]
  (swap! clients conj client)
  client)

(defn unregister! [client]
  (swap! clients disj client))

(defn- send! [client frame]
  (try
    ((:send client) frame)
    (catch Throwable _
      (unregister! client))))

(defn- error-frame [code]
  {:type :error :code code})

(defn on-message
  "Subscribe checks visible? or the fleet permission.
   A failed subscribe sends one error frame and adds no subscription."
  [conn client message]
  (let [channel (:channel message)
        actor (:actor client)]
    (cond
      (not= :subscribe (:type message))
      (send! client (error-frame :validation))

      (= channel :fleet)
      (if (authz/permitted? actor :gps/fleet)
        (swap! (:subs client) conj {:channel :fleet})
        (send! client (error-frame :forbidden)))

      (= channel :attention)
      (if (authz/broker? actor)
        (swap! (:subs client) conj {:channel :attention})
        (send! client (error-frame :forbidden)))

      (= channel :shipment)
      (let [ship (pull/shipment @conn (:shipment-id message))]
        (cond
          (nil? ship) (send! client (error-frame :not-found))
          (not (authz/visible? actor ship)) (send! client (error-frame :not-found))
          :else (swap! (:subs client) conj {:channel :shipment
                                            :shipment-id (:shipment/id ship)})))

      :else
      (send! client (error-frame :validation)))))

(defn- interested? [db client frame]
  (let [actor (:actor client)]
    (boolean
     (some (fn [sub]
             (case (:channel sub)
               :shipment (and (= (:shipment-id sub) (:shipment-id frame))
                              (when-let [ship (pull/shipment db (:shipment-id frame))]
                                (authz/visible? actor ship)))
               :fleet (and (= :location.updated (:type frame))
                           (authz/permitted? actor :gps/fleet)
                           (when-let [ship (pull/shipment db (:shipment-id frame))]
                             (freshness/fleet-member? ship)))
               :attention (and (= :attention (:type frame))
                               (authz/broker? actor))
               false))
           @(:subs client)))))

(defn publish! [conn frame]
  (let [db @conn]
    (doseq [client @clients
            :when (interested? db client frame)]
      (send! client frame))))
