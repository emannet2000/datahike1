(ns yyc.broker.main
  (:require [yyc.broker.routes :as routes]
            [yyc.broker.views :as views]
            [yyc.ui.shell :as shell]))

(defn init []
  (shell/boot {:router routes/router
               :token-key "yyc-broker-token"
               :view-for views/view-for
               :nav routes/nav
               :title "Broker"
               :blurb "Operations desk for the Calgary brokerage. Flor's demo password is yyc-demo."}))
