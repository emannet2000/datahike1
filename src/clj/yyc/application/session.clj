(ns yyc.application.session
  (:require [buddy.hashers :as hashers]
            [buddy.sign.jwt :as jwt]
            [yyc.infrastructure.datahike.pull :as pull])
  (:import [java.time Instant]))

(def token-ttl-seconds (* 12 60 60))

(defn issue [secret actor]
  (jwt/sign {:sub (str (:user-id actor))
             :membership-id (str (:membership-id actor))
             :exp (-> (Instant/now) (.plusSeconds token-ttl-seconds) (.getEpochSecond))}
            secret
            {:alg :hs256}))

(defn unsign [secret token]
  (try
    (jwt/unsign token secret {:alg :hs256})
    (catch Throwable _ nil)))

(defn login [conn secret {:keys [email password membership-id]}]
  (let [user (pull/user-by-email @conn email)
        memberships (when user
                      (filterv #(= :active (:membership/status %))
                               (pull/memberships-for-user @conn (:user/id user))))
        password-ok? (and user
                          (= :active (:user/status user))
                          (string? password)
                          (hashers/verify password (:user/password-hash user)))]
    (cond
      (not password-ok?)
      {:error {:code :unauthenticated}}

      (and membership-id
           (not (some #(= membership-id (:membership/id %)) memberships)))
      {:error {:code :forbidden}}

      (and (nil? membership-id) (not= 1 (count memberships)))
      {:error {:code :validation
               :field :membership-id
               :memberships (mapv #(select-keys % [:membership/id :membership/role
                                                   :organization-id :organization/legal-name])
                                  memberships)}}

      :else
      (let [chosen (if membership-id
                     (first (filter #(= membership-id (:membership/id %)) memberships))
                     (first memberships))
            actor (pull/actor @conn (:membership/id chosen))]
        (if actor
          {:result {:token (issue secret actor) :actor actor}}
          {:error {:code :unauthenticated}})))))

(defn current [conn token-claims]
  (when-let [mid (some-> (:membership-id token-claims) parse-uuid)]
    (pull/actor @conn mid)))
