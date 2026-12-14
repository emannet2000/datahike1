(ns yyc.ui.widgets
  (:require [reagent.core :as r]
            [yyc.domain.gps.freshness :as freshness]
            [yyc.ui.client :as client]))

(def bounds {:min-lat 50.90 :max-lat 51.18 :min-lng -114.25 :max-lng -113.90})

(defn xy [lat lng w h]
  (let [lat (or lat 51.05)
        lng (or lng -114.07)]
    [(* w (/ (- lng (:min-lng bounds)) (- (:max-lng bounds) (:min-lng bounds))))
     (* h (- 1 (/ (- lat (:min-lat bounds)) (- (:max-lat bounds) (:min-lat bounds)))))]))

(defn city-map
  "Offline Calgary plot. Coordinates come from the records passed in."
  [pins]
  (let [w 640 h 420]
    [:svg.map-svg {:viewBox (str "0 0 " w " " h) :role "img" :aria-label "Calgary map"}
     [:rect.basemap {:width w :height h}]
     [:path.river {:d "M40 300 C 140 250, 220 280, 300 220 S 460 140, 600 120"}]
     [:text.city-label {:x 24 :y 36} "Calgary"]
     (for [[idx pin] (map-indexed vector pins)
           :when (and (:lat pin) (:lng pin))
           :let [[x y] (xy (:lat pin) (:lng pin) w h)]]
       [:g {:key idx}
        [:circle {:cx x :cy y :r 7 :class (name (or (:kind pin) :pin))}]
        [:text.pin-label {:x (+ x 10) :y (+ y 4)} (or (:label pin) "")]])]))

(defn freshness-label [recorded tracking threshold now]
  (let [state (freshness/classify recorded now tracking threshold)]
    [:span.fresh {:class (name state)} (name state)]))

(defn banner [err]
  (when err
    [:p.banner (client/error-text err)]))

(defn table [columns rows]
  [:table.data
   [:thead
    [:tr (for [col columns] [:th {:key (:key col)} (:label col)])]]
   [:tbody
    (if (seq rows)
      (for [[idx row] (map-indexed vector rows)]
        [:tr {:key (or (:id row) idx)}
         (for [col columns]
           [:td {:key (:key col)}
            (if-let [render (:render col)]
              (render row)
              (str (get row (:key col))))])])
      [:tr [:td {:colSpan (count columns)} "Nothing here yet."]])]])

(defn field [label control]
  [:label.field [:span label] control])

(defn use-fetch [state path]
  (r/with-let [_ (client/request :get path {})
               _ (let [p (client/request :get path {})]
                   (.then p (fn [data] (swap! state assoc :page data :error nil)))
                   (.catch p (fn [err] (swap! state assoc :error err :page nil))))]
    nil))

(defn load-into [atom path]
  (-> (client/request :get path {})
      (.then (fn [data] (reset! atom data)))
      (.catch (fn [err] (reset! atom {:error err})))))

(defn panel
  "Loads once, then again when the returned reload function runs."
  [loader render]
  (let [data (r/atom :loading)
        load (fn []
               (-> (loader)
                   (.then #(reset! data %))
                   (.catch #(reset! data {:failed %}))))]
    (r/create-class
     {:component-did-mount (fn [_] (load))
      :reagent-render (fn []
                        (if (= :loading @data)
                          [:p.muted "Loading"]
                          (render @data load)))})))

(defn send! [method path body reload state]
  (-> (client/request method path {:body body})
      (.then (fn [_]
               (when state (swap! state dissoc :error))
               (when reload (reload))))
      (.catch #(when state (swap! state assoc :error %)))))

(defn post! [path body reload state]
  (send! :post path body reload state))
