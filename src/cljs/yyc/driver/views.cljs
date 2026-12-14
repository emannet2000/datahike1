(ns yyc.driver.views
  (:require [clojure.string :as str]
            [reagent.core :as r]
            [yyc.driver.effects :as effects]
            [yyc.ui.client :as client]
            [yyc.ui.shell :as shell]
            [yyc.ui.widgets :as w]))

(defn- seg [state n]
  (nth (str/split (:path @state) #"/") n nil))

(defn home [state]
  [:section
   [:header.page-head [:p.kicker "Cab"] [:h1 "Today"]]
   [:p "Open loads are freight you are eligible to bid. A bid is private until the store accepts it."]
   [:div.row
    [:button.primary {:type "button" :on-click #(shell/navigate! state "/driver/loads")} "Loads"]
    [:button {:type "button" :on-click #(shell/navigate! state "/driver/pod")} "Proof of delivery"]]])

(defn loads [state]
  [w/panel #(client/request :get "/api/v1/loads" {})
   (fn [data _]
     [:section
      [:header.page-head [:h1 "Open loads"]]
      [:p.muted "Other drivers' prices are not on this list."]
      (for [row (if (sequential? data) data [])]
        [:article.card {:key (:freight-request-id row)}
         [:h2 (:freight-request-cargo-description row)]
         [:p (:freight-request-pickup-address row) " → " (:freight-request-delivery-address row)]
         [:p (name (or (:freight-request-equipment-type row) :load)) " · " (:freight-request-weight-g row) " g"]
         [:button.primary
          {:type "button"
           :on-click #(shell/navigate! state (str "/driver/loads/" (:freight-request-id row)))}
          "Open"]])
      (when (:failed data) [:p.banner (client/error-text (:failed data))])])])

(defn load-detail [state]
  (let [id (seg state 3)
        amount (r/atom "185000")]
    (fn []
      [w/panel #(js/Promise.resolve {:id id})
       (fn [_ reload]
         [:section
          [:header.page-head [:h1 "Bid"]]
          [w/field "Amount in cents"
           [:input {:value @amount :on-change #(reset! amount (.. % -target -value))}]]
          [:button.primary
           {:type "button"
            :on-click #(-> (client/request :get "/api/v1/loads" {})
                           (.then (fn [rows]
                                    (let [row (first (filter (fn [item] (= id (:freight-request-id item))) rows))]
                                      (w/post! (str "/api/v1/freight-requests/" id "/bids")
                                               {:amount-cents (js/parseInt @amount 10)
                                                :vehicle-id (:vehicle-id row)}
                                               (fn [] (shell/navigate! state "/driver/bids"))
                                               state)))))}
           "Submit bid"]])])))

(defn bids [_state]
  [w/panel #(client/request :get "/api/v1/loads" {})
   (fn [data _]
     [:section
      [:header.page-head [:h1 "My bids"]]
      [:p.muted "A withdrawn bid cannot be revised. Rebid is only from rejected or expired."]
      (for [row (filter :my-bid-id (if (sequential? data) data []))]
        [:article.card {:key (:my-bid-id row)}
         [:h2 (:freight-request-cargo-description row)]
         [:p "Bid " (:my-bid-id row)]])
      (when (empty? (filter :my-bid-id (if (sequential? data) data [])))
        [:p.muted "No bid on the open loads in this view."])])])

(defn- progress [id version command label reload state]
  [:button
   {:type "button"
    :on-click #(w/post! (str "/api/v1/shipments/" id "/" command)
                        {:expected-version version}
                        reload state)}
   label])

(defn shipment [state]
  (let [id (seg state 3)]
    [w/panel #(client/request :get (str "/api/v1/shipments/" id) {})
     (fn [data reload]
       (let [version (:shipment-version data)
             status (:shipment-operational-status data)]
         [:section
          [:header.page-head [:h1 (name (or status :shipment))]]
          [:p "Tracking " (str (:shipment-tracking-active data))]
          [:div.row
           (progress id version "tracking/start" "Start tracking" reload state)
           (progress id version "arrival-at-pickup" "Arrive pickup" reload state)
           (progress id version "pickup-confirmation" "Confirm pickup" reload state)
           (progress id version "transit-start" "Start transit" reload state)
           (progress id version "arrival-at-delivery" "Arrive delivery" reload state)
           (progress id version "tracking/stop" "Stop tracking" reload state)]
          [:button.primary
           {:type "button"
            :on-click #(shell/navigate! state (str "/driver/shipments/" id "/navigate"))}
           "Navigate"]]))]))

(defn navigate [state]
  (let [id (seg state 3)
        watch (atom nil)
        note (r/atom nil)]
    (r/create-class
     {:component-will-unmount (fn [] (effects/clear-watch! @watch))
      :reagent-render
      (fn []
        [w/panel #(client/request :get (str "/api/v1/shipments/" id) {})
         (fn [data reload]
           (let [tracking? (:shipment-tracking-active data)
                 armed? (:nav-armed @state)
                 start! (fn []
                          (when (nil? @watch)
                            (reset! watch
                                    (effects/watch-position!
                                     (fn [point]
                                       (w/post! "/api/v1/gps/locations"
                                                {:shipment-id id
                                                 :points [point]}
                                                reload
                                                state))
                                     #(reset! note %)))))]
             (when (or tracking? armed?)
               (start!))
             [:section
              [:header.page-head [:h1 "Navigate"]]
              [:p @note]
              [w/city-map []]
              (when-not (or tracking? armed?)
                [:button.primary
                 {:type "button"
                  :on-click (fn []
                              (swap! state assoc :nav-armed true)
                              (w/post! (str "/api/v1/shipments/" id "/tracking/start")
                                       {:expected-version (:shipment-version data)}
                                       reload
                                       state)
                              (start!))}
                 "Start tracking"])]))])})))

(defn pod [state]
  (r/with-let [shipment-id (r/atom "")
               file-name (r/atom "pod.txt")]
    [:section
     [:header.page-head [:h1 "Proof of delivery"]]
     [w/field "Shipment id"
      [:input {:value @shipment-id :on-change #(reset! shipment-id (.. % -target -value))}]]
     [:button.primary
      {:type "button"
       :on-click
       (fn []
         (-> (client/request :post "/api/v1/documents"
                             {:body {:filename @file-name
                                     :content-type "text/plain"
                                     :document-type :proof-of-delivery
                                     :shipment-id @shipment-id
                                     :content-base64 (js/btoa "pod")}})
             (.then (fn [doc]
                      (-> (client/request :get (str "/api/v1/shipments/" @shipment-id) {})
                          (.then (fn [ship]
                                   (w/post! (str "/api/v1/shipments/" @shipment-id "/proof-of-delivery")
                                            {:expected-version (:shipment-version ship)
                                             :document-id (:document-id doc)}
                                            nil
                                            state))))))
             (.catch #(swap! state assoc :error %))))}
      "Upload and submit"]]))

(defn payments [_state]
  [w/panel #(client/request :get "/api/v1/payments" {})
   (fn [data _]
     [:section
      [:header.page-head [:h1 "Payments"]]
      [w/table
       [{:key :dir :label "Direction" :render #(name (or (:payment-direction %) :none))}
        {:key :cents :label "Cents" :render #(:payment-amount-cents %)}
        {:key :status :label "Status" :render #(name (or (:payment-status %) :none))}]
       (if (sequential? data) data [])]])])

(defn view-for [name]
  (case name
    :home home
    :loads loads
    :load load-detail
    :bids bids
    :shipment shipment
    :navigate navigate
    :pod pod
    :payments payments
    home))
