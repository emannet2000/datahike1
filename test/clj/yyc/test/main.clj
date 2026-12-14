(ns yyc.test.main
  (:require [clojure.test :as t]
            [yyc.infrastructure.http.server :as server]
            yyc.domain.core-test))

(defn- load-integration []
  (server/quiet-logs!)
  (require 'yyc.infrastructure.flow-test)
  (require 'yyc.interface.http-test))

(defn -main [& _]
  (load-integration)
  (let [{:keys [fail error]} (t/run-all-tests #"yyc\..*-test")]
    (shutdown-agents)
    (System/exit (if (zero? (+ fail error)) 0 1))))
