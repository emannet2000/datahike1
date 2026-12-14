(ns yyc.driver.main
  (:require [yyc.driver.routes :as routes]
            [yyc.driver.views :as views]
            [yyc.ui.shell :as shell]))

(defn init []
  (shell/boot {:router routes/router
               :token-key "yyc-driver-token"
               :view-for views/view-for
               :nav routes/nav
               :title "Driver"
               :blurb "Cab app. Sam's demo password is yyc-demo."}))
