(ns yyc.ui.shell
  (:require [reagent.core :as r]
            [reagent.dom.client :as rdom]
            [reitit.frontend :as rf]
            [yyc.ui.client :as client]))

(defn navigate! [state path]
  (.pushState js/history nil "" path)
  (swap! state assoc :path path :error nil))

(defn- go [state event path]
  (.preventDefault event)
  (navigate! state path))

(defn login-panel [state {:keys [blurb]}]
  (let [form (r/atom {:email "" :password ""})]
    (fn []
      [:section.login
       [:p.kicker "YYC Brokerage"]
       [:h1 "Sign in"]
       [:p.lede blurb]
       [:form
        {:on-submit (fn [event]
                      (.preventDefault event)
                      (-> (client/request :post "/api/v1/session" {:body @form})
                          (.then (fn [data]
                                   (client/set-token! (:token data))
                                   (swap! state assoc :actor (:actor data) :error nil)))
                          (.catch (fn [err] (swap! state assoc :error err)))))}
        [:label.field [:span "Email"]
         [:input {:type "email" :value (:email @form)
                  :on-change #(swap! form assoc :email (.. % -target -value))}]]
        [:label.field [:span "Password"]
         [:input {:type "password" :value (:password @form)
                  :on-change #(swap! form assoc :password (.. % -target -value))}]]
        [:button.primary {:type "submit"} "Enter"]
        (when-let [err (:error @state)]
          [:p.banner (get-in err [:error :message])])]])))

(defn frame [state view {:keys [title nav]}]
  (let [path (:path @state)]
    [:div.shell
     [:aside.rail
      [:div.brand
       [:span.mark "YYC"]
       [:div
        [:strong title]
        [:small (:display-name (:actor @state))]]]
      [:nav
       (for [item nav]
         [:a {:key (:path item)
              :href (:path item)
              :class (when (= path (:path item)) "active")
              :on-click #(go state % (:path item))}
          (:label item)])]
      [:button.link
       {:type "button"
        :on-click (fn []
                    (client/set-token! nil)
                    (swap! state dissoc :actor))}
       "Sign out"]]
     [:main.stage
      (when-let [err (:error @state)]
        [:p.banner (or (get-in err [:error :message]) "Request failed.")])
      [view state]]]))

(defn boot [{:keys [router token-key view-for nav title blurb]}]
  (reset! client/token-key token-key)
  (let [state (r/atom {:path (.-pathname js/location)})
        root-view (fn []
                    (let [match (rf/match-by-path router (:path @state))
                          view (view-for (some-> match :data :name))]
                      (if (:actor @state)
                        [frame state view {:title title :nav nav}]
                        [login-panel state {:blurb blurb}])))]
    (.addEventListener js/window "popstate"
                       #(swap! state assoc :path (.-pathname js/location)))
    (when (client/token)
      (-> (client/request :get "/api/v1/session" {})
          (.then #(swap! state assoc :actor %))
          (.catch (fn [_] (client/set-token! nil)))))
    (rdom/render (rdom/create-root (.getElementById js/document "app"))
                 [root-view])))
