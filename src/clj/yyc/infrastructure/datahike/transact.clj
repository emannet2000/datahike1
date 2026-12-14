(ns yyc.infrastructure.datahike.transact
  (:require [datahike.api :as d]
            [yyc.infrastructure.datahike.pull :as pull]
            [yyc.infrastructure.datahike.tx-fns :as tx-fns]))

(defn explain
  "Walks a Datahike exception to a YYC error, a replay, or a CAS/unique conflict."
  [throwable]
  (loop [ex throwable]
    (when ex
      (let [data (ex-data ex)]
        (cond
          (:yyc/replay data) {:replay (:yyc/replay data)}
          (:yyc/error data) {:error (:yyc/error data)}
          (#{:transact/cas :transact/unique :transact/upsert} (:error data))
          {:error {:code :conflict}}
          :else (recur (ex-cause ex)))))))

(defn run-decision!
  "Runs a registry function inside one Datahike transaction.
   The function sees the db at the start of that transaction."
  [conn ident command]
  (let [f (get tx-fns/registry ident)]
    (when (nil? f)
      (throw (ex-info "Unknown transaction function" {:ident ident})))
    (try
      (let [_tx (d/transact conn {:tx-data [[:db.fn/call f command]]})]
        (or (pull/outcome @conn command)
            {:result nil :http-status 200}))
      (catch Throwable e
        (or (explain e)
            (throw e))))))
