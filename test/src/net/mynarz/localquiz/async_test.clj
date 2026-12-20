(ns net.mynarz.localquiz.async-test
  (:require [net.mynarz.localquiz.async :as async]
            [clojure.core.async :as a]
            [clojure.test :refer [deftest is]]))

(deftest drain
  (let [ch (a/chan 8)]
    (doseq [item [{:session-id "sid" :redirect "/"}
                  {:session-id "sid"}
                  {:session-id "sid" :signals {:error ""}}]]
      (a/>!! ch item))
    ;; Events are kept in order; refreshes coalesce into one render.
    (is (= {:events [{:session-id "sid" :redirect "/"}
                     {:session-id "sid" :signals {:error ""}}]
            :render? true}
           (async/drain ch {:session-id "sid"})))
    (is (nil? (a/poll! ch)))
    (is (= {:events [] :render? false}
           (async/drain ch nil)))))
