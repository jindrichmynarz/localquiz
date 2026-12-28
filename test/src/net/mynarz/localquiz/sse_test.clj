(ns net.mynarz.localquiz.sse-test
  (:require [net.mynarz.localquiz.async :refer [refresh-channel refresh-pub]]
            [net.mynarz.localquiz.config :refer [config]]
            [net.mynarz.localquiz.sse :as sse]
            [net.mynarz.localquiz.views.common :as views]
            [clojure.core.async :as a]
            [clojure.string :as string]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [mount.core :as mount]
            [starfederation.datastar.clojure.adapter.http-kit2 :as hk-adapter]
            [starfederation.datastar.clojure.adapter.test :as test-adapter]
            [taoensso.timbre :as log]))

(use-fixtures :each
  (fn [f]
    (mount/start #'config #'refresh-channel #'refresh-pub)
    (try (log/with-min-level :fatal (f)) ; The errors are intentional.
         (finally (mount/stop)))))

(defn- connect!
  "Open an SSE connection for `sid`. Returns its recorded events and a function closing it,
  which returns :blocked if that hangs."
  [^String sid]
  (let [sse-gen (test-adapter/->sse-recorder)
        opts (with-redefs [hk-adapter/->sse-response (fn [_ opts] opts)]
               (sse/handler {:sid sid}))]
    ((hk-adapter/on-open opts) sse-gen)
    {:events (:!rec sse-gen)
     :close! #(deref (future ((hk-adapter/on-close opts) sse-gen 1000)) 3000 :blocked)}))

(defn- eventually
  "Test if `pred` becomes true within 3 seconds."
  [pred]
  (loop [tries 150]
    (cond (pred) true
          (zero? tries) false
          :else (do (Thread/sleep 20) (recur (dec tries))))))

(defn- refresh!
  "Publish `events`. Returns :blocked if the publication does not accept them."
  [events]
  (deref (future (run! (partial a/>!! refresh-channel) events)) 3000 :blocked))

(defn- published?
  "Test if the publication still delivers to other sessions."
  []
  (let [<other (a/sub refresh-pub "other" (a/chan 1))]
    (refresh! [{:session-id "other"}])
    (some? (first (a/alts!! [<other (a/timeout 3000)])))))

(defn- sent?
  [{:keys [events]} ^String text]
  (eventually (fn [] (some #(string/includes? % text) @events))))

(deftest failed-render-keeps-refreshing
  (let [renders (atom 0)]
    (with-redefs [views/morph-view
                  (fn [_]
                    (if (= 1 (swap! renders inc))
                      ;; Lazy, so it fails only when converted to HTML.
                      [:div (map (fn [_] (throw (ex-info "Failed render" {}))) [1])]
                      [:div "recovered"]))]
      (let [{:keys [close!]
             :as connection} (connect! "sid")]
        (is (eventually #(pos? @renders)))
        (refresh! (repeat 200 {:session-id "sid"}))
        (is (sent? connection "recovered"))
        (is (published?))
        (is (not= :blocked (close!)))))))

(deftest failed-send-keeps-refreshing
  (let [patch-signals! sse/patch-signals!]
    (with-redefs [views/morph-view (constantly [:div])
                  sse/patch-signals! (fn [sse-gen signals]
                                       (if (:fail signals)
                                         (throw (ex-info "Failed send" {}))
                                         (patch-signals! sse-gen signals)))]
      (let [{:keys [close!]
             :as connection} (connect! "sid")]
        (refresh! [{:session-id "sid" :signals {:fail true}}])
        (refresh! (repeat 200 {:session-id "sid" :signals {:status "recovered"}}))
        (is (sent? connection "recovered"))
        (is (published?))
        (is (not= :blocked (close!)))))))

(deftest closing-releases-publication
  (testing "A connection closed while its channel is full does not block other sessions."
    (let [rendering (promise)
          resume (promise)]
      (with-redefs [views/morph-view (fn [_]
                                       (deliver rendering true)
                                       (deref resume 5000 nil)
                                       [:div])]
        (let [{:keys [close!]} (connect! "sid")]
          (is (deref rendering 3000 false))
          ;; More than the connection's channel holds, fewer than fill the publication too.
          (refresh! (repeat 100 {:session-id "sid"}))
          (let [closing (future (close!))]
            (Thread/sleep 50)
            (deliver resume true)
            (is (not= :blocked @closing)))
          (is (published?)))))))
