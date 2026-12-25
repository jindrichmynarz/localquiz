(ns net.mynarz.localquiz.question-spec
  (:require [net.mynarz.localquiz.network :as network]
            [clojure.spec.alpha :as s]
            [clojure.string :as string]
            [clojure.walk :as walk])
  (:import (java.net URL)))

(def disallowed-tags
  "Hiccup element tags rejected in question content: they can run scripts, load
  external resources, redirect the page, or phish. Media and formatting tags
  (e.g. :audio, :video, :img) are intentionally allowed."
  #{"script" "iframe" "object" "embed" "applet"
    "base" "meta" "link" "style"
    "frame" "frameset" "form" "svg"})

(defn safe-tag?
  "A Hiccup tag keyword whose element name is not in `disallowed-tags`
  (case-insensitive, ignoring #id/.class shorthand)."
  [tag]
  (and (keyword? tag)
       (-> tag name string/lower-case (string/split #"[#.]") first disallowed-tags nil?)))

(def url-attrs
  "Attribute names whose value is a URL, where a javascript: scheme would execute."
  #{"href" "src" "action" "formaction" "xlink:href"
    "cite" "poster" "background" "ping" "longdesc"})

(defn- code-attr?
  "True if attribute key `k` runs code on an event — a native on* handler or a
  Datastar data-* attribute (case-insensitive)."
  [k]
  (let [attr (string/lower-case (name k))]
    (or (string/starts-with? attr "on")
        (string/starts-with? attr "data"))))

(defn- javascript-url?
  "True if string `v` is a javascript: URL, tolerating leading or embedded
  whitespace, control characters, and case."
  [v]
  (and (string? v)
       (-> v
           (string/replace #"[\x00-\x20]+" "")
           string/lower-case
           (string/starts-with? "javascript:"))))

(defn safe-attrs?
  "An attribute map with no event/data-* keys and no javascript: URL values."
  [m]
  (and (map? m)
       (not-any? (fn [[k v]]
                   (or (code-attr? k)
                       (and (contains? url-attrs (string/lower-case (name k)))
                            (javascript-url? v))))
                 m)))

(def max-string-length
  "Maximum length of an EDN string holding a question or a def. Datahike caps strings at
  4096 characters by default, which a def shared across questions easily outgrows, so the
  attributes storing these get this bound via `:db/maxLength` instead (see `db/schema`)."
  65536)

(def max-answer-length
  "Maximum length of a text answer, shared by the `maxlength` of the text answer inputs
  and the `:db/maxLength` of :session/search-fragment (see `db/schema`). Not applied to
  :answer/answer, which also holds the JSON index lists that :sort answers submit."
  100)

(s/def ::hiccup
  (s/or :string string?
        :element (s/cat :tag safe-tag?
                        :attrs (s/? safe-attrs?)
                        :content (s/* ::hiccup))))

(s/def ::text ::hiccup)

(s/def ::correct? boolean?)

(s/def ::answer string?)

(s/def ::percentage
  (s/and number? #(<= 0 % 100)))

(s/def ::label string?)

(s/def ::description ::hiccup)

(s/def ::related (s/coll-of string? :kind vector?))

(s/def ::root? boolean?)

(s/def ::choice
  (s/or ;; A multiple-choice option (see the :multiple question).
        :choice (s/keys :req-un [::text]
                        :opt-un [::correct?])
        ;; A labelled option (e.g. an :autocomplete suggestion), :related to its parents
        ;; in the network of a :network question, whose root it is if :root?.
        :option (s/keys :req-un [::label]
                        :opt-un [::description ::related ::root?])))

(s/def ::choice-list
  (s/coll-of ::choice
             :min-count 2
             :distinct true))

(def ^:private choice-list-valid?
  "Whether ::choice-list holds for `choices`. Memoized, as every question sharing the
  choices is validated against them, and walking them dominates validating a large set."
  (memoize (partial s/valid? ::choice-list)))

(s/def ::choices
  ;; Non-conforming so the raw choice maps survive conformation (the ::choice
  ;; s/or would otherwise tag them), letting predicates like :multiple's read them.
  (s/nonconforming
    ;; The memoized check comes first, so shared choices are walked once. ::choice-list
    ;; walks invalid choices again, to report what is wrong with them.
    (s/or :cached choice-list-valid?
          :report ::choice-list)))

(s/def ::note ::hiccup)

(s/def ::question-base
  (s/keys :req-un [::text]
          :opt-un [::note]))

(defmulti question :type)

(defmethod question :yesno [_]
  (s/keys :opt-un [::correct?]))

(defmethod question :multiple [_]
  (s/and (s/keys :req-un [::choices])
         ;; Multiple-choice options are rendered by their :text.
         #(every? :text (:choices %))))

(defmethod question :open [_]
  (s/keys :req-un [::answer]))

(s/def ::threshold
  (s/and number? (comp not neg?)))

(defmethod question :percent-range [_]
  (s/keys :req-un [::percentage]
          :opt-un [::threshold]))

(defmethod question :player-choice [_]
  (comp #{:consensus} :scoring))

(defmethod question :autocomplete [_]
  ;; Suggestions come from :choices; the picked answer is scored across
  ;; players (consensus/majority), since there is no per-question correct value.
  (s/and (s/keys :req-un [::choices])
         (comp #{:consensus :majority} :scoring)))

(defmethod question :network [_]
  ;; Players pick one of the :choices from the network their :related describe, which may
  ;; loop but must all be reachable from its single root, the choice marked :root?, around
  ;; which it is drawn.
  ;; Scored across players, like :autocomplete.
  (s/and (s/keys :req-un [::choices])
         (comp #{:consensus :majority} :scoring)
         (comp network/single-root? :choices)
         (comp network/connected? :choices)
         (comp network/within-max-nodes? :choices)))

(s/def ::sort-value
  number?)

(s/def ::item
  (s/keys :req-un [::text]
          :opt-un [::sort-value]))

(s/def ::items
  (s/coll-of ::item
             :kind vector?
             :min-count 2
             :distinct true))

(defmethod question :sort [_]
  (s/keys :req-un [::items]))

(s/def ::question
  (s/and
    ::question-base
    (s/multi-spec question :type)))

(s/def ::questions
  (s/coll-of ::question
             :min-count 1))

(s/def ::name string?)

(def http?
  (partial re-matches #"^https?:\/\/.*$"))

(defn url?
  "Test if `s` is a valid URL."
  [^String s]
  (try
    (.toURI (URL. s))
    true
    (catch Exception _ false)))

(s/def ::url (s/and string? http? url?))

(s/def ::creator
  (s/keys :req-un [::name]
          :opt-un [::url]))

(s/def ::creators
  (s/coll-of ::creator
             :min-count 1
             :distinct true))

(s/def ::defs (s/map-of keyword? any?))

(s/def ::time-out
  ; Question time-out in seconds
  pos-int?)

(s/def ::ordered?
  ; Whether to ask the questions in their given order instead of shuffling them
  boolean?)

(s/def ::data
  (s/keys :req-un [::questions]
          :opt-un [::creators ::defs ::ordered? ::time-out]))

(defn oversized-report
  "Report the parts of `data` too long to store in Datahike, or nil when they all fit.
  Questions and defs are stored as EDN strings with their refs left unresolved, so this
  takes the data as read, not the resolved data."
  [{:keys [defs questions]}]
  (let [oversized (for [value (concat questions (vals defs))
                        :let [edn (pr-str value)]
                        :when (> (count edn) max-string-length)]
                    (str "  " (subs edn 0 100) "… (" (count edn) " characters)"))]
    (when (seq oversized)
      (string/join \newline
                   (cons (str "Too long to store. Each question and each def must fit in "
                              max-string-length " characters:")
                         oversized)))))

(defn resolve-refs
  "Walk `data`, replacing each {:ref id} node with the value from `defs`.
  Namespaced keywords do a two-level look-up: namespace key first, name key second.
  Throws ex-info on unknown IDs."
  [defs data]
  (walk/postwalk
    (fn [node]
      (if (and (map? node) (= #{:ref} (set (keys node))))
        (let [ref-id (:ref node)
              value (if-let [ref-ns (namespace ref-id)]
                      (get-in defs [(keyword ref-ns) (keyword (name ref-id))])
                      (get defs ref-id))]
          (if (some? value)
            value
            (throw (ex-info (str "Undefined ref: " (pr-str ref-id))
                            {:ref ref-id}))))
        node))
    data))
