(ns net.mynarz.localquiz.async
  (:require [clojure.core.async :as a]
            [mount.core :refer [defstate]]))

(defstate refresh-channel
  "Async channel for refresh signals."
  :start (a/chan 64))

(defn drain
  "Takes `item` and every item waiting in `ch`. Returns the events, which the client must
  receive, in order, and whether any item asks to re-render the view, which one render
  then covers."
  [ch item]
  (loop [acc {:events [] :render? false}
         item item]
    (if (nil? item)
      acc
      (recur (if (or (:redirect item) (:signals item))
               (update acc :events conj item)
               (assoc acc :render? true))
             (a/poll! ch)))))

(defstate refresh-pub
  "Publication of refresh signals for each session ID."
  :start (a/pub refresh-channel :session-id))
