(ns steam-deck-badges.basic-auth
  "HTTP basic authentication for the relayed chat UI. The credentials are the environment variables
   AI_CHAT_USERNAME and AI_CHAT_PASSWORD (which may also be in the .env file, see `steam-deck-badges.env`).
   Without them, every request is refused, so that the chat UI is never public by accident.

   Too many failed attempts from one client address block it for a while, against guessing the password.
   Behind a reverse proxy (Apache), the client address is the last entry of X-Forwarded-For,
   which the proxy appends (anything before it came from the client and can't be trusted)."
  (:require [clojure.string :as str]
            [steam-deck-badges.env :as env])
  (:import (java.nio.charset StandardCharsets)
           (java.security MessageDigest)
           (java.time Instant)
           (java.util Base64)))


(def ^:private max-failures
  "How many failed attempts a client address may make within the block time."
  10)

(def ^:private block-millis
  "How long failed attempts are remembered, and how long a client address is blocked after too many."
  (* 15 60 1000))

(def ^:private realm "AI chat")


;; failed attempts by client address: {:count, :since (millis of the first one)}
(defonce ^:private failures+ (atom {}))


(defn ^:private log
  [& parts]
  (println (apply str (Instant/now) " AI chat auth: " (interpose " " parts))))


(defn ^:private client-address
  [{:keys [headers remote-addr]}]
  (or (some-> (get headers "x-forwarded-for")
              (str/split #",")
              last
              str/trim
              not-empty)
      remote-addr))


(defn ^:private current-failures
  "The failed attempts of the address within the block time, or nil."
  [address now]
  (let [entry (get @failures+ address)]
    (when (and entry (< (- ^long now ^long (:since entry)) ^long block-millis))
      entry)))


(defn ^:private record-failure!
  "Counts a failed attempt, and forgets the expired ones of all addresses (so that the map stays small).
   Returns the number of failed attempts of the address."
  [address now]
  (-> (swap! failures+
        (fn [failures]
          (let [current (into {}
                          (filter (fn [[_ {:keys [since]}]] (< (- ^long now ^long since) ^long block-millis)))
                          failures)]
            (update current address
              (fn [entry]
                (if entry
                  (update entry :count inc)
                  {:count 1 :since now}))))))
      (get-in [address :count])))


(defn ^:private same?
  "Compares two strings in constant time."
  [^String a ^String b]
  (MessageDigest/isEqual (.getBytes a StandardCharsets/UTF_8)
                         (.getBytes b StandardCharsets/UTF_8)))


(defn ^:private credentials
  "The username and password from the Authorization header, or nil."
  [request]
  (let [auth (get-in request [:headers "authorization"])]
    (when (and auth (str/starts-with? (str/lower-case auth) "basic "))
      (let [decoded (try
                      (String. (.decode (Base64/getDecoder) (str/trim (subs auth 6))) StandardCharsets/UTF_8)
                      (catch IllegalArgumentException _ nil))
            separator (some-> decoded (str/index-of ":"))]
        (when separator
          [(subs decoded 0 separator) (subs decoded (inc ^long separator))])))))


(def ^:private challenge
  {:status  401
   :headers {"WWW-Authenticate" (str "Basic realm=\"" realm "\", charset=\"UTF-8\"")
             "Content-Type"     "text/plain; charset=utf-8"}
   :body    "Login required"})


(defn wrap-basic-auth
  "Lets only requests with the right username and password through, without their Authorization header
   (the handler doesn't need the password). Asks the browser to log in otherwise."
  [handler]
  (fn [request]
    (let [expected-username (env/getenv "AI_CHAT_USERNAME")
          expected-password (env/getenv "AI_CHAT_PASSWORD")
          address (client-address request)
          now (System/currentTimeMillis)
          [username password] (credentials request)]
      (cond
        (or (str/blank? expected-username) (str/blank? expected-password))
        (do (log "refused" (:uri request) "- AI_CHAT_USERNAME and AI_CHAT_PASSWORD are not configured")
            {:status 503 :body "The AI chat is not configured."})

        (>= ^long (:count (current-failures address now) 0) ^long max-failures)
        (do (log "blocked" address "after too many failed attempts")
            {:status 429 :body "Too many failed login attempts. Try again later."})

        ;; no credentials yet: the browser asks for them (not a failed attempt)
        (nil? username)
        challenge

        ;; both are compared, so that the time doesn't tell whether the username was right
        (not (every? true? [(same? username expected-username) (same? password expected-password)]))
        (let [failures (record-failure! address now)]
          (log "failed login from" address (str "(" failures "/" max-failures ")"))
          challenge)

        :else
        (handler (update request :headers dissoc "authorization"))))))
