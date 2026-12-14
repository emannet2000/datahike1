(ns yyc.ui.attention)

(defn attention-home
  "Hiccup for the broker home. Titles come from the attention projection."
  [items]
  [:section.attention
   [:header.page-head
    [:p.kicker "Operations center"]
    [:h1 "What requires attention"]
    [:p.count (str (count items) " waiting")]]
   (if (seq items)
     (into [:ol.items]
           (map-indexed
            (fn [idx item]
              [:li.item {:class (name (or (:severity item) :attention))
                         :key (or (:exception-id item)
                                  (:freight-request-id item)
                                  (:shipment-id item)
                                  idx)}
               [:h2 (:title item)]
               [:p.kind (name (:kind item))]])
            items))
     [:p.empty "Nothing is waiting on you."])])
