(ns yyc.interface.api.middleware.auth
  (:require [clojure.string :as str]
            [yyc.application.session :as session]
            [yyc.interface.api.coerce :as coerce]
            [yyc.interface.api.http :as http]))

(defn- bearer [req]
  (let [header (get-in req [:headers "authorization"])]
    (when (and (string? header) (str/starts-with? (str/lower-case header) "bearer "))
      (str/trim (subs header 7)))))

(defn- token [req]
  (or (bearer req)
      (get-in req [:query-params "token"])
      (get-in req [:query-params :token])))

(defn wrap-auth [handler ctx]
  (fn [req]
    (let [public? (and (= :post (:request-method req))
                       (= "/api/v1/session" (:uri req)))]
      (if public?
        (handler req)
        (if-let [claims (some->> (token req) (session/unsign (:jwt-secret ctx)))]
          (if-let [actor (session/current (:conn ctx) claims)]
            (handler (assoc req :actor actor))
            (http/error-response {:code :unauthenticated}))
          (http/error-response {:code :unauthenticated}))))))

(defn wrap-json [handler]
  (fn [req]
    (try
      (let [raw (when (:body req) (slurp (:body req)))
            parsed (when (seq raw) (coerce/read-json raw))
            resp (handler (assoc req :raw-body (or raw "") :body-params (or parsed {})))]
        (cond
          (nil? resp) nil
          (or (map? (:body resp)) (sequential? (:body resp)))
          (-> resp
              (update :body coerce/write-json)
              (update :headers merge {"content-type" "application/json; charset=utf-8"}))
          :else resp))
      (catch Throwable t
        (let [resp (if (and (.getMessage t) (str/includes? (str/lower-case (.getMessage t)) "json"))
                     (http/error-response {:code :validation :message "The body is not valid JSON."})
                     (throw t))]
          (-> resp
              (update :body coerce/write-json)
              (update :headers merge {"content-type" "application/json; charset=utf-8"})))))))

(defn wrap-errors [handler]
  (fn [req]
    (try
      (handler req)
      (catch Throwable _
        {:status 500
         :headers {"content-type" "application/json; charset=utf-8"}
         :body (coerce/write-json {:error {:code "internal"
                                           :message "The request could not be completed."}})}))))
