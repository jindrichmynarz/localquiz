(ns net.mynarz.localquiz.sse
  (:require [net.mynarz.localquiz.async :refer [drain refresh-pub]]
            [net.mynarz.localquiz.config :refer [config]]
            [net.mynarz.localquiz.cpu-pool :refer [on-cpu-pool]]
            [net.mynarz.localquiz.util :as util]
            [net.mynarz.localquiz.views.common :as views]
            [charred.api :as charred]
            [clojure.core.async :as a]
            [dev.onionpancakes.chassis.core :as h]
            [starfederation.datastar.clojure.adapter.http-kit2 :as hk-adapter]
            [starfederation.datastar.clojure.api :as d*]
            [starfederation.datastar.clojure.brotli :as brotli]
            [taoensso.timbre :as log]))

(defmacro try-on-error
  [& body]
  `(try
     ~@body
     (catch Throwable ~'t
       (log/error ~'t)
       ;; Return nil when there is an error
       nil)))

(defn patch-signals!
  "Patch Datastar `signals` using the SSE generator `sse-gen`."
  [sse-gen signals]
  (->> signals
       charred/write-json-str
       (d*/patch-signals! sse-gen)))

(defn redirect!
  "Redirect the page to `url` using the SSE generator `sse-gen`. Unlike `d*/redirect!`,
  it sends no inline <script>, which the Content Security Policy blocks, but an element
  whose `data-init` expression Datastar evaluates."
  [sse-gen
   ^String url]
  (d*/patch-elements! sse-gen
                      (h/html [:div {:data-init (str "window.location.href = " (charred/write-json-str url))}])
                      {d*/selector "body"
                       d*/patch-mode d*/pm-append}))

(defn handler
  "Server-sent events handler that runs for each game update."
  [{{last-event-id "last-event-id"} :headers
    {player-game-id :game-id} :path-params
    session-id :sid
    :as request}]
  (let [game-id (or player-game-id session-id)
        ;; Refreshes and events share the channel until the next drain.
        ;; ponytail: 64 refreshes for a session pending at once block the publication.
        <ch (a/chan 64)
        ;; Keep the publication itself: after `mount/stop`, `refresh-pub` no longer refers to it,
        ;; but the connection still has to unsubscribe from it.
        publication refresh-pub
        ; Poison pill for work cancelling
        <cancel (a/chan)]
    (a/sub publication session-id <ch)
    (hk-adapter/->sse-response
      request
      {hk-adapter/write-profile (brotli/->brotli-profile)

       hk-adapter/on-open
       (fn [sse-gen]
         (log/infof "Opening a connection to game %s." game-id)
         ; Ensures at least one render on connect
         (a/>!! <ch :first-render)
         (util/thread
           (try
             (loop [last-view-hash last-event-id]
               (a/alt!!
                 [<cancel]
                 nil

                 [<ch]
                 ([item]
                  (when item
                    ;; Signals and redirects each carry something the client must
                    ;; receive, so all are sent. Refreshes re-render the current state,
                    ;; so one render covers all of them.
                    (let [{:keys [events render?]} (drain <ch item)]
                      (doseq [{:keys [redirect signals]} events]
                        (try-on-error
                          (if signals
                            (patch-signals! sse-gen signals)
                            (redirect! sse-gen redirect))))
                      ;; A redirect leaves the page, so rendering it is wasted.
                      (if (and render? (not-any? :redirect events))
                        (let [new-view-hash
                              (on-cpu-pool ; CPU work on real threads
                                ;; Covers `h/html` too, which realizes the lazy parts of the view.
                                (try-on-error
                                  (let [new-view-str (h/html (views/morph-view request))
                                        ; This is a very fast hash
                                        new-view-hash (Integer/toHexString (hash new-view-str))]
                                    ; Only send an event if the view has changed
                                    (when-not (= last-view-hash new-view-hash)
                                      (log/infof "Rendering game %s for session %s." game-id session-id)
                                      (d*/patch-elements! sse-gen
                                                          new-view-str
                                                          {d*/use-view-transition true}))
                                    new-view-hash)))]
                          ;; Throttles renders: whatever arrives meanwhile waits for the
                          ;; next drain, events included.
                          (Thread/sleep ^long (:max-refresh-ms config))
                          ;; No new hash after an error, so that the next refresh retries.
                          (recur (or new-view-hash last-view-hash)))
                        (recur last-view-hash)))))

                 ; We want work cancelling to have higher priority.
                 :priority true))
             (finally
               ;; A subscribed channel nobody reads would fill up and block the publication
               ;; for every session.
               (a/unsub publication session-id <ch)
               (a/close! <ch)
               ;; Closing does not release a put already waiting on a full channel; taking does.
               (while (a/poll! <ch))))))

       hk-adapter/on-close
       (fn [sse-gen status]
         (log/infof "Closing the session %s to game %s with status %s." session-id game-id status)
         (a/close! <cancel)
         (d*/close-sse! sse-gen))})))
