(ns powr.deploy
  (:require [babashka.fs      :as bfs]
            [babashka.process :as proc]
            [clojure.set      :as cset]
            [clojure.string   :as str]
            [pkg.fs           :as fs]
            [powr.deps        :as deps]))

;; ── Output helpers ────────────────────────────────────────────────────────────

(defn- log! [& parts]
  (when fs/*log*
    (.write fs/*log* (str (str/join "" parts) "\n"))
    (.flush fs/*log*)))

;; Append a token to the current status line without a newline.
(defn- status! [& parts]
  (print (str/join "" parts))
  (flush))

;; ── Helpers ───────────────────────────────────────────────────────────────────

(defn- file-set [root]
  (if (bfs/exists? root)
    (->> (filter bfs/regular-file? (bfs/glob root "**" {:hidden true}))
         (map #(str (bfs/relativize root %)))
         (remove str/blank?)
         set)
    #{}))

(defn- sync-files
  "Install -C each file from src-root to dst-root. Returns {:files set :changed n}."
  [src-root dst-root]
  (let [files (file-set src-root)]
    (bfs/create-dirs dst-root)
    (let [changed (count (filter true? (map #(fs/put (bfs/path src-root %)
                                                     (bfs/path dst-root %))
                                           files)))]
      (log! "sync " (str src-root) " → " (str dst-root)
            "  " changed "/" (count files) " changed")
      {:files files :changed changed})))

(defn- warn-foreign-files [foreign force? fail?]
  (when (seq foreign)
    (status! (str "  (!" (count foreign) " foreign)"))
    (cond
      fail?   (throw (ex-info (str (count foreign) " foreign file(s) would be overwritten")
                              {:foreign (vec (sort foreign))}))
      force?  nil
      :else   (do
                (println)
                (println "  Files not tracked by any package will be overwritten:")
                (doseq [rel (sort foreign)] (println (str "    " rel)))
                (print "  Proceed? [Y/n] ") (flush)
                (let [answer (str/lower-case (str/trim (read-line)))]
                  (when (= "n" answer)
                    (throw (ex-info "Aborted: foreign files would be overwritten"
                                    {:foreign (vec (sort foreign))}))))))))

(defn- remove-store-orphans [store-root old-files new-files]
  (doseq [rel (cset/difference old-files new-files)]
    (let [f (bfs/path store-root rel)]
      (when (bfs/exists? f)
        (bfs/delete f)
        (log! "purged from store: " rel)))))

;; ── Build root ────────────────────────────────────────────────────────────────

;; One shared tmpfs dir per powr invocation; each package gets a subdir.
;; No cleanup needed — /tmp is tmpfs and evaporates on reboot.
(def build-root (bfs/path "/tmp/powr/build" (str (System/currentTimeMillis))))

;; ── Runner subprocess ─────────────────────────────────────────────────────────

;; Absolute path to powr/src/, derived from this file's location.
;; Used to invoke runner.bb with the correct classpath.
(def ^:private powr-src
  (str (bfs/parent (bfs/parent (bfs/real-path *file*)))))

(defn- hook-env
  "Build the environment map for a hook subprocess, encoding ctx as POWR_* vars."
  [ctx]
  (merge
    (into {} (System/getenv))
    (cond-> {}
      (:src ctx)        (assoc "POWR_SRCDIR"      (str (:src ctx)))
      (:build ctx)      (assoc "POWR_BUILDDIR"     (str (:build ctx)))
      (:build-root ctx) (assoc "POWR_BUILD_ROOT"   (str (:build-root ctx)))
      (:stage ctx)      (assoc "POWR_STAGEDIR"     (str (:stage ctx)))
      (:repo ctx)       (assoc "POWR_REPO"         (name (:repo ctx)))
      (:repo-root ctx)  (assoc "POWR_REPO_ROOT"    (str (:repo-root ctx))))
    (into {} (map (fn [[k v]]
                    ;; :foo-bar → POWR_STAGED_FOO_BAR
                    [(str "POWR_STAGED_" (str/upper-case (str/replace (name k) "-" "_")))
                     (str v)])
                  (:staged ctx {})))))

(defn- run-hook-sub
  "Invoke a single hook in a subprocess under mise exec for the package's repo.
  Captures stdout/stderr into the log. Returns stdout (trimmed) on success,
  throws on non-zero exit."
  [pkg-name build-clj hook ctx]
  (let [pkg-dir   (str (deps/pkg-dir pkg-name))
        repo-root (deps/pkg-repo-root pkg-name)
        result    (proc/shell
                    {:out :string :err :string :continue true
                     :env (assoc (hook-env ctx)
                                 "MISE_IGNORE_MISSING_TOOLS" "ignore")}
                    "mise" "-C" pkg-dir "exec" "--"
                    "bb" "-cp" powr-src
                    (str powr-src "/powr/runner.bb")
                    build-clj (name hook))]
    (let [out (str/trim (:out result))
          err (str/trim (:err result))]
      (when (seq out) (log! out))
      (when (seq err) (log! err)))
    (when-not (zero? (:exit result))
      (throw (ex-info (str (name hook) " hook failed")
                      {:hook hook :exit (:exit result)
                       :out (str/trim (:out result))
                       :err (str/trim (:err result))})))
    (str/trim (:out result))))

;; ── Context ───────────────────────────────────────────────────────────────────

(defn- make-context [pkg-name stage-tmp]
  (let [dep-names (deps/get-depends pkg-name)
        pkg-build (bfs/path build-root (fs/cache-name pkg-name))]
    (bfs/create-dirs pkg-build)
    {:src        (str (deps/pkg-dir pkg-name))
     :build      (str pkg-build)
     :build-root (str build-root)
     :stage      (str stage-tmp)
     :repo       (keyword (namespace pkg-name))
     :repo-root  (str (deps/pkg-repo-root pkg-name))
     :pkg        (deps/get-edn pkg-name)
     :staged     (into {}
                   (map (fn [d] [d (str (fs/staged-files-dir d))]) dep-names))}))

;; ── Build ─────────────────────────────────────────────────────────────────────

(defn build [pkg-name]
  (let [staged-files (fs/staged-files-dir pkg-name)
        stage-tmp    (bfs/path (bfs/create-temp-dir) "files")
        build-clj    (str (bfs/path (deps/pkg-dir pkg-name) "build.clj"))
        hooks        (deps/get-hooks pkg-name)
        edn-files    (deps/get-files pkg-name)
        ctx          (make-context pkg-name stage-tmp)]

    (bfs/create-dirs stage-tmp)
    (bfs/create-dirs staged-files)

    (when (:prereq hooks)
      (status! "  prereq")
      (run-hook-sub pkg-name build-clj :prereq ctx)
      (status! " ok"))

    (when (:prepare hooks)
      (status! "  prepare")
      (run-hook-sub pkg-name build-clj :prepare ctx))

    (when (seq edn-files)
      (status! "  stage")
      (fs/stage-files ctx edn-files))

    (when (:stage hooks)
      (when-not (seq edn-files) (status! "  stage"))
      (run-hook-sub pkg-name build-clj :stage ctx))

    (let [old-staged (file-set staged-files)
          {:keys [files changed]} (sync-files stage-tmp staged-files)]
      (when (pos? changed)
        (status! (str " (+" changed ")")))
      (remove-store-orphans staged-files old-staged files))))

;; ── Install ───────────────────────────────────────────────────────────────────

(defn- remove-home-orphans [deployed-root orphans force? fail?]
  (when (seq orphans)
    (doseq [rel orphans]
      (bfs/delete (bfs/path deployed-root rel))
      (log! "purged from store: " rel))
    (status! (str "  (-" (count orphans) " orphaned)"))
    (cond
      fail?
      (throw (ex-info (str (count orphans) " orphaned file(s) require cleanup")
                      {:orphans (vec (sort orphans))}))

      force?
      (doseq [rel orphans]
        (let [target (bfs/path fs/home-dir rel)]
          (when (bfs/exists? target)
            (bfs/delete target)
            (log! "removed orphan: " rel))))

      :else
      (do
        (println)
        (println "  Orphaned files (no longer in package):")
        (doseq [rel (sort orphans)] (println (str "    " rel)))
        (print "  Remove them? [y/N] ") (flush)
        (when (= "y" (str/lower-case (str/trim (read-line))))
          (doseq [rel orphans]
            (let [target (bfs/path fs/home-dir rel)]
              (when (bfs/exists? target)
                (bfs/delete target)
                (println (str "  removed: " rel))))))))))

(defn install
  "Deploy staged files to $HOME. Returns post-install output string (may be empty)."
  [pkg-name force? fail?]
  (let [staged-files   (fs/staged-files-dir pkg-name)
        deployed       (fs/deployed-dir pkg-name)
        deployed-root  (bfs/path deployed "files")
        old-files      (file-set deployed-root)
        build-clj      (str (bfs/path (deps/pkg-dir pkg-name) "build.clj"))
        hooks          (deps/get-hooks pkg-name)
        ctx            {:src    (str (deps/pkg-dir pkg-name))
                        :stage  (str staged-files)
                        :repo   (keyword (namespace pkg-name))
                        :pkg    (deps/get-edn pkg-name)
                        :staged {}}]

    (when (:pre-install hooks)
      (run-hook-sub pkg-name build-clj :pre-install ctx))

    (status! "  install")

    (let [incoming (file-set staged-files)
          foreign  (set (filter (fn [rel]
                                  (and (not (contains? old-files rel))
                                       (bfs/exists? (bfs/path fs/home-dir rel))))
                                incoming))]
      (warn-foreign-files foreign force? fail?)
      (let [{:keys [files]} (sync-files staged-files deployed-root)]
        (sync-files deployed-root fs/home-dir)
        (remove-home-orphans deployed-root (cset/difference old-files files) force? fail?)))

    (if (:post-install hooks)
      (run-hook-sub pkg-name build-clj :post-install ctx)
      "")))

;; ── Uninstall ─────────────────────────────────────────────────────────────────

(defn uninstall [pkg-name]
  (println (str "Uninstalling " (name pkg-name) "..."))
  (let [deployed (fs/deployed-dir pkg-name)]
    (when-not (bfs/exists? deployed)
      (throw (ex-info (str "Package not deployed: " (name pkg-name))
                      {:package pkg-name})))
    (let [build-clj     (str (bfs/path (deps/pkg-dir pkg-name) "build.clj"))
          hooks         (deps/get-hooks pkg-name)
          ctx           {:src  (str (deps/pkg-dir pkg-name))
                         :repo (keyword (namespace pkg-name))
                         :pkg  (deps/get-edn pkg-name)
                         :staged {}}
          deployed-root (bfs/path deployed "files")]
      (when (:pre-uninstall hooks)
        (run-hook-sub pkg-name build-clj :pre-uninstall ctx))
      (doseq [f (filter bfs/regular-file? (bfs/glob deployed-root "**" {:hidden true}))]
        (let [rel    (bfs/relativize deployed-root f)
              target (bfs/path fs/home-dir rel)]
          (when (bfs/exists? target)
            (bfs/delete target)
            (println (str "  removed: " rel)))))
      (when (:post-uninstall hooks)
        (run-hook-sub pkg-name build-clj :post-uninstall ctx))
      (bfs/delete-tree deployed)
      (println (str "Uninstalled: " (name pkg-name))))))

;; ── Diff ──────────────────────────────────────────────────────────────────────

(defn diff [pkg-name]
  (let [deployed-root (bfs/path (fs/deployed-dir pkg-name) "files")]
    (when-not (bfs/exists? deployed-root)
      (println (str (name pkg-name) ": not deployed")) (System/exit 1))
    (doseq [f (filter bfs/regular-file? (bfs/glob deployed-root "**" {:hidden true}))]
      (let [rel    (bfs/relativize deployed-root f)
            target (bfs/path fs/home-dir rel)]
        (if-not (bfs/exists? target)
          (println (str "missing: " rel))
          (when-not (fs/same-content? f target)
            (let [{:keys [exit out]}
                  (proc/shell {:out :string :err :string :continue true}
                               "diff" "--color=always" "-u" (str f) (str target))]
              (when-not (zero? exit) (print out)))))))))

;; ── Verify ────────────────────────────────────────────────────────────────────

(defn verify [pkg-name]
  (let [deployed-root (bfs/path (fs/deployed-dir pkg-name) "files")]
    (when-not (bfs/exists? deployed-root)
      (println (str (name pkg-name) ": not deployed")) (System/exit 1))
    (let [mismatches
          (for [f    (filter bfs/regular-file? (bfs/glob deployed-root "**" {:hidden true}))
                :let [rel    (bfs/relativize deployed-root f)
                      target (bfs/path fs/home-dir rel)]
                :when (or (not (bfs/exists? target))
                          (not (fs/same-content? f target)))]
            rel)]
      (if (seq mismatches)
        (do (doseq [m mismatches] (println (str "  mismatch: " m))) (System/exit 1))
        (println (str (name pkg-name) ": ok"))))))
