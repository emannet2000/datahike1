(ns yyc.interface.api.http)

(def statuses
  {:validation 400
   :unauthenticated 401
   :forbidden 403
   :not-found 404
   :conflict 409
   :idempotency-key-reused 409
   :illegal-transition 422
   :eligibility-failed 422
   :fee-rule-unconfigured 422})

(def messages
  {:validation "The request is not valid."
   :unauthenticated "Sign in is required."
   :forbidden "This membership cannot do that."
   :not-found "That record is not available to this membership."
   :conflict "The record changed, or it already exists."
   :illegal-transition "That step is not allowed from the current status."
   :eligibility-failed "The driver is not eligible for this freight."
   :fee-rule-unconfigured "No flat fee rule is configured."
   :idempotency-key-reused "This Idempotency-Key was already used for a different request."})

(defn error-response [err]
  (let [code (or (:code err) :validation)
        details (dissoc err :code :message)]
    {:status (get statuses code 400)
     :body {:error (cond-> {:code code
                            :message (or (:message err) (messages code) "The request was rejected.")}
                     (seq details) (assoc :details details))}}))

(defn respond [outcome]
  (cond
    (nil? outcome) {:status 204 :body {}}
    (:replay outcome) {:status (or (get-in outcome [:replay :http-status]) 200)
                       :body (get-in outcome [:replay :body])}
    (:error outcome) (error-response (:error outcome))
    :else {:status (or (:http-status outcome) 200)
           :body (:result outcome)}))
