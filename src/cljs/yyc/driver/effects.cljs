(ns yyc.driver.effects
  "The only place the driver build reads navigator.geolocation.")

(defn watch-position! [on-point on-error]
  (if-let [geo (some-> js/navigator .-geolocation)]
    (.watchPosition geo
                    (fn [pos]
                      (on-point {:lat (.. pos -coords -latitude)
                                 :lng (.. pos -coords -longitude)
                                 :accuracy-m (.. pos -coords -accuracy)
                                 :recorded-at (.now js/Date)
                                 :client-key (str (random-uuid))}))
                    (fn [err] (on-error (.-message err)))
                    #js {:enableHighAccuracy true :maximumAge 4000})
    (do (on-error "This browser has no location service.") nil)))

(defn clear-watch! [watch-id]
  (when (and watch-id (some-> js/navigator .-geolocation))
    (.clearWatch js/navigator.geolocation watch-id)))
