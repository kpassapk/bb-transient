;; Introspect a project's bb.edn for bb-transient.
;;
;; Run as `bb --config <root>/bb.edn -f bb-transient.clj <root>/bb.edn`,
;; so the project's :paths and :deps are on the classpath and every
;; :exec-fn can be resolved.  Prints the command tree as JSON:
;;
;;   {"tasks": [{"name": "work", "doc": "...",
;;               "children": [{"name": "new", "doc": "...",
;;                             "options": [{"name": "title", ...}]}]}]}
;;
;; A node has either "children" (a :cmd table) or "options" (a leaf).
;; A leaf marked `:bb-transient/terminal true', in its task map or on
;; its :exec-fn's metadata, also carries "terminal": true.  The same
;; goes for `:bb-transient/singleton true' and "singleton": true, and
;; for `:bb-transient/silent true' and "silent": true.
;;
;; `:bb-transient/key "p"', in a task map or on its :exec-fn's
;; metadata (the task map winning), carries "key": "p": the key the
;; node gets in its menu, whatever the order of its :cmd table.  A
;; :cmd table of more than eight entries is a hash map, whose order
;; changes as entries come and go, so its keys need this to hold still.
;;
;; `:bb-transient/defaults' maps option names to cljbang forms that
;; Emacs evaluates to fill those options in.  The top-level one in
;; bb.edn covers every leaf with that option; one in a task map or on
;; an :exec-fn's metadata (quoted there, since metadata is evaluated)
;; replaces it for that leaf.  A leaf gets only the forms for options it
;; has, each as a string: "defaults": {"id": "(el/org-entry-get ...)"}.
;;
;; `:bb-transient/before' and `:bb-transient/after' name a hook Emacs
;; runs around one command: a qualified symbol or an (fn ...) form, in
;; the task map or (quoted) on the :exec-fn's metadata, the task map
;; winning.  A node that has one carries it as a string:
;; "before": "forge.hooks/save-book".  The top-level
;; `:bb-transient/cljbang-paths' is sent once, next to "tasks".
;;
;; "sources" lists the files of the namespaces loaded while reading,
;; such as those holding the :exec-fns and :cmd tables, so Emacs can
;; read again when one of them changes, not only when bb.edn does.

(ns bb-transient.introspect
  (:require [babashka.classpath :as cp]
            [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]
            [rewrite-clj.node :as n]
            [rewrite-clj.parser :as p]))

(defn- ->data
  "Like `n/sexpr`, but maps keep their source order, so tasks and
  commands come out in the order bb.edn lists them."
  [node]
  (let [kids #(remove (fn [c] (or (n/whitespace-or-comment? c)
                                  (= :uneval (n/tag c))))
                      (n/children node))]
    (case (n/tag node)
      :map    (apply array-map (map ->data (kids)))
      :vector (mapv ->data (kids))
      :list   (apply list (map ->data (kids)))
      (n/sexpr node))))

(defn- read-config [file]
  (->> (p/parse-string-all (slurp file))
       n/children
       (some #(when (= :map (n/tag %)) %))
       ->data))

(defn- jsonable [x]
  (if (or (string? x) (number? x) (boolean? x) (nil? x)) x (pr-str x)))

(defn- summary
  "A docstring's first paragraph, on one line."
  [s]
  (some-> s str str/trim (str/split #"\n\s*\n") first (str/replace #"\s+" " ")))

(defn- spec-entries
  "babashka.cli takes a spec as a map or as a vector of [k opts] pairs."
  [spec]
  (if (map? spec) (seq spec) spec))

(defn- option [[k {:keys [desc alias require default coerce]}]]
  {:name (name k)
   :desc desc
   :alias (some-> alias name)
   :require (boolean require)
   :default (jsonable default)
   :boolean (= :boolean coerce)})

(defn- resolve-var
  "A var for SYM-OR-VAR (bb.edn may hold either), or throw."
  [x]
  (cond (var? x) x
        (symbol? x) (or (requiring-resolve x)
                        (throw (ex-info (str "Unable to resolve " x) {})))
        :else (throw (ex-info (str "Not a symbol or var: " (pr-str x)) {}))))

(defn- terminal? [& maps]
  (boolean (some :bb-transient/terminal maps)))

(defn- singleton? [& maps]
  (boolean (some :bb-transient/singleton maps)))

(defn- silent? [& maps]
  (boolean (some :bb-transient/silent maps)))

(defn- menu-key [& maps]
  (some :bb-transient/key maps))

(defn- hooks
  "The hooks in MAPS (earlier ones win), as strings."
  [& maps]
  (into {}
        (keep (fn [[k json-key]]
                (when-let [form (some k maps)] [json-key (pr-str form)])))
        {:bb-transient/before :before :bb-transient/after :after}))

(defn- leaf-defaults
  "The forms in DEFAULTS and MAPS (later ones win) for SPEC's options."
  [spec defaults & maps]
  (let [names (set (map first spec))]
    (not-empty
     (into {}
           (keep (fn [[k form]]
                   (when (names (keyword k)) [(name k) (pr-str form)])))
           (apply merge defaults (map :bb-transient/defaults maps))))))

(defn- leaf [defaults nm doc {:keys [exec-fn] :as task}]
  (let [[v err] (try [(resolve-var exec-fn) nil]
                     (catch Exception e [nil (ex-message e)]))
        m (meta v)
        spec (concat (spec-entries (get-in m [:org.babashka/cli :spec]))
                     (spec-entries (get-in task [:org.babashka/cli :spec])))
        d (leaf-defaults spec defaults m task)]
    (cond-> (merge {:name nm
                    :doc (or doc (summary (:doc m)))
                    :options (mapv option spec)}
                   (hooks task m))
      (terminal? task m) (assoc :terminal true)
      (singleton? task m) (assoc :singleton true)
      (silent? task m) (assoc :silent true)
      (menu-key task m) (assoc :key (menu-key task m))
      d (assoc :defaults d)
      err (assoc :error err))))

(defn- cmd-table
  "A :cmd value is a map, or a symbol naming a var that holds one."
  [cmd]
  (if (map? cmd) cmd @(resolve-var cmd)))

(defn- node [root defaults nm v]
  (let [nm (if (keyword? nm) (name nm) (str nm))]
    (if-not (map? v)
      {:name nm :doc nil :options []}
      (do (doseq [p (:extra-paths v)]
            (cp/add-classpath (str (fs/path root p))))
          (cond
            (:cmd v)     (let [[cmd err] (try [(cmd-table (:cmd v)) nil]
                                              (catch Exception e [nil (ex-message e)]))]
                           (cond-> {:name nm :doc (:doc v)
                                    :children (mapv (fn [[k c]] (node root defaults k c)) cmd)}
                             (menu-key v) (assoc :key (menu-key v))
                             err (assoc :error err)))
            (:exec-fn v) (leaf defaults nm (:doc v) v)
            :else        (cond-> (merge {:name nm :doc (:doc v) :options []}
                                        (hooks v))
                           (terminal? v) (assoc :terminal true)
                           (singleton? v) (assoc :singleton true)
                           (silent? v) (assoc :silent true)
                           (menu-key v) (assoc :key (menu-key v))))))))

(defn- sources
  "The source files of the loaded namespaces: those with a file of their own."
  []
  (->> (all-ns)
       (keep (fn [ns] (some (fn [v] (when (var? v) (:file (meta v))))
                            (vals (ns-interns ns)))))
       (filter #(and (string? %) (fs/absolute? %) (fs/exists? %)))
       distinct
       sort
       vec))

(defn- public-task? [[k v]]
  (and (symbol? k)
       (not (str/starts-with? (name k) "-"))
       (not (and (map? v) (:private v)))))

(let [config (first *command-line-args*)
      root (str (fs/parent (fs/absolutize config)))
      {:keys [tasks]
       defaults :bb-transient/defaults
       paths :bb-transient/cljbang-paths} (read-config config)]
  (let [tasks (mapv (fn [[k v]] (node root defaults k v))
                    (filter public-task? tasks))]
    (println (json/generate-string
              (cond-> {:tasks tasks :sources (sources)}
                paths (assoc :cljbang-paths paths))))))
