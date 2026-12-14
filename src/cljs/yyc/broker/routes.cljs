(ns yyc.broker.routes
  (:require [reitit.frontend :as rf]))

(def router
  (rf/router
   [["/" {:name :home}]
    ["/dispatch" {:name :dispatch}]
    ["/fleet" {:name :fleet}]
    ["/bidding" {:name :bidding}]
    ["/stores" {:name :stores}]
    ["/drivers" {:name :drivers}]
    ["/finance" {:name :finance}]
    ["/documents" {:name :documents}]
    ["/messages" {:name :messages}]
    ["/reports" {:name :reports}]
    ["/assistant" {:name :assistant}]
    ["/settings" {:name :settings}]]))

(def nav
  [{:path "/" :label "Attention"}
   {:path "/dispatch" :label "Dispatch"}
   {:path "/fleet" :label "Fleet"}
   {:path "/bidding" :label "Bidding"}
   {:path "/stores" :label "Stores"}
   {:path "/drivers" :label "Drivers"}
   {:path "/finance" :label "Finance"}
   {:path "/documents" :label "Documents"}
   {:path "/messages" :label "Messages"}
   {:path "/reports" :label "Reports"}
   {:path "/assistant" :label "Assistant"}
   {:path "/settings" :label "Settings"}])
