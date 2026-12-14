(ns yyc.domain.exception.rules
  (:require [clojure.string :as str]))

(def progress-order
  [:awaiting-pickup :at-pickup :picked-up :in-transit :at-delivery :delivered :completed])

(def detectors
  [{:kind :pickup-delay
    :severity :urgent
    :responsible-party :broker-driver
    :needs-threshold true
    :dedupe [:pickup-delay :shipment/id]
    :when {:type :window-exceeded
           :window :freight-request/pickup-window-end
           :statuses #{:awaiting-pickup :at-pickup}}}
   {:kind :delivery-delay
    :severity :urgent
    :responsible-party :broker-driver
    :needs-threshold true
    :dedupe [:delivery-delay :shipment/id]
    :when {:type :window-exceeded
           :window :freight-request/delivery-window-end
           :before-status :delivered}}
   {:kind :unexpected-stop
    :severity :urgent
    :responsible-party :broker
    :needs-threshold true
    :dedupe [:unexpected-stop :shipment/id :location/recorded-at]
    :when {:type :fix-older-than
           :requires-tracking true
           :statuses #{:awaiting-pickup :at-pickup :picked-up :in-transit}}}
   {:kind :missing-pod
    :severity :attention
    :responsible-party :broker-driver
    :needs-threshold true
    :dedupe [:missing-pod :shipment/id]
    :when {:type :status-held
           :status :at-delivery
           :since :delivery-event/arrived-delivery}}
   {:kind :tracking-paused
    :severity :attention
    :responsible-party :broker
    :needs-threshold false
    :dedupe [:tracking-paused :event/id]
    :when {:type :event-is
           :event :shipment.tracking-stopped
           :cause :driver}}
   {:kind :assignment-needs-replacement
    :severity :urgent
    :responsible-party :broker
    :needs-threshold false
    :dedupe [:replacement :assignment/id]
    :when {:type :event-in
           :events #{:assignment.cancelled :assignment.failed}}}
   {:kind :assignment-eligibility-failed
    :severity :urgent
    :responsible-party :broker
    :needs-threshold false
    :dedupe [:eligibility :freight-request/id :bid/id]
    :when {:type :event-is :event :assignment.eligibility-failed}}
   {:kind :payment-overdue
    :severity :attention
    :responsible-party :broker-store
    :needs-threshold true
    :dedupe [:payment-overdue :payment/id]
    :when {:type :payment-unposted}}
   {:kind :document-expired
    :severity :attention
    :responsible-party :broker-carrier
    :needs-threshold false
    :dedupe [:document-expired :document/id]
    :when {:type :document-expired}}
   {:kind :reported-problem
    :severity :attention
    :responsible-party :broker
    :needs-threshold false
    :dedupe [:reported :shipment/id :event/id]
    :when {:type :event-is :event :problem.reported}}])

(def kinds (set (map :kind detectors)))

(defn- before-status? [status cutoff]
  (let [idx (zipmap progress-order (range))]
    (and (contains? idx status)
         (< (get idx status) (get idx cutoff)))))

(defn clause-matches? [when ctx rule]
  (let [ship (:shipment ctx)
        status (:shipment/operational-status ship)
        closed (:shipment/closed-as ship)
        threshold (:exception-rule/threshold-ms rule)
        now (:now ctx)]
    (case (:type when)
      :window-exceeded
      (let [window (get (:request ctx) (:window when))]
        (boolean
         (and (nil? closed)
              (number? window)
              (number? threshold)
              (if-let [statuses (:statuses when)]
                (contains? statuses status)
                true)
              (if-let [before (:before-status when)]
                (before-status? status before)
                true)
              (> now (+ window threshold)))))

      :fix-older-than
      (let [recorded (get-in ctx [:latest-fix :location-update/recorded-at])]
        (boolean
         (and (nil? closed)
              (:shipment/tracking-active ship)
              (contains? (:statuses when) status)
              (number? recorded)
              (number? threshold)
              (> now (+ recorded threshold)))))

      :status-held
      (let [since (get ctx (:since when))]
        (boolean
         (and (nil? closed)
              (= status (:status when))
              (number? since)
              (number? threshold)
              (> now (+ since threshold)))))

      :event-is
      (boolean
       (and (= (:event when) (get-in ctx [:event :event/name]))
            (or (nil? (:cause when))
                (= (:cause when) (get-in ctx [:event :event/payload :cause])))))

      :event-in
      (contains? (:events when) (get-in ctx [:event :event/name]))

      :payment-unposted
      (let [payment (:payment ctx)
            since (or (:payment/recorded-at payment) (:now ctx))]
        (boolean
         (and payment
              (#{:obligation :pending} (:payment/status payment))
              (number? threshold)
              (number? since)
              (> now (+ since threshold)))))

      :document-expired
      (let [expires (get-in ctx [:document :document/expires-on])]
        (boolean (and expires (number? now) (< expires now))))

      false)))

(defn- dedupe-part [token ctx]
  (case token
    :shipment/id (str (get-in ctx [:shipment :shipment/id]))
    :freight-request/id (str (get-in ctx [:request :freight-request/id]))
    :location/recorded-at (str (get-in ctx [:latest-fix :location-update/recorded-at]))
    :event/id (str (get-in ctx [:event :event/id]))
    :assignment/id (str (get-in ctx [:assignment :assignment/id]
                                (get-in ctx [:event :event/payload :assignment-id])))
    :bid/id (str (get-in ctx [:bid :bid/id]
                         (get-in ctx [:event :event/payload :bid-id])))
    :payment/id (str (get-in ctx [:payment :payment/id]))
    :document/id (str (get-in ctx [:document :document/id]))
    (name token)))

(defn dedupe-string [path ctx]
  (str/join ":" (map #(dedupe-part % ctx) path)))

(defn interpret
  "Returns an exception draft or nil. A disabled rule or a nil threshold
   (when the detector needs one) returns nothing. Speed-below-threshold is OPEN."
  [{:keys [needs-threshold] :as detector} ctx]
  (let [rule (:rule ctx)
        clause (:when detector)]
    (when (and (:exception-rule/enabled rule)
               (or (not needs-threshold)
                   (some? (:exception-rule/threshold-ms rule)))
               (clause-matches? clause ctx rule))
      {:exception/kind (:kind detector)
       :exception/severity (:severity detector)
       :exception/status :open
       :exception/responsible-party (:responsible-party detector)
       :exception/dedupe-key (dedupe-string (:dedupe detector) ctx)
       :exception/detected-at (:now ctx)
       :exception/description (name (:kind detector))
       :exception/shipment (get-in ctx [:shipment :shipment/id])
       :exception/freight-request (get-in ctx [:request :freight-request/id])})))

(defn interpret-all
  "Runs every detector. Callers drop drafts whose dedupe key is already open."
  [ctx rules-by-kind]
  (vec
   (keep (fn [detector]
           (interpret detector (assoc ctx :rule (get rules-by-kind (:kind detector)))))
         detectors)))
