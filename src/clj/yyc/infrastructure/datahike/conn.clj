(ns yyc.infrastructure.datahike.conn
  (:require [datahike.api :as d]
            [yyc.infrastructure.datahike.schema :as schema]))

(defn config
  ([path] (config path (random-uuid)))
  ([path id]
   {:store {:backend :file
            :path path
            :id id}
    :schema-flexibility :write
    :keep-history? true
    :name "yyc"}))

(defn memory-config []
  {:store {:backend :memory
           :id (random-uuid)}
   :schema-flexibility :write
   :keep-history? true})

(defn open!
  "Creates the database when it is missing, installs schema once, and connects."
  [cfg]
  (when-not (d/database-exists? cfg)
    (d/create-database cfg))
  (let [conn (d/connect cfg)]
    (when-not (d/q '[:find ?e . :where [?e :db/ident :organization/id]] @conn)
      (d/transact conn {:tx-data schema/attributes}))
    conn))

(defn memory! []
  (open! (memory-config)))

(defn delete! [cfg]
  (when (d/database-exists? cfg)
    (d/delete-database cfg)))
