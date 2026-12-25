(ns net.mynarz.localquiz.actions.moderator-test
  (:require [net.mynarz.localquiz.actions.moderator :as moderator]
            [net.mynarz.localquiz.crypto :as crypto]
            [net.mynarz.localquiz.game :as game]
            [net.mynarz.localquiz.test-fixtures :as fixtures]
            [clojure.java.io :as io]
            [clojure.string :as string]
            [clojure.test :refer [are deftest is use-fixtures]])
  (:import (java.io File)))

(use-fixtures :each fixtures/test-db)

(deftest parse-questions
  (are [questions-file key?] (let [questions (-> questions-file io/resource io/as-file)]
                               (key? (moderator/parse-questions-file questions)))
       "questions/empty.edn" :error
       "questions/questions.edn" :success
       "questions/network.edn" :success
       ; The :related of a network may loop,
       "questions/network_cycle.edn" :success
       ; but every node must be reachable from the root.
       "questions/network_unreachable.edn" :error))

(defn- asked-questions
  "Create a game from `data` and return the texts of its first `n` questions as asked."
  [data n]
  (let [file (doto (File/createTempFile "questions" ".edn")
               .deleteOnExit
               (spit (pr-str data)))
        redirect (atom nil)]
    (with-redefs [net.mynarz.localquiz.actions.common/refresh-session!
                  (fn [_ event] (reset! redirect (:redirect event)))
                  game/schedule-timeout (fn [_])]
      (moderator/create-game! {:parameters {:multipart {:question-file {:tempfile file}
                                                        :number-of-questions n}}
                               :sid (crypto/random-unguessable-uid)
                               :tempura/tr fixtures/tr})
      (let [game-id (string/replace @redirect "/host/" "")]
        (vec (repeatedly n (fn []
                             (game/next-question! game-id)
                             (:text (game/current-question game-id)))))))))

(deftest create-game!-question-order
  (let [texts (mapv str (range 100))
        data {:questions (mapv #(hash-map :type :yesno :text %) texts)}]
    (is (= (subvec texts 0 50) (asked-questions (assoc data :ordered? true) 50)))
    (is (not= (subvec texts 0 50) (asked-questions data 50)))))
