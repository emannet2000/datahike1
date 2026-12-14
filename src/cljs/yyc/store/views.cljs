(ns yyc.store.views
  (:require [clojure.string :as str]
            [reagent.core :as r]
            [yyc.domain.authz :as authz]
            [yyc.ui.client :as client]
            [yyc.ui.shell :as shell]
            [yyc.ui.widgets :as w]))

(defn- seg [state n]
  (nth (str/split (:path @state) #"/") n nil))

(defn home [state]
  [w/panel #(client/request :get "/api/v1/freight-requests" {})
   (fn [data _]
     [:section
      [:header.page-head [:p.kicker "Store"] [:h1 "Requests"]]
      [:button.primary {:type "button" :on-click #(shell/navigate! state "/store/requests/new")}
       "New request"]
      [w/table
       [{:key :cargo :label "Cargo" :render #(:freight-request-cargo-description %)}
        {:key :status :label "Status" :render #(name (or (:freight-request-status %) :draft))}
        {:key :open :label "" :render
         (fn [row]
           [:button.link {:type "button"
                          :on-click #(shell/navigate! state (str "/store/requests/" (:freight-request-id row) "/bids"))}
            "Bids"])}]
       (if (sequential? data) data [])]])])

(defn requests [state]
  [home state])

(defn new-request [state]
  (r/with-let [form (r/atom {:cargo-description "Mixed produce, chilled"
                             :quantity "12"
                             :quantity-unit "cases"
                             :weight-kg 4800
                             :equipment-type :reefer
                             :pickup-address "1234 17 Ave SW, Calgary"
                             :pickup-lat 51.037
                             :pickup-lng -114.085
                             :pickup-timezone "America/Edmonton"
                             :delivery-address "88 Memorial Dr NE, Calgary"
                             :delivery-lat 51.052
                             :delivery-lng -114.042
                             :delivery-timezone "America/Edmonton"
                             :pickup-window-start (+ (.now js/Date) (* 60 60 1000))
                             :pickup-window-end (+ (.now js/Date) (* 3 60 60 1000))
                             :delivery-window-start (+ (.now js/Date) (* 5 60 60 1000))
                             :delivery-window-end (+ (.now js/Date) (* 8 60 60 1000))})]
    [:section
     [:header.page-head [:h1 "New freight request"]]
     [:form
      {:on-submit (fn [e]
                    (.preventDefault e)
                    (-> (client/request :post "/api/v1/freight-requests" {:body @form})
                        (.then (fn [created]
                                 (w/post! (str "/api/v1/freight-requests/" (:freight-request-id created) "/submission")
                                          {:expected-version (:freight-request-version created)}
                                          (fn [] (shell/navigate! state "/store/requests"))
                                          state)))
                        (.catch #(swap! state assoc :error %))))}
      [w/field "Cargo" [:input {:value (:cargo-description @form)
                                :on-change #(swap! form assoc :cargo-description (.. % -target -value))}]]
      [w/field "Quantity" [:input {:value (:quantity @form)
                                   :on-change #(swap! form assoc :quantity (.. % -target -value))}]]
      [w/field "Unit" [:input {:value (:quantity-unit @form)
                               :on-change #(swap! form assoc :quantity-unit (.. % -target -value))}]]
      [w/field "Weight kg" [:input {:value (:weight-kg @form)
                                    :on-change #(swap! form assoc :weight-kg (js/parseFloat (.. % -target -value)))}]]
      [:button.primary {:type "submit"} "Save and submit"]]]))

(defn bids [state]
  (let [id (seg state 3)]
    [w/panel
     (fn []
       (-> (js/Promise.all
            #js [(client/request :get (str "/api/v1/freight-requests/" id) {})
                 (client/request :get (str "/api/v1/freight-requests/" id "/bids") {})])
           (.then (fn [arr] {:request (aget arr 0) :bids (aget arr 1)}))))
     (fn [data reload]
       [:section
        [:header.page-head [:h1 "Bids"]]
        (when (:failed data) [:p.banner (client/error-text (:failed data))])
        (for [bid (if (sequential? (:bids data)) (:bids data) [])]
          [:article.card {:key (:bid-id bid)}
           [:h2 (str (:bid-amount-cents bid) " cents")]
           [:p (name (or (:bid-status bid) :submitted))]
           (when (and (authz/permitted? (:actor @state) :bid/accept)
                      (= :open (:freight-request-status (:request data)))
                      (#{:submitted :updated} (:bid-status bid)))
             [:button.primary
              {:type "button"
               :on-click #(w/post! (str "/api/v1/freight-requests/" id "/bid-acceptance")
                                   {:bid-id (:bid-id bid)
                                    :expected-version (:freight-request-version (:request data))}
                                   reload state)}
              "Accept"])])])]))

(defn shipments [_state]
  [w/panel #(client/request :get "/api/v1/shipments" {})
   (fn [data _]
     [:section
      [:header.page-head [:h1 "Shipments"]]
      [w/table
       [{:key :status :label "Status" :render #(name (or (:shipment-operational-status %) :none))}
        {:key :open :label "" :render
         (fn [row]
           [:span
            [:button.link {:type "button"
                           :on-click #(shell/navigate! _state (str "/store/shipments/" (:shipment-id row)))}
             "Detail"]
            [:button.link {:type "button"
                           :on-click #(shell/navigate! _state (str "/store/shipments/" (:shipment-id row) "/map"))}
             "Map"]])}]
       (if (sequential? data) data [])]])])

(defn shipment [state]
  (let [id (seg state 3)]
    [w/panel #(client/request :get (str "/api/v1/shipments/" id) {})
     (fn [data _]
       [:section
        [:header.page-head [:h1 "Shipment"]]
        [:pre.mono (pr-str (dissoc data :assignment :failed))]])]))

(defn map-view [state]
  (let [id (seg state 3)]
    [w/panel
     (fn []
       (-> (js/Promise.all
            #js [(client/request :get (str "/api/v1/shipments/" id) {})
                 (client/request :get (str "/api/v1/freight-requests") {})
                 (client/request :get (str "/api/v1/shipments/" id "/location") {})])
           (.then (fn [arr]
                    (let [ship (aget arr 0)
                          requests (aget arr 1)
                          freight (first (filter #(= (:freight-request-id ship) (:freight-request-id %)) requests))]
                      {:freight freight :location (aget arr 2)})))))
     (fn [data _]
       (let [freight (:freight data)
             loc (:location data)]
         [:section
          [:header.page-head [:h1 "Map"]]
          [w/city-map
           [{:lat (:freight-request-pickup-lat freight) :lng (:freight-request-pickup-lng freight) :label "Pickup" :kind :pickup}
            {:lat (:freight-request-delivery-lat freight) :lng (:freight-request-delivery-lng freight) :label "Delivery" :kind :delivery}
            {:lat (:lat loc) :lng (:lng loc) :label (name (or (:freshness loc) :none)) :kind :truck}]]
          [:p (w/freshness-label (:recorded-at loc) (:tracking-active loc) nil (.now js/Date))]]))]))

(defn documents [_state]
  [w/panel #(client/request :get "/api/v1/documents" {})
   (fn [data _]
     [:section
      [:header.page-head [:h1 "Documents"]]
      [w/table
       [{:key :type :label "Type" :render #(name (or (:document-type %) :file))}
        {:key :file :label "File" :render #(:document-filename %)}]
       (if (sequential? data) data [])]])])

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
    :requests requests
    :new-request new-request
    :bids bids
    :shipments shipments
    :shipment shipment
    :map map-view
    :documents documents
    :payments payments
    home))
