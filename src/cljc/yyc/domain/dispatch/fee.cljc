(ns yyc.domain.dispatch.fee)

(defn compute
  "OPEN formula. A missing rule is a data result, not a default percent.
   The only legal configured shape is {:fee-rule/id :flat :flat-cents <long >= 0>}."
  [rule carrier-amount-cents]
  (cond
    (nil? rule)
    {:error {:code :fee-rule-unconfigured}}

    (not (pos? carrier-amount-cents))
    {:error {:code :validation}}

    :else
    (if (and (= :flat (:fee-rule/id rule))
             (nat-int? (:flat-cents rule)))
      {:fee-cents (:flat-cents rule)
       :fee-rule-id :flat
       :store-amount-cents (+ carrier-amount-cents (:flat-cents rule))}
      {:error {:code :fee-rule-unconfigured}})))
