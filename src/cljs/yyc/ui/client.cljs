(ns yyc.ui.client
  (:require [clojure.string :as str]))

(def token-key (atom "yyc-token"))

(defn token []
  (.getItem js/sessionStorage @token-key))

(defn set-token! [value]
  (if value
    (.setItem js/sessionStorage @token-key value)
    (.removeItem js/sessionStorage @token-key)))

(defn- camel [k]
  (str/replace (name k) #"-([a-z0-9])" (fn [[_ c]] (str/upper-case c))))

(defn- kebab [s]
  (-> s
      (str/replace #"([A-Z])" "-$1")
      str/lower-case
      keyword))

(defn- walk-out [v]
  (cond
    (map? v) (into {} (map (fn [[k val]] [(camel k) (walk-out val)])) v)
    (sequential? v) (mapv walk-out v)
    (keyword? v) (name v)
    :else v))

(defn- enum-key? [k]
  (when (keyword? k)
    (let [n (name k)]
      (or (#{"role" "kind" "freshness" "currency" "channel" "type" "direction"} n)
          (str/ends-with? n "-status")
          (str/ends-with? n "-type")
          (str/ends-with? n "-role")
          (str/ends-with? n "-kind")
          (str/ends-with? n "-direction")))))

(defn- walk-in
  ([v] (walk-in nil v))
  ([k v]
   (cond
     (map? v) (into {} (map (fn [[key val]]
                              (let [kk (kebab (name key))]
                                [kk (walk-in kk val)]))
                            v))
     (sequential? v) (mapv #(walk-in nil %) v)
     (and (enum-key? k) (string? v) (re-matches #"[a-z][a-z0-9]*([_-][a-z0-9]+)*" v))
     (keyword v)
     :else v)))

(defn request
  [method path {:keys [body]}]
  (js/Promise.
   (fn [resolve reject]
     (let [headers #js {"accept" "application/json"}]
       (when body (aset headers "content-type" "application/json"))
       (when-let [t (token)]
         (aset headers "authorization" (str "Bearer " t)))
       (when (#{:post :put :patch} method)
         (aset headers "idempotency-key" (str (random-uuid))))
       (-> (js/fetch path
                     #js {:method (str/upper-case (name method))
                          :headers headers
                          :body (when body (.stringify js/JSON (clj->js (walk-out body))))})
           (.then (fn [resp]
                    (-> (.text resp)
                        (.then (fn [text]
                                 (let [data (if (seq text)
                                              (walk-in (js->clj (.parse js/JSON text) :keywordize-keys true))
                                              {})]
                                   (if (.-ok resp)
                                     (resolve data)
                                     (reject data))))))))
           (.catch reject))))))

(defn error-text [err]
  (or (get-in err [:error :message])
      "The request was rejected."))
