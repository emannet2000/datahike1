(ns yyc.domain.dispatch.transitions)

(def table
  {[:confirmed :cancel] :cancelled
   [:confirmed :fail]   :failed})

(def statuses #{:confirmed :cancelled :failed})

(def commands #{:cancel :fail})
