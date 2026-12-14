(ns yyc.store.main
  (:require [yyc.store.routes :as routes]
            [yyc.store.views :as views]
            [yyc.ui.shell :as shell]))

(defn init []
  (shell/boot {:router routes/router
               :token-key "yyc-store-token"
               :view-for views/view-for
               :nav routes/nav
               :title "Store"
               :blurb "Market desk. Ada's demo password is yyc-demo."}))
