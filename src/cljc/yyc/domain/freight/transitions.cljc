(ns yyc.domain.freight.transitions)

(def table
  {[:draft :publish]         :open
   [:open :accept-bid]       :award-pending
   [:award-pending :confirm] :awarded
   [:award-pending :refuse]  :open
   [:awarded :reopen]        :open
   [:draft :cancel]          :cancelled
   [:open :cancel]           :cancelled
   [:award-pending :cancel]  :cancelled
   [:open :expire]           :expired
   [:award-pending :expire]  :expired})

(def statuses #{:draft :open :award-pending :awarded :expired :cancelled})

(def commands #{:publish :accept-bid :confirm :refuse :reopen :cancel :expire})
