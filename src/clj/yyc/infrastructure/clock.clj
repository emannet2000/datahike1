(ns yyc.infrastructure.clock)

(defn now-ms []
  (System/currentTimeMillis))

(defn date [ms]
  (java.util.Date. (long ms)))
