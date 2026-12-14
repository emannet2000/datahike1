(ns yyc.interface.http-test
  (:require [buddy.hashers :as hashers]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [datahike.api :as d]
            [yyc.infrastructure.datahike.conn :as conn]
            [yyc.infrastructure.datahike.pull :as pull]
            [yyc.infrastructure.outbox.dispatcher :as dispatcher]
            [yyc.infrastructure.seed :as seed]
            [yyc.infrastructure.ws.hub :as hub]
            [yyc.interface.api.coerce :as coerce]
            [yyc.interface.api.routes :as routes]))

(def secret "yyc-test-secret")
(def fast-hash
  (hashers/derive "yyc-demo" {:alg :pbkdf2+sha256 :iterations 80}))

(defn boot []
  (let [connection (conn/memory!)
        storage (str "/tmp/yyc-files-" (random-uuid))]
    (d/transact connection {:tx-data (seed/demo-tx-data fast-hash (System/currentTimeMillis))})
    {:conn connection
     :storage storage
     :handler (routes/handler {:conn connection
                               :jwt-secret secret
                               :storage-path storage})}))

(defn call [handler method uri {:keys [token body key]}]
  (let [raw (when (some? body) (coerce/write-json body))
        response (handler {:request-method method
                           :uri uri
                           :headers (cond-> {"content-type" "application/json"
                                             "accept" "application/json"}
                                      token (assoc "authorization" (str "Bearer " token))
                                      key (assoc "idempotency-key" key))
                           :body (when raw (java.io.ByteArrayInputStream. (.getBytes ^String raw "UTF-8")))})]
    (assoc response
           :json (when (string? (:body response))
                   (try (coerce/read-json (:body response))
                        (catch Throwable _ (:body response)))))))

(defn code [response]
  (let [value (get-in response [:json :error :code])]
    (cond
      (keyword? value) value
      (string? value) (keyword value)
      :else value)))

(defn login [handler email]
  (:token (:json (call handler :post "/api/v1/session"
                       {:body {:email email :password "yyc-demo"}}))))

(defn post [handler token uri body]
  (call handler :post uri {:token token :body body :key (str (random-uuid))}))

(deftest only-the-driver-build-mentions-geolocation
  (doseq [file (file-seq (io/file "src/cljs"))
          :when (and (.isFile file)
                     (str/ends-with? (.getName file) ".cljs")
                     (not (str/includes? (.getPath file) "/driver/")))]
    (is (not (str/includes? (slurp file) "geolocation"))
        (.getPath file))))

(deftest authorization-and-workflow
  (let [{:keys [conn handler]} (boot)
        flor (login handler "flor@yyc.example")
        ada (login handler "ada@market.example")
        mia (login handler "mia@market.example")
        sam (login handler "sam@northline.example")
        lee (login handler "lee@northline.example")
        cara (login handler "cara@northline.example")
        open (str "/api/v1/freight-requests/" seed/open-id)
        bids (post handler ada (str open "/bid-acceptance")
                   {:bid-id seed/bid-id :expected-version 1})]
    (testing "store owner accepts the open bid"
      (is (= 200 (:status bids)) (pr-str (:json bids)))
      (is (= :award-pending (:freight-request-status (:json bids)))))
    (testing "store staff cannot accept"
      (let [again (post handler mia (str open "/bid-acceptance")
                        {:bid-id seed/kai-bid-id :expected-version 2})]
        (is (= 403 (:status again)))
        (is (= :forbidden (code again)))))
    (testing "a driver cannot list bids"
      (let [listed (call handler :get (str open "/bids") {:token sam})]
        (is (= 404 (:status listed)))
        (is (= :not-found (code listed)))))
    (testing "a driver cannot read another driver's bid"
      (let [hidden (call handler :get (str "/api/v1/bids/" seed/bid-id) {:token lee})]
        (is (= 404 (:status hidden)))))
    (testing "a carrier admin cannot submit a bid"
      (let [denied (post handler cara (str open "/bids")
                         {:amount-cents 1000 :vehicle-id seed/sam-vehicle-id})]
        (is (= 403 (:status denied)))
        (is (= :forbidden (code denied)))))
    (testing "confirm without a flat fee is unconfigured and writes nothing"
      (let [denied (post handler flor (str open "/assignment-confirmation")
                         {:bid-id seed/bid-id :expected-version 2})
            still (call handler :get open {:token flor})]
        (is (= 422 (:status denied)))
        (is (= :fee-rule-unconfigured (code denied)))
        (is (= :award-pending (:freight-request-status (:json still))))))
    (testing "broker admin installs the flat fee and confirms that accepted bid"
      (let [fee (call handler :put "/api/v1/settings/fee-rule"
                      {:token flor :key (str (random-uuid))
                       :body {:fee-rule-id :flat :flat-cents 2500}})
            confirmed (post handler flor (str open "/assignment-confirmation")
                            {:bid-id seed/bid-id :expected-version 2})]
        (is (= 200 (:status fee)) (pr-str (:json fee)))
        (is (= 200 (:status confirmed)) (pr-str (:json confirmed)))
        (is (= :awarded (:freight-request-status (:json confirmed))))
        (is (= 2500 (:assignment-fee-cents (:json confirmed))))
        (is (= 187500 (:assignment-store-amount-cents (:json confirmed))))))
    (let [shipment-id (->> (pull/list-shipments @conn)
                           (some #(when (= seed/open-id (:shipment/freight-request %))
                                    (:shipment/id %))))
          ship-path (str "/api/v1/shipments/" shipment-id)
          other (call handler :post "/api/v1/organizations"
                       {:token flor :key (str (random-uuid))
                        :body {:legal-name "Other Market" :organization-type :store}})
          other-id (:organization-id (:json other))
          _ (call handler :post "/api/v1/drivers"
                  {:token flor :key (str (random-uuid))
                   :body {:email "bea@other.example" :password "yyc-demo"
                          :display-name "Bea" :role :store_owner
                          :organization-id other-id}})
          bea (login handler "bea@other.example")]
      (testing "another store cannot see the shipment, its location, or its bids"
        (is (= 404 (:status (call handler :get ship-path {:token bea}))))
        (is (= 404 (:status (call handler :get (str ship-path "/location") {:token bea}))))
        (is (= 404 (:status (call handler :get (str ship-path "/location/history") {:token bea}))))
        (is (= 404 (:status (call handler :get (str open "/bids") {:token bea})))))
      (testing "broker and store cannot post GPS, and a driver cannot post while tracking is off"
        (is (= 403 (:status (post handler flor "/api/v1/gps/locations"
                                  {:shipment-id shipment-id
                                   :points [{:lat 51.05 :lng -114.07 :recorded-at (System/currentTimeMillis)
                                             :client-key "a"}]}))))
        (is (= 403 (:status (post handler ada "/api/v1/gps/locations"
                                  {:shipment-id shipment-id
                                   :points [{:lat 51.05 :lng -114.07 :recorded-at (System/currentTimeMillis)
                                             :client-key "b"}]}))))
        (let [early (post handler sam "/api/v1/gps/locations"
                          {:shipment-id shipment-id
                           :points [{:lat 51.05 :lng -114.07 :recorded-at (System/currentTimeMillis)
                                     :client-key "c"}]})]
          (is (= 422 (:status early)))
          (is (= :illegal-transition (code early))))
        (let [other-driver (post handler lee "/api/v1/gps/locations"
                                 {:shipment-id shipment-id
                                  :points [{:lat 51.05 :lng -114.07 :recorded-at (System/currentTimeMillis)
                                            :client-key "d"}]})]
          (is (= 404 (:status other-driver)))))
      (testing "broker can read the fleet and a store cannot"
        (is (= 200 (:status (call handler :get "/api/v1/fleet/locations" {:token flor}))))
        (is (= 403 (:status (call handler :get "/api/v1/fleet/locations" {:token ada})))))
      (testing "confirming a different bid is an illegal transition"
        (let [wrong (post handler flor (str open "/assignment-confirmation")
                          {:bid-id seed/kai-bid-id :expected-version 3})]
          (is (= 422 (:status wrong)))
          (is (= :illegal-transition (code wrong)))))
      (testing "the driver runs the shipment, submits the POD, and the broker verifies"
        (let [steps ["tracking/start" "arrival-at-pickup" "pickup-confirmation"
                     "transit-start" "arrival-at-delivery"]
              versions (reductions (fn [version command]
                                     (let [response (post handler sam (str ship-path "/" command)
                                                          {:expected-version version})]
                                       (is (= 200 (:status response)) (str command " " (:json response)))
                                       (:shipment-version (:json response))))
                                   0
                                   steps)
              pod (post handler sam "/api/v1/documents"
                        {:filename "pod.txt"
                         :content-type "text/plain"
                         :document-type :proof-of-delivery
                         :shipment-id shipment-id
                         :content-base64 "cG9k"})
              delivered (post handler sam (str ship-path "/proof-of-delivery")
                              {:expected-version (last versions)
                               :document-id (:document-id (:json pod))})
              verified (post handler flor (str ship-path "/verification")
                             {:expected-version (:shipment-version (:json delivered))})]
          (is (= 200 (:status pod)) (pr-str (:json pod)))
          (is (= 200 (:status delivered)) (pr-str (:json delivered)))
          (is (= :delivered (:shipment-operational-status (:json delivered))))
          (is (= false (:shipment-tracking-active (:json delivered))))
          (is (= 200 (:status verified)) (pr-str (:json verified)))
          (is (= :completed (:shipment-operational-status (:json verified))))
          (dispatcher/sweep! conn)
          (let [payments (:json (call handler :get "/api/v1/payments" {:token flor}))
                again (dispatcher/sweep! conn)
                payments-again (:json (call handler :get "/api/v1/payments" {:token flor}))]
            (is (= #{:store-charge :carrier-payout}
                   (set (map #(keyword (:payment-direction %)) payments))))
            (is (= 2 (count payments-again)))
            (is (some #(= 187500 (:payment-amount-cents %)) payments))
            (is (some #(= 185000 (:payment-amount-cents %)) payments))
            (is (nil? again)))))
      (testing "changing the fee does not rewrite the frozen assignment"
        (call handler :put "/api/v1/settings/fee-rule"
              {:token flor :key (str (random-uuid))
               :body {:fee-rule-id :flat :flat-cents 9000}})
        (let [assignment (pull/assignment @conn (:assignment-id (pull/freight @conn seed/open-id)))]
          (is (= 2500 (:assignment/fee-cents assignment)))
          (is (= 185000 (:assignment/carrier-amount-cents assignment)))))
      (testing "a failed shipment subscribe sends one error and no later location"
        (let [frames (atom [])
              client {:actor {:user-id (random-uuid)
                              :organization-id other-id
                              :organization-type :store
                              :role :store_owner
                              :driver-id nil}
                      :subs (atom #{})
                      :send #(swap! frames conj %)}]
          (hub/register! client)
          (hub/on-message conn client {:type :subscribe :channel :shipment :shipment-id shipment-id})
          (hub/publish! conn {:type :location.updated :shipment-id shipment-id :lat 51.0 :lng -114.0})
          (hub/unregister! client)
          (is (= [{:type :error :code :not-found}] @frames))))
      (testing "a store cannot subscribe to the fleet"
        (let [frames (atom [])
              client {:actor {:role :store_owner :organization-type :store :organization-id seed/store-id}
                      :subs (atom #{})
                      :send #(swap! frames conj %)}]
          (hub/on-message conn client {:type :subscribe :channel :fleet})
          (is (= :forbidden (:code (first @frames)))))))))
