(ns yyc.broker.views
  (:require [reagent.core :as r]
            [yyc.domain.authz :as authz]
            [yyc.ui.attention :as attention]
            [yyc.ui.client :as client]
            [yyc.ui.shell :as shell]
            [yyc.ui.widgets :as w]))

(defn- rows [data]
  (cond
    (sequential? data) data
    (map? (:drivers data)) (:drivers data)
    (map? (:items data)) (:items data)
    :else []))

(defn home [state]
  [w/panel #(client/request :get "/api/v1/broker/attention" {})
   (fn [data _]
     [:section
      (if (:failed data)
        [:p.banner (client/error-text (:failed data))]
        (attention/attention-home (if (sequential? data) data [])))
      [:p.actions
       [:button.link {:type "button" :on-click #(shell/navigate! state "/dispatch")}
        "Open dispatch"]]])])

(defn dispatch [state]
  [w/panel #(client/request :get "/api/v1/shipments" {})
   (fn [data _]
     [:section
      [:header.page-head [:p.kicker "Board"] [:h1 "Dispatch"]]
      [w/table
       [{:key :id :label "Shipment" :render #(subs (str (:shipment-id %)) 0 8)}
        {:key :status :label "Status" :render #(:shipment-operational-status %)}
        {:key :track :label "Tracking" :render #(str (:shipment-tracking-active %))}]
       (if (sequential? data) data [])]
      (when (:failed data) [:p.banner (client/error-text (:failed data))])])])

(defn fleet [_state]
  [w/panel #(client/request :get "/api/v1/fleet/locations" {})
   (fn [data _]
     [:section
      [:header.page-head [:p.kicker "Live"] [:h1 "Fleet"]]
      [w/city-map (for [row (if (sequential? data) data [])]
                    {:lat (:lat row) :lng (:lng row) :kind :truck
                     :label (str (or (:freshness row) "") " " (subs (str (:shipment-id row)) 0 8))})]
      [:p.muted "Pins are the latest stored fixes. A missing pin means no fix has been recorded."]])])

(defn bidding [state]
  [w/panel #(client/request :get "/api/v1/freight-requests" {})
   (fn [data reload]
     (let [requests (if (sequential? data) data [])
           actor (:actor @state)]
       [:section
        [:header.page-head [:p.kicker "Market"] [:h1 "Bidding"]]
        (when (:failed data) [:p.banner (client/error-text (:failed data))])
        (for [req requests]
          [:article.card {:key (:freight-request-id req)}
           [:h2 (:freight-request-cargo-description req)]
           [:p (:freight-request-status req) " · " (:freight-request-equipment-type req)
            " · v" (:freight-request-version req)]
           [:p.muted (:freight-request-pickup-address req) " → " (:freight-request-delivery-address req)]
           (when (and (authz/permitted? actor :freight/publish)
                      (= :draft (:freight-request-status req))
                      (:freight-request-submitted-at req))
             [:button.primary
              {:type "button"
               :on-click #(w/post! (str "/api/v1/freight-requests/" (:freight-request-id req) "/publication")
                                   {:expected-version (:freight-request-version req)}
                                   reload state)}
              "Publish"])
           (when (and (authz/permitted? actor :assignment/confirm)
                      (= :award-pending (:freight-request-status req)))
             [:div.row
              [:button.primary
               {:type "button"
                :on-click #(w/post! (str "/api/v1/freight-requests/" (:freight-request-id req) "/assignment-confirmation")
                                    {:expected-version (:freight-request-version req)
                                     :bid-id (:freight-request-accepted-bid req)}
                                    reload state)}
               "Confirm accepted bid"]
              [:button
               {:type "button"
                :on-click #(w/post! (str "/api/v1/freight-requests/" (:freight-request-id req) "/assignment-refusal")
                                    {:expected-version (:freight-request-version req)
                                     :bid-id (:freight-request-accepted-bid req)}
                                    reload state)}
               "Refuse"]])])]))])

(defn stores [_state]
  [w/panel #(client/request :get "/api/v1/organizations" {})
   (fn [data _]
     [:section
      [:header.page-head [:h1 "Stores and carriers"]]
      [w/table
       [{:key :name :label "Name" :render #(:organization-legal-name %)}
        {:key :type :label "Type" :render #(:organization-type %)}
        {:key :status :label "Status" :render #(:organization-status %)}]
       (filter #(not= "broker" (:organization-type %)) (if (sequential? data) data []))]])])

(defn drivers [_state]
  [w/panel #(client/request :get "/api/v1/drivers" {})
   (fn [data _]
     [:section
      [:header.page-head [:h1 "Drivers and vehicles"]]
      [:h2 "Drivers"]
      [w/table
       [{:key :id :label "Driver" :render #(get-in % [:user :user-display-name] (:driver-id %))}
        {:key :status :label "Status" :render #(:driver-status %)}]
       (rows (:drivers data))]
      [:h2 "Vehicles"]
      [w/table
       [{:key :plate :label "Plate" :render #(:vehicle-plate %)}
        {:key :eq :label "Equipment" :render #(:vehicle-equipment-type %)}
        {:key :status :label "Status" :render #(:vehicle-status %)}]
       (:vehicles data)]])])

(defn finance [_state]
  [w/panel #(client/request :get "/api/v1/payments" {})
   (fn [data _]
     [:section
      [:header.page-head [:p.kicker "Obligations"] [:h1 "Finance"]]
      [:p.muted "Amounts are copied from the completed shipment. This screen does not recompute a fee."]
      [w/table
       [{:key :dir :label "Direction" :render #(:payment-direction %)}
        {:key :cents :label "Cents" :render #(:payment-amount-cents %)}
        {:key :status :label "Status" :render #(:payment-status %)}]
       (if (sequential? data) data [])]])])

(defn documents [_state]
  [w/panel #(client/request :get "/api/v1/documents" {})
   (fn [data _]
     [:section
      [:header.page-head [:h1 "Documents"]]
      [w/table
       [{:key :type :label "Type" :render #(:document-type %)}
        {:key :file :label "File" :render #(:document-filename %)}
        {:key :exp :label "Expires" :render #(str (:document-expires-on %))}]
       (if (sequential? data) data [])]])])

(defn- name-or [v]
  (if (keyword? v) (name v) (str v)))

(defn messages [_state]
  [w/panel #(client/request :get "/api/v1/notifications" {})
   (fn [data reload]
     [:section
      [:header.page-head [:h1 "Messages"]]
      (for [note (if (sequential? data) data [])]
        [:article.card {:key (:notification-id note)}
         [:h2 (name-or (:notification-kind note))]
         [:p (str (:payload note))]
         (when-not (:notification-read-at note)
           [:button {:type "button"
                     :on-click #(w/post! (str "/api/v1/notifications/" (:notification-id note) "/read")
                                         {} reload nil)}
            "Mark read"])])
      (when (empty? (if (sequential? data) data []))
        [:p.muted "No messages."])])])

(defn reports [_state]
  [w/panel #(client/request :get "/api/v1/reports/summary" {})
   (fn [data _]
     [:section
      [:header.page-head [:h1 "Reports"]]
      [:pre.mono (pr-str data)]])])

(defn assistant [state]
  (let [question (r/atom "summarize today")
        answer (r/atom nil)]
    (fn []
      [:section
       [:header.page-head [:p.kicker "Advisory"] [:h1 "Assistant"]]
       [:p.muted "A recommendation does not change a shipment, a bid, or a payment."]
       [:textarea {:value @question :on-change #(reset! question (.. % -target -value))}]
       [:button.primary
        {:type "button"
         :on-click #(-> (client/request :post "/api/v1/assistant/recommendation" {:body {:question @question}})
                        (.then (fn [data] (reset! answer data)))
                        (.catch (fn [err] (swap! state assoc :error err))))}
        "Ask"]
       (when @answer
         [:article.card
          [:h2 (:recommendation-kind @answer)]
          [:p (:recommendation-text @answer)]
          [:p.muted "Suggested command: " (str (:recommendation-suggested-command @answer))]])])))

(defn settings [state]
  (r/with-let [fee (r/atom "2500")
               threshold (r/atom "")]
    [w/panel #(client/request :get "/api/v1/settings" {})
     (fn [data reload]
       [:section
        [:header.page-head [:h1 "Settings"]]
        (if (authz/permitted? (:actor @state) :settings/write)
          [:div
           [:form
            {:on-submit (fn [e]
                          (.preventDefault e)
                          (w/send! :put "/api/v1/settings/fee-rule"
                                   {:fee-rule-id :flat :flat-cents (js/parseInt @fee 10)}
                                   reload state))}
            [w/field "Flat fee in cents"
             [:input {:value @fee :on-change #(reset! fee (.. % -target -value))}]]
            [:button.primary {:type "submit"} "Install flat fee"]]
           [:form
            {:on-submit (fn [e]
                          (.preventDefault e)
                          (when (seq @threshold)
                            (w/send! :put "/api/v1/settings/gps"
                                     {:threshold-ms (js/parseInt @threshold 10)}
                                     reload state)))}
            [w/field "GPS stale after milliseconds. Leave blank to keep freshness unconfigured."
             [:input {:value @threshold :on-change #(reset! threshold (.. % -target -value))}]]
            [:button {:type "submit"} "Save GPS setting"]]
           [:pre.mono (pr-str (dissoc data :failed))]]
          [:p "A broker admin membership is required to change settings."])])]))

(defn view-for [name]
  (case name
    :home home
    :dispatch dispatch
    :fleet fleet
    :bidding bidding
    :stores stores
    :drivers drivers
    :finance finance
    :documents documents
    :messages messages
    :reports reports
    :assistant assistant
    :settings settings
    home))
