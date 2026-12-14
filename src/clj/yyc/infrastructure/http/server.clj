(ns yyc.infrastructure.http.server
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [org.httpkit.server :as http-kit]
            [ring.middleware.resource :refer [wrap-resource]]
            [yyc.infrastructure.datahike.conn :as conn]
            [yyc.infrastructure.outbox.dispatcher :as dispatcher]
            [yyc.infrastructure.seed :as seed]
            [yyc.interface.api.routes :as routes])
  (:gen-class))

(def db-id #uuid "00000000-0000-4000-8000-00000000db01")

(defn- spa [req]
  (let [uri (:uri req)
        page (cond
               (or (= uri "/store") (str/starts-with? uri "/store/")) "public/store/index.html"
               (or (= uri "/driver") (str/starts-with? uri "/driver/")) "public/driver/index.html"
               :else "public/index.html")
        body (io/resource page)]
    (if body
      {:status 200
       :headers {"content-type" "text/html; charset=utf-8"}
       :body (slurp body)}
      {:status 404 :body "missing index"})))

(defn app [ctx]
  (let [api (routes/handler ctx)]
    (wrap-resource
     (fn [req]
       (if (str/starts-with? (:uri req) "/api/")
         (api req)
         (spa req)))
     "public")))

(defn quiet-logs! []
  (try
    (require 'replikativ.logging)
    (when-let [set-level (resolve 'replikativ.logging/set-level!)]
      (set-level :warn))
    (catch Throwable _ nil)))

(defn start!
  [{:keys [port path secret storage]}]
  (quiet-logs!)
  (let [cfg (conn/config path db-id)
        connection (conn/open! cfg)
        ctx {:conn connection
             :jwt-secret secret
             :storage-path storage}]
    (seed/ensure! connection)
    (dispatcher/start! connection)
    {:conn connection
     :ctx ctx
     :server (http-kit/run-server (app ctx) {:port port :legacy-return-value? false})}))

(defn -main [& _]
  (let [port (Long/parseLong (or (System/getenv "PORT") "8080"))
        path (or (System/getenv "YYC_DB_PATH") ".data/yyc")
        secret (or (System/getenv "YYC_JWT_SECRET") "yyc-dev-secret-change-me")
        storage (or (System/getenv "YYC_STORAGE_PATH") ".data/files")
        started (start! {:port port :path path :secret secret :storage storage})]
    (println "YYC brokerage listening on" port)
    @(promise)
    started))
