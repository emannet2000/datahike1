(ns yyc.domain.bidding.transitions)

(def table
  {[:submitted :revise]   :updated
   [:updated :revise]     :updated
   [:submitted :withdraw] :withdrawn
   [:updated :withdraw]   :withdrawn
   [:submitted :accept]   :accepted
   [:updated :accept]     :accepted
   [:submitted :reject]   :rejected
   [:updated :reject]     :rejected
   [:submitted :expire]   :expired
   [:updated :expire]     :expired
   [:rejected :rebid]     :submitted
   [:expired :rebid]      :submitted})

(def live-bid-status? #{:submitted :updated})

(def statuses #{:submitted :updated :withdrawn :accepted :rejected :expired})

(def commands #{:revise :withdraw :accept :reject :expire :rebid})

(defn release-to
  "Refuse returns the accepted bid to a live status. Withdrawn has no rebid edge."
  [bid]
  (if (= 1 (:bid/revision bid)) :submitted :updated))
