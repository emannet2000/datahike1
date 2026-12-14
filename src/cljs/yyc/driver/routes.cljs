(ns yyc.driver.routes
  (:require [reitit.frontend :as rf]))

(def router
  (rf/router
   [["/driver" {:name :home}]
    ["/driver/loads" {:name :loads}]
    ["/driver/loads/:id" {:name :load}]
    ["/driver/bids" {:name :bids}]
    ["/driver/shipments/:id" {:name :shipment}]
    ["/driver/shipments/:id/navigate" {:name :navigate}]
    ["/driver/pod" {:name :pod}]
    ["/driver/payments" {:name :payments}]]))

(def nav
  [{:path "/driver" :label "Home"}
   {:path "/driver/loads" :label "Loads"}
   {:path "/driver/bids" :label "Bids"}
   {:path "/driver/pod" :label "Proof of delivery"}
   {:path "/driver/payments" :label "Payments"}])
