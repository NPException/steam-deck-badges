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
           (java.util Base64)
           (java.util.concurrent CompletableFuture TimeoutException TimeUnit)))


(def ^:private response-timeout-seconds
  "How long a relayed request may take. The chat UI polls for LLM replies, so its requests are short."
  120)


;; the WebSocket channel of the connected LLM server, or nil
(defonce ^:private llm-server+ (atom nil))

;; the relayed requests that await their response, by id: {:channel, :result (a CompletableFuture)}
(defonce ^:private pending+ (atom {}))


(defn ^:private token-valid?
  "Compares the bearer token of the request with the configured one, in constant time."
  [request]
  (let [expected (env/getenv "LLM_SERVER_TOKEN")
        auth (get-in request [:headers "authorization"] "")
        given (when (.startsWith ^String auth "Bearer ")
                (subs auth (count "Bearer ")))]
    (boolean
      (and (seq expected)
           given
           (MessageDigest/isEqual (.getBytes ^String expected StandardCharsets/UTF_8)
                                  (.getBytes ^String given StandardCharsets/UTF_8))))))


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
                                     (println "LLM relay: unreadable message:" (ex-message e))))]
    (when-let [{:keys [^CompletableFuture result]} (get @pending+ id)]
      (let [{:strs [status headers body]} response]
        (.complete result {:status  status
                           :headers headers
                           :body    (decode-bytes body)})))))


(defn ^:private fail-pending!
  "Fails all pending requests that were sent over the channel, because it was closed."
  [channel]
  (doseq [[_id {:keys [^CompletableFuture result] :as entry}] @pending+
          :when (= channel (:channel entry))]
    (.completeExceptionally result (ex-info "LLM server disconnected" {}))))


(defn connect-llm-server
  "Accepts the WebSocket connection of the LLM server, if it presents the right token."
  [request]
  (cond
    (not (token-valid? request))
    {:status 401 :body "Unauthorized"}

    (not (:websocket? request))
    {:status 400 :body "Expected a WebSocket connection"}

    :else
    (server/as-channel request
      {:on-open    (fn [channel]
                     (println "LLM relay: LLM server connected")
                     (when-let [old (first (reset-vals! llm-server+ channel))]
                       (server/close old)))
       :on-receive (fn [_channel message]
                     (when (string? message)
                       (receive-response message)))
       :on-close   (fn [channel status]
                     (println "LLM relay: LLM server disconnected, status" status)
                     (compare-and-set! llm-server+ channel nil)
                     (fail-pending! channel))})))


(defn ^:private serialize-request
  [request]
  (let [body (some-> ^InputStream (:body request) .readAllBytes)]
    (-> (select-keys request [:request-method :uri :query-string :headers :scheme
                              :server-name :server-port :remote-addr :protocol])
        (assoc :body (encode-bytes body)))))


(defn ^:private send-result!
  "Sends the response of the LLM server to the HTTP client, or an error if there is none."
  [http-channel response ^Throwable error]
  (server/send! http-channel
    (cond
      (nil? error) response
      (instance? TimeoutException error) {:status 504 :body "The LLM server didn't respond in time."}
      :else {:status 502 :body "The LLM server disconnected."})))


(defn relay-request
  "Passes the request on to the connected LLM server, and responds with its response asynchronously."
  [request]
  (if-let [ws-channel @llm-server+]
    (let [id (str (random-uuid))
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
                                         (send-result! http-channel response error)))))}))
    {:status 503 :body "The LLM server is not connected."}))
