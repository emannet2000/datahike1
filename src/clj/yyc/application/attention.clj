(ns yyc.application.attention
  (:require [yyc.application.support :as support]
            [yyc.domain.attention :as attention]
            [yyc.domain.ai :as ai]
            [yyc.infrastructure.datahike.pull :as pull]))

(defn attention [conn actor]
  (or (support/guard actor :exception/acknowledge)
      {:result (attention/items (pull/attention-source @conn))}))

(defn recommend [conn actor body]
  (or (support/guard actor :exception/acknowledge)
      {:result (ai/recommend {:question (:question body)
                              :attention-items (attention/items (pull/attention-source @conn))
                              :shipments (pull/list-shipments @conn)
                              :requests (pull/list-freight @conn)})}))
