(ns yyc.domain.transition)

(defn move
  "One interpreter for every status table. A missing edge is :illegal-transition."
  [table from command]
  (if-let [to (get table [from command])]
    {:to to}
    {:error {:code :illegal-transition :from from :command command}}))
