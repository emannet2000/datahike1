(ns yyc.domain.ai
  (:require [clojure.string :as str]))

(defn- mentions? [question words]
  (let [q (str/lower-case (or question ""))]
    (boolean (some #(str/includes? q %) words))))

(defn recommend
  "Text in, recommendation map out. This function does not transact.
   Applying a suggestion is a later human command. The audit actor is that human."
  [{:keys [question attention-items shipments requests]}]
  (let [items (or attention-items [])
        delays (filter #(= :delivery-delay (:exception-kind %)) items)
        awards (filter #(= :award-pending (:kind %)) items)
        pods (filter #(= :pod-awaiting-verification (:kind %)) items)
        active (remove #(#{:completed :delivered} (:shipment/operational-status %))
                       (or shipments []))]
    (cond
      (mentions? question ["summary" "today" "brief"])
      {:recommendation/kind :daily-summary
       :recommendation/text
       (str "Attention items: " (count items)
            ". Award approvals waiting: " (count awards)
            ". Proof of delivery waiting: " (count pods)
            ". Active shipments in view: " (count active)
            ". These figures come from the loaded records. Nothing was changed.")
       :recommendation/suggested-command nil}

      (mentions? question ["delay" "late" "stop"])
      {:recommendation/kind :delay-investigation
       :recommendation/text
       (if (seq delays)
         (str (count delays) " delivery-delay exception"
              (when (not= 1 (count delays)) "s")
              " are open. Review them on the home screen before contacting a driver.")
         "No delivery-delay exception is in the loaded attention list. Check the fleet map for a stale fix before opening a new exception.")
       :recommendation/suggested-command nil}

      (mentions? question ["driver" "who" "recommend" "assign"])
      {:recommendation/kind :driver-suggestion
       :recommendation/text
       "Eligibility is a yes or no gate on the bid, not a ranking. Compare the bids the store can already see. This note does not select a bid."
       :recommendation/suggested-command nil}

      (mentions? question ["price" "fee" "rate" "bid"])
      {:recommendation/kind :pricing-flag
       :recommendation/text
       "The store amount is the carrier bid plus the configured flat fee. A missing fee rule blocks confirmation. This note does not compute a percent and does not change a price."
       :recommendation/suggested-command nil}

      :else
      {:recommendation/kind :operational-question
       :recommendation/text
       (str "I can summarize attention (" (count items)
            " item" (when (not= 1 (count items)) "s")
            "), look at delay exceptions, or remind you that confirmation freezes the flat fee. Ask one of those. I will not change a shipment, a bid, or a payment.")
       :recommendation/suggested-command nil
       :recommendation/context-counts
       {:attention (count items)
        :requests (count (or requests []))
        :shipments (count (or shipments []))}})))


