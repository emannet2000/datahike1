(ns yyc.interface.api.coerce
  "Wire JSON is camelCase. Namespace keywords stay kebab. Status values stay hyphenated."
  (:require [clojure.data.json :as json]
            [clojure.string :as str])
  (:import [java.time Instant]))

(def keyword-values
  #{:organization-type :status :role :equipment-type :document-type
    :fee-rule-id :kind :currency :channel :type :close-command :progress})

(defn- kebab [s]
  (-> s
      (str/replace #"([a-z0-9])([A-Z])" "$1-$2")
      str/lower-case
      keyword))

(defn- camel [k]
  (let [full (if-let [ns (namespace k)]
               (str ns "-" (name k))
               (name k))]
    (str/replace full #"-([a-z0-9])"
                 (fn [[_ c]] (str/upper-case c)))))

(defn- uuid-string? [s]
  (and (string? s)
       (re-matches #"(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}" s)))

(defn- instant-string? [s]
  (and (string? s) (str/starts-with? s "20") (str/includes? s "T")))

(defn- instant-key? [k]
  (and (keyword? k)
       (let [n (name k)]
         (or (str/ends-with? n "-at")
             (str/includes? n "window")))))

(declare read-map write-map)

(defn- enum-key? [k]
  (when (keyword? k)
    (let [n (name k)]
      (or (contains? keyword-values k)
          (#{"role" "kind" "freshness" "currency" "channel" "type" "direction" "status"} n)
          (str/ends-with? n "-status")
          (str/ends-with? n "-type")
          (str/ends-with? n "-role")
          (str/ends-with? n "-kind")
          (str/ends-with? n "-direction")))))

(defn read-value [k v]
  (cond
    (map? v) (read-map v)
    (sequential? v) (mapv #(read-value nil %) v)
    (and (= k :quantity) (number? v)) (str (if (== v (Math/rint v)) (long v) v))
    (uuid-string? v) (parse-uuid v)
    (and (enum-key? k) (string? v) (re-matches #"[a-z][a-z0-9]*([_-][a-z0-9]+)*" v)) (keyword v)
    (and (instant-key? k) (instant-string? v))
    (try (.toEpochMilli (Instant/parse v)) (catch Throwable _ v))
    (and (keyword? k) (number? v)
         (or (str/ends-with? (name k) "-cents")
             (str/ends-with? (name k) "-ms")
             (str/ends-with? (name k) "-g")
             (= (name k) "expected-version")
             (str/ends-with? (name k) "-version")
             (= (name k) "weight-kg")))
    (long (Math/round (double v)))
    :else v))

(defn read-map [m]
  (into {}
        (map (fn [[k v]]
               (let [kk (if (keyword? k) k (kebab k))]
                 [kk (read-value kk v)])))
        m))

(defn read-json [s]
  (when (and (string? s) (not (str/blank? s)))
    (let [value (json/read-str s)]
      (cond
        (map? value) (read-map value)
        (sequential? value) (mapv #(if (map? %) (read-map %) %) value)
        :else value))))

(defn- write-value [k v]
  (cond
    (nil? v) nil
    (keyword? v) (name v)
    (uuid? v) (str v)
    (and (instant-key? k) (number? v) (> v 1e11))
    (str (Instant/ofEpochMilli (long v)))
    (map? v) (write-map v)
    (sequential? v) (mapv #(write-value nil %) v)
    :else v))

(defn write-map [m]
  (into {}
        (keep (fn [[k v]]
                (when (some? v)
                  [(if (keyword? k) (camel k) (str k))
                   (write-value k v)])))
        m))

(defn write-json [value]
  (json/write-str
   (cond
     (map? value) (write-map value)
     (sequential? value) (mapv #(write-value nil %) value)
     :else value)))
