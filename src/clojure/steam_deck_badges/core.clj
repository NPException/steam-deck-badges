(ns steam-deck-badges.core
  (:require [org.httpkit.server :as server]
            [reitit.ring :as ring]
            [ring.middleware.params :as mw-params]
            [steam-deck-badges.badge :as badge]
            [steam-deck-badges.basic-auth :as basic-auth]
            [steam-deck-badges.env :as env]
            [steam-deck-badges.llm-relay :as llm-relay])
  (:gen-class))

(defn ^:private compatibility-badge
  [{:keys [path-params query-params] :as _request}]
  (let [app-id (:app-id path-params)
        size   (parse-long (get query-params "size" ""))]
    (if-let [badge-bytes (some-> (parse-long app-id)
                                 (badge/badge-for-app size))]
      {:status  200
       :headers {"Content-Type"  "image/png"
                 "Cache-Control" (str "public, immutable, max-age=" badge/one-day-in-seconds)}
       :body    badge-bytes}
      {:status 404})))

;; The params middleware is only on the badge route, because it consumes the body of form requests,
;; which the relayed requests need as-is.
(def ^:private router
  (ring/router
    [["/compatibility-badge/{app-id}.png" {:name       :route/compatibility-badge
                                           :middleware [mw-params/wrap-params]
                                           :get        {:handler compatibility-badge}}]
     ["/connect-llm-server" {:name :route/connect-llm-server
                             :get  {:handler llm-relay/connect-llm-server}}]
     ;; everything of the chat UI is relayed to the LLM server, after logging in
     ["/ai-chat" {:middleware [basic-auth/wrap-basic-auth]}
      ["" {:name :route/ai-chat :handler llm-relay/relay-request}]
      ["/*path" {:name :route/ai-chat-path :handler llm-relay/relay-request}]]]))

(def ^:private ring-handler
  (ring/ring-handler
    router
    (ring/create-default-handler)))

(defn ^:private print-request [req]
  (print "Request: ")
  (prn (select-keys req [:server-name :server-port :uri :query-string :scheme :request-method])))

(defn ^:private wrap-log-request
  [handler]
  (fn
    ([request]
     (print-request request)
     (handler request))
    ([request respond raise]
     (print-request request)
     (handler request respond raise))))

(defn -main
  "starts the server on a given :port (default 8080).
   Reads environment variables from a .env file in the working directory first."
  [& {:strs [port debug]
      :or   {port  "8080"
             debug "false"}
      :as   _args}]
  (env/load-dotenv!)
  (println "Starting server at port" port)
  (server/run-server
    (cond-> #'ring-handler
      (parse-boolean debug) wrap-log-request)
    {:port     (Integer/parseInt port)
     ;; relayed chat messages can carry several large images
     :max-body (* 128 1024 1024)
     ;; the LLM server's responses arrive as WebSocket messages, with Base64-encoded bodies
     :max-ws   (* 192 1024 1024)}))

(comment

  (def stop-server! (-main))

  ;
  )