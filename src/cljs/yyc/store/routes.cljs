(ns yyc.store.routes
  (:require [reitit.frontend :as rf]))

(def router
  (rf/router
   [["/store" {:name :home}]
    ["/store/requests" {:name :requests}]
    ["/store/requests/new" {:name :new-request}]
    ["/store/requests/:id/bids" {:name :bids}]
    ["/store/shipments" {:name :shipments}]
    ["/store/shipments/:id" {:name :shipment}]
    ["/store/shipments/:id/map" {:name :map}]
    ["/store/documents" {:name :documents}]
    ["/store/payments" {:name :payments}]]))

(def nav
  [{:path "/store" :label "Home"}
   {:path "/store/requests" :label "Requests"}
   {:path "/store/requests/new" :label "New request"}
   {:path "/store/shipments" :label "Shipments"}
   {:path "/store/documents" :label "Documents"}
   {:path "/store/payments" :label "Payments"}])
