(ns net.mynarz.localquiz.integration.game-test
  (:require [net.mynarz.localquiz.db :as db]
            [net.mynarz.localquiz.crypto :as crypto]
            [net.mynarz.localquiz.game :as game]
            [net.mynarz.localquiz.question-spec :as qs]
            [net.mynarz.localquiz.test-fixtures :as fixtures]
            [clojure.test :refer [are deftest is testing use-fixtures]]
            [datahike.api :as d]))

(defn -create-game!
  [^String game-id]
  (game/create-game! game-id (crypto/random-unguessable-uid) [(pr-str fixtures/question)]))

(defn get-player-db-id
  [^String player-name]
  (d/q '[:find ?player .
         :in $ ?player-name
         :where [?player :player/name ?player-name]]
        @db/db-conn
        player-name))

(defn get-player-id
  [^String player-name]
  (d/q '[:find ?player-id .
         :in $ ?player-name
         :where [?player :player/name ?player-name]
                [?player :player/id ?player-id]]
       @db/db-conn
       player-name))

(defn db-empty?
  "Test if the database is empty."
  []
  (->> @db/db-conn
       (d/q '[:find ?e ?a ?v
              :where [?e ?a ?v]
              (not (or [?e :db/ident _] ; Exclude schema entities which all have :db/ident.
                       [?e :db/txInstant _]))])
       empty?))

(defn game-deleted?
  [^String game-id]
  (->> game-id
       (d/q '[:find (pull ?game [*])
              :in $ ?game-id
              :where [?game :game/id ?game-id]]
            @db/db-conn)
       seq
       not))

(def multiple-question
  "A multiple-choice question whose first choice (index 0) is correct."
  {:type :multiple
   :choices [{:text "A" :correct? true} {:text "B"}]})

(defn create-question-game!
  "Create a fresh game already in :question with `multiple-question` as the current
  question, one player per entry in `answers`, and each player's answer recorded."
  [^String game-id answers]
  (d/transact db/db-conn
              [{:game/id game-id
                :game/moderator (crypto/random-unguessable-uid)
                :game/state :question
                :game/questions-total 1
                :game/current-question (pr-str multiple-question)
                :game/question-asked-at (java.util.Date.)
                :game/players (vec (map-indexed
                                     (fn [i _] {:player/id (str game-id "-p" i)
                                                :player/name (str "P" i)
                                                :player/score 0.0})
                                     answers))}])
  (d/transact db/db-conn
              [{:db/id [:game/id game-id]
                :game/answers (vec (map-indexed
                                    (fn [i answer] {:answer/player [:player/id (str game-id "-p" i)]
                                                    :answer/answer answer})
                                    answers))}]))

(defn player-total
  "The :player/score of player `player-name` in game `game-id`."
  [^String game-id
   ^String player-name]
  (d/q '[:find ?score .
         :in $ ?game-id ?player-name
         :where [?game :game/id ?game-id]
                [?game :game/players ?player]
                [?player :player/name ?player-name]
                [?player :player/score ?score]]
       @db/db-conn
       game-id
       player-name))

(use-fixtures :once fixtures/test-db)

(deftest time-out
  (let [game-id (crypto/random-unguessable-uid)
        custom-id (crypto/random-unguessable-uid)]
    (-create-game! game-id)
    (game/create-game! custom-id (crypto/random-unguessable-uid) [(pr-str fixtures/question)] [] 10)
    (is (= (:question-time-out net.mynarz.localquiz.config/config) (game/time-out game-id)))
    (is (= 10 (game/time-out custom-id)))))

(deftest get-game-state
  (is (= (game/get-game-state fixtures/game-id) :new)))

(deftest player-in-game?
  (is (game/player-in-game? fixtures/game-id (get-player-id "Jane"))))

(deftest player-name-in-game?
  (are [player-name] (game/player-name-in-game? fixtures/game-id player-name)
       "Jane"
       "JANE")
  (is (not (game/player-name-in-game? fixtures/game-id "Angela"))))

(deftest lobby
  (is (= (set (game/lobby fixtures/game-id))
         #{"Jane" "Bob"}))
  (let [player-name "Latecomer"]
    (d/transact db/db-conn [{:db/id [:game/id fixtures/game-id]
                              :game/players [{:player/id (crypto/random-unguessable-uid)
                                              :player/name player-name}]}])
    (is (= (last (game/lobby fixtures/game-id)) player-name))))

(deftest join-game!-emoji-name
  (let [game-id (crypto/random-unguessable-uid)
        ;; Surrogate pair plus a ZWJ sequence, which spans several code points.
        player-name "Zoë 🎉👩‍💻"]
    (-create-game! game-id)
    (game/join-game! game-id (crypto/random-unguessable-uid) player-name)
    (is (= (game/lobby game-id) [player-name]))
    (is (game/player-name-in-game? game-id player-name))))

(deftest next-question!
  (with-redefs [game/schedule-timeout (fn [_])]
    (game/next-question! fixtures/game-id))
  (is (= (dissoc (game/current-question fixtures/game-id) :asked-at) fixtures/question)))

(deftest advance!-requires-enough-players
  (let [game-id (crypto/random-unguessable-uid)]
    (-create-game! game-id)
    (game/join-game! game-id (crypto/random-unguessable-uid) "Alice")
    (with-redefs [game/schedule-timeout (fn [_])]
      (game/advance! game-id)
      (is (= (game/get-game-state game-id) :new) "One player cannot start the game")
      (game/join-game! game-id (crypto/random-unguessable-uid) "Bob")
      (game/advance! game-id)
      (is (= (game/get-game-state game-id) :question)))))

(deftest answer-question!-requires-player-in-game
  (let [game-id (crypto/random-unguessable-uid)
        other-game (crypto/random-unguessable-uid)
        alice (crypto/random-unguessable-uid)
        outsider (crypto/random-unguessable-uid)]
    (-create-game! game-id)
    (-create-game! other-game)
    (game/join-game! game-id alice "Alice")
    (game/join-game! game-id (crypto/random-unguessable-uid) "Bob")
    (game/join-game! other-game outsider "Olga")
    (with-redefs [game/schedule-timeout #(swap! game/timeouts assoc % (future))]
      (game/next-question! game-id))
    (game/answer-question! game-id outsider "0")
    (is (zero? (:answered (game/answer-progress game-id))) "A player of another game cannot answer")
    (game/answer-question! game-id alice "0")
    (is (= 1 (:answered (game/answer-progress game-id))))
    (swap! game/timeouts game/cancel-timeout! game-id)))

(deftest duplicate-questions
  (let [game-id (crypto/random-unguessable-uid)
        question (pr-str fixtures/question)]
    (game/create-game! game-id (crypto/random-unguessable-uid) [question question])
    (is (= (game/game-progress game-id) {:game/questions 2 :game/questions-total 2}))
    (with-redefs [game/schedule-timeout (fn [_])]
      (game/next-question! game-id))
    (is (= (:game/questions (game/game-progress game-id)) 1))
    (is (not (game/all-questions-answered? game-id)))
    (testing "Asking the same question again restarts its timer"
      (let [asked-at (game/question-asked-at game-id)]
        (Thread/sleep 5)
        (with-redefs [game/schedule-timeout (fn [_])]
          (game/next-question! game-id))
        (is (> (game/question-asked-at game-id) asked-at))))))

(deftest search-fragments
  (let [game-id (crypto/random-unguessable-uid)
        alice (crypto/random-unguessable-uid)
        bob (crypto/random-unguessable-uid)]
    (-create-game! game-id)
    (game/join-game! game-id alice "Alice")
    (game/join-game! game-id bob "Bob")
    (game/set-search-fragment! alice "ambient")
    (game/set-search-fragment! bob "techno")
    (is (= (game/get-search-fragment alice) "ambient"))
    (testing "Moving on to the next question clears every player's search fragment"
      (with-redefs [game/schedule-timeout (fn [_])]
        (game/next-question! game-id))
      (is (nil? (game/get-search-fragment alice)))
      (is (nil? (game/get-search-fragment bob))))
    (testing "A fragment is truncated to the maximum answer length"
      (game/set-search-fragment! alice (apply str (repeat (* 2 qs/max-answer-length) "x")))
      (is (= (count (game/get-search-fragment alice)) qs/max-answer-length)))
    (testing "A missing or malformed fragment is ignored"
      (game/set-search-fragment! alice nil)
      (game/set-search-fragment! alice 42)
      (is (= (count (game/get-search-fragment alice)) qs/max-answer-length)))))

(deftest add-score!
  (let [get-score (fn [player]
                    (d/q '[:find ?score .
                           :in $ ?player
                           :where [?player :player/score ?score]]
                         @db/db-conn
                         player))]
    (testing "Player without score"
      (let [player (get-player-db-id "Bob")]
        (->> [{:player player :score 1}]
             game/add-scores
             (d/transact db/db-conn))
        (is (= (get-score player) 1.0))))
    (testing "Player with score"
      (let [player (get-player-db-id "Jane")]
        (->> [{:player player :score 4}
              {:player player :score 1}]
             game/add-scores
             (d/transact db/db-conn))
        (is (= (get-score player) 6.0))))))

(deftest winner
  (let [expected-winner-id (get-player-id "Jane")]
    (is ((game/winners fixtures/game-id) expected-winner-id))))

(deftest leaderboard
  (is (= (->> fixtures/game-id
              game/leaderboard
              first
              :player-name)
         "Jane")))

(deftest player-answered?
  (is (not (game/player-answered? (get-player-id "Jane")))))

(deftest leaderboard!
  (let [game-id (crypto/random-unguessable-uid)]
    (-create-game! game-id)
    (game/leaderboard! game-id)
    (is (= (game/get-game-state game-id) :leaderboard))))

(deftest create-game!
  (let [game-id (crypto/random-unguessable-uid)]
    (-create-game! game-id)
    (is (= (game/get-game-state game-id) :new))))

(deftest create-game!-ensures-game-spec
  ;; :db/ensure :game must reject a game missing an attribute the :game spec requires.
  (let [game-id (crypto/random-unguessable-uid)]
    (is (thrown-with-msg? Exception
                          #"missing attributes"
                          (game/create-game! game-id (crypto/random-unguessable-uid) [])))
    (is (game-deleted? game-id))))

(deftest end-game!
  (let [game-id (crypto/random-unguessable-uid)]
    (-create-game! game-id)
    (game/end-game! game-id)
    (game-deleted? game-id)
    (db-empty?)))

(deftest evaluate-answers!-idempotent
  ;; A second trigger (timeout vs. last answer) must not score the question twice.
  (let [game-id (crypto/random-unguessable-uid)]
    (create-question-game! game-id ["0" "1"]) ; P0 correct, P1 wrong
    (game/evaluate-answers! game-id)
    (let [score-after-first (player-total game-id "P0")]
      (game/evaluate-answers! game-id) ; concurrent re-trigger: CAS fails, swallowed
      (is (= :show-answers (game/get-game-state game-id)))
      (is (= 1.0 score-after-first))
      (is (= score-after-first (player-total game-id "P0")))
      (is (= 0.0 (player-total game-id "P1"))))))

(deftest evaluate-answers!-exception-safe
  ;; A malformed answer (out-of-range choice index) must not freeze the game.
  (let [game-id (crypto/random-unguessable-uid)]
    (create-question-game! game-id ["0" "99"]) ; P1's index is out of range
    (game/evaluate-answers! game-id)
    (is (= :show-answers (game/get-game-state game-id)))
    (is (= 1.0 (player-total game-id "P0")))
    (is (= 0.0 (player-total game-id "P1")))))

(deftest game-progress
  ;; Over 1000 questions: pull caps cardinality-many attributes at 1000 values.
  (let [game-id (crypto/random-unguessable-uid)
        questions (mapv #(pr-str {:id %}) (range 1500))]
    (game/create-game! game-id (crypto/random-unguessable-uid) questions)
    (with-redefs [game/schedule-timeout (fn [_])]
      (game/next-question! game-id))
    (is (= #:game{:questions 1499 :questions-total 1500}
           (game/game-progress game-id))))
  (let [game-id (crypto/random-unguessable-uid)]
    (-create-game! game-id)
    (with-redefs [game/schedule-timeout (fn [_])]
      (game/next-question! game-id))
    (is (= #:game{:questions 0 :questions-total 1}
           (game/game-progress game-id)))))

(deftest player-answer
  (let [game-id (crypto/random-unguessable-uid)
        [p0 p1 p2] (map #(str game-id "-p" %) (range 3))]
    (create-question-game! game-id ["0" "1"]) ; P0 correct, P1 wrong
    (d/transact db/db-conn [{:db/id [:game/id game-id]
                             :game/players [{:player/id p2 :player/name "P2"}]}])
    (game/evaluate-answers! game-id)
    (testing "Players who answered"
      (is (game/player-answered? p0))
      (is (= {:answer/score 1.0 :answer/correct? true} (game/player-answer game-id p0)))
      (is (= {:answer/score 0.0 :answer/correct? false} (game/player-answer game-id p1))))
    (testing "A player who did not answer"
      (is (not (game/player-answered? p2)))
      (is (nil? (game/player-answer game-id p2))))
    (testing "Another game"
      (is (not (game/player-in-game? fixtures/game-id p0)))
      (is (nil? (game/player-answer fixtures/game-id p0))))
    (testing "No such player"
      (is (not (game/player-in-game? game-id "nobody")))
      (is (not (game/player-answered? "nobody")))
      (is (nil? (game/player-answer game-id "nobody"))))))

(deftest all-players-answered?
  (let [game-id (crypto/random-unguessable-uid)
        [p0 p2] (map #(str game-id "-p" %) [0 2])]
    (create-question-game! game-id ["0" "1"])
    (is (game/all-players-answered? game-id))
    (d/transact db/db-conn [{:db/id [:game/id game-id]
                             :game/players [{:player/id p2 :player/name "P2"}]}])
    (is (not (game/all-players-answered? game-id)))
    (testing "A player who answered and left does not stand in for one who has not answered"
      (game/disconnect-player! p0)
      (is (= {:total 2 :answered 1} (game/answer-progress game-id)))
      (is (not (game/all-players-answered? game-id))))
    (testing "A player who left without answering is not waited for"
      (game/disconnect-player! p2)
      (is (game/all-players-answered? game-id)))
    (is (nil? (game/answer-progress "no-such-game")))))

(deftest disconnect-player!-evaluates-when-the-rest-answered
  (let [game-id (crypto/random-unguessable-uid)
        silent (str game-id "-silent")]
    (create-question-game! game-id ["0" "1"])
    (d/transact db/db-conn [{:db/id [:game/id game-id]
                             :game/players [{:player/id silent :player/name "Silent"}]}])
    (game/disconnect-player! silent)
    (is (= :show-answers (game/get-game-state game-id)))))

(deftest moderator?
  (is (game/moderator? fixtures/game-id fixtures/moderator-id))
  (is (not (game/moderator? fixtures/game-id (get-player-id "Jane"))))
  (is (not (game/moderator? fixtures/game-id nil)))
  (is (not (game/moderator? "no-such-game" fixtures/moderator-id))))
