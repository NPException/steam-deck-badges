(ns steam-deck-badges.llm-relay
  "Relays HTTP requests to an LLM server (the home-ai-chat app on a PC), which connects to this server
   via WebSocket, because it can't be reached from outside itself.

   The LLM server connects to `/connect-llm-server` with the header `Authorization: Bearer <token>`,
   where the token must equal the environment variable LLM_SERVER_TOKEN (which may also be in a .env file
   in the working directory, see `steam-deck-badges.env`). Without that variable,
   no connection is accepted. Only one LLM server is connected at a time: a new connection replaces the old one.

   Each relayed request is sent as a text message
     {\"id\": \"...\", \"request\": {\"request-method\", \"uri\", \"query-string\", \"headers\", \"body\", ...}}
   and answered with
     {\"id\": \"...\", \"response\": {\"status\", \"headers\", \"body\"}}
   where the bodies are Base64-encoded bytes (or null)."
  (:require [clojure.data.json :as json]
            [org.httpkit.server :as server]
            [steam-deck-badges.env :as env])
  (:import (java.io InputStream)
           (java.nio.charset StandardCharsets)
           (java.security MessageDigest)
           (java.time Instant)
           (java.util Base64)
           (java.util.concurrent CompletableFuture TimeoutException TimeUnit)))


(def ^:private response-timeout-seconds
  "How long a relayed request may take. The chat UI polls for LLM replies, so its requests are short."
  120)


;; the WebSocket channel of the connected LLM server, or nil
(defonce ^:private llm-server+ (atom nil))

;; the relayed requests that await their response, by id: {:channel, :result (a CompletableFuture)}
(defonce ^:private pending+ (atom {}))


(defn ^:private log
  "Prints a line with a timestamp, so that the log shows when things happened."
  [& parts]
  (println (apply str (Instant/now) " LLM relay: " (interpose " " parts))))


(defn ^:private token-problem
  "Compares the bearer token of the request with the configured one, in constant time.
   Returns nil if it's right, or else why it's not (without the token itself, which must not be logged)."
  [request]
  (let [expected (env/getenv "LLM_SERVER_TOKEN")
        auth (get-in request [:headers "authorization"])
        given (when (and auth (.startsWith ^String auth "Bearer "))
                (subs auth (count "Bearer ")))]
    (cond
      (empty? expected) "LLM_SERVER_TOKEN is not configured on this server"
      (nil? auth) "no Authorization header"
      (nil? given) "the Authorization header is not a Bearer token"
      (not (MessageDigest/isEqual (.getBytes ^String expected StandardCharsets/UTF_8)
                                  (.getBytes ^String given StandardCharsets/UTF_8))) "wrong token")))


(defn ^:private describe-connection-attempt
  "The parts of a connection attempt that show whether it arrived as a WebSocket upgrade,
   and what lies between the LLM server and this one (proxies). Not the token."
  [{:keys [headers] :as request}]
  (merge (select-keys request [:remote-addr :scheme :protocol :request-method :websocket?])
         (select-keys headers ["host" "upgrade" "connection" "sec-websocket-version"
                               "x-forwarded-for" "x-forwarded-proto" "x-real-ip" "via" "cf-connecting-ip"])
         {"sec-websocket-key"   (if (contains? headers "sec-websocket-key") "<present>" "<missing>")
          "authorization"       (if (contains? headers "authorization") "<present>" "<missing>")}))


(defn ^:private encode-bytes
  ^String [^bytes data]
  (when (and data (pos? (alength data)))
    (.encodeToString (Base64/getEncoder) data)))


(defn ^:private decode-bytes
  ^bytes [^String text]
  (when text
    (.decode (Base64/getDecoder) text)))


(defn ^:private receive-response
  "Completes the pending request that a message from the LLM server answers."
  [message]
  (let [{:strs [id response]} (try (json/read-str message)
                                   (catch Exception e
                                     (log "unreadable message from the LLM server:" (ex-message e))))]
    (if-let [{:keys [^CompletableFuture result]} (get @pending+ id)]
      (let [{:strs [status headers body]} response]
        (.complete result {:status  status
                           :headers headers
                           :body    (decode-bytes body)}))
      (log "response for an unknown request (it may have timed out):" id))))


(defn ^:private fail-pending!
  "Fails all pending requests that were sent over the channel, because it was closed."
  [channel]
  (let [failed (vec (for [[_id {:keys [^CompletableFuture result] :as entry}] @pending+
                          :when (= channel (:channel entry))]
                      (.completeExceptionally result (ex-info "LLM server disconnected" {}))))]
    (when-let [n (not-empty (filter true? failed))]
      (log "failed" (count n) "pending request(s), because the LLM server disconnected"))))


(defn connect-llm-server
  "Accepts the WebSocket connection of the LLM server, if it presents the right token."
  [request]
  (let [attempt (describe-connection-attempt request)
        problem (token-problem request)]
    (log "connection attempt:" (pr-str attempt))
    (cond
      problem
      (do (log "rejected with 401:" problem)
          {:status 401 :body "Unauthorized"})

      (not (:websocket? request))
      (do (log "rejected with 400: not a WebSocket upgrade request."
               "If the upgrade/connection headers above are missing, a proxy in front of this server dropped them.")
          {:status 400 :body "Expected a WebSocket connection"})

      :else
      (server/as-channel request
        {:on-open            (fn [channel]
                               (log "LLM server connected from" (:remote-addr request))
                               (when-let [old (first (reset-vals! llm-server+ channel))]
                                 (log "closing the previous connection")
                                 (server/close old)))
         :on-handshake-error (fn [channel]
                               (log "rejected with 400: invalid WebSocket handshake (Sec-WebSocket-Key)")
                               (server/send! channel {:status 400 :body "Bad Sec-WebSocket-Key header"} true))
         :on-receive         (fn [_channel message]
                               (if (string? message)
                                 (receive-response message)
                                 (log "ignored a binary message from the LLM server")))
         :on-close           (fn [channel status]
                               (log "LLM server disconnected, status" status)
                               (compare-and-set! llm-server+ channel nil)
                               (fail-pending! channel))}))))


(defn ^:private serialize-request
  [request]
  (let [body (some-> ^InputStream (:body request) .readAllBytes)]
    (-> (select-keys request [:request-method :uri :query-string :headers :scheme
                              :server-name :server-port :remote-addr :protocol])
        (assoc :body (encode-bytes body)))))


(defn ^:private send-result!
  "Sends the response of the LLM server to the HTTP client, or an error if there is none."
  [http-channel request started-ns response ^Throwable error]
  (let [response (cond
                   (nil? error) response
                   (instance? TimeoutException error) {:status 504 :body "The LLM server didn't respond in time."}
                   :else {:status 502 :body "The LLM server disconnected."})
        sent? (server/send! http-channel response)]
    (log (name (:request-method request)) (:uri request) "->" (:status response)
         (str "(" (quot (- (System/nanoTime) ^long started-ns) 1000000) " ms)")
         (cond
           (instance? TimeoutException error) "timed out"
           error (str "failed: " (ex-message error))
           :else "")
         (if sent? "" "(the client was gone)"))))


(defn relay-request
  "Passes the request on to the connected LLM server, and responds with its response asynchronously."
  [request]
  (if-let [ws-channel @llm-server+]
    (let [started-ns (System/nanoTime)
          id (str (random-uuid))
          result (CompletableFuture.)
          message (json/write-str {:id id :request (serialize-request request)})]
      (swap! pending+ assoc id {:channel ws-channel :result result})
      (when-not (server/send! ws-channel message)
        (.completeExceptionally result (ex-info "LLM server disconnected" {})))
      (server/as-channel request
        {:on-open (fn [http-channel]
                    (-> result
                        (.orTimeout response-timeout-seconds TimeUnit/SECONDS)
                        (.whenComplete (fn [response error]
                                         (swap! pending+ dissoc id)
                                         (send-result! http-channel request started-ns response error)))))}))
    (do (log (name (:request-method request)) (:uri request) "-> 503 (the LLM server is not connected)")
        {:status 503 :body "The LLM server is not connected."})))
