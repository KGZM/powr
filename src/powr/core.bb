(ns powr.core
  (:require [powr.deps      :as deps]
            [powr.deploy    :as deploy]
            [pkg.fs         :as fs]
            [babashka.cli   :as cli]
            [babashka.fs    :as bfs]
            [clojure.java.io :as io]
            [clojure.string  :as str]))

(def ^:private powr-src
  (str (bfs/parent (bfs/parent (bfs/real-path *file*)))))

;; ── Helpers ───────────────────────────────────────────────────────────────────

(defn- pkg-display [pkg]
  (str (namespace pkg) "/" (name pkg)))

(defn- print-error [e]
  (println (str "  ✗  " (ex-message e)))
  (when (instance? clojure.lang.ExceptionInfo e)
    (let [data (ex-data e)]
      (when (seq data)
        (println (str "     " (pr-str data))))))
  (loop [cause (ex-cause e)]
    (when cause
      (println (str "     caused by: " (ex-message cause)))
      (recur (ex-cause cause)))))

(defn- resolve-packages [pkg-args]
  (->> pkg-args
       (keep (fn [s]
               (if-let [pkg (deps/resolve-name s)]
                 (if (deps/exists? pkg)
                   pkg
                   (do (binding [*out* *err*]
                         (println (str "Warning: package not found: " s)))
                       nil))
                 (do (binding [*out* *err*]
                       (println (str "Warning: package not found: " s)))
                     nil))))
       distinct
       vec))

;; ── Package commands ──────────────────────────────────────────────────────────

(defn- run-up [{:keys [opts args]}]
  (let [force?   (:force opts)
        fail?    (:fail opts)
        resolved (if (empty? args)
                   (deps/list-deployed)
                   (resolve-packages args))
        _        (when (empty? resolved)
                   (println "No packages to process.")
                   (System/exit 0))
        sorted   (deps/toposort (deps/closure resolved))
        log-path (str (fs/deployed-root) "/last-run.log")
        notes    (atom [])
        quiet?   (System/getenv "POWR_QUIET")]
    (io/make-parents log-path)
    (with-open [log (io/writer log-path)]
      (doseq [pkg sorted]
        (print (format "  %-22s" (pkg-display pkg)))
        (flush)
        (binding [fs/*log* log]
          (try
            (deploy/build pkg)
            (let [post (deploy/install pkg force? fail?)]
              (println "  ✓")
              (when (seq post)
                (swap! notes conj [pkg post])))
            (catch Exception e
              (println)
              (print-error e)
              (System/exit 1))))))
    (when (and (seq @notes) (not quiet?))
      (println "\nPost-install notes:")
      (doseq [[pkg text] @notes]
        (println (str "  " (pkg-display pkg) ":"))
        (doseq [line (str/split-lines text)]
          (println (str "    " line)))))
    (println (str "\nLog: " log-path))))

(defn- run-build [{:keys [args]}]
  (let [sorted   (deps/toposort (deps/closure (resolve-packages args)))
        log-path (str (fs/deployed-root) "/last-run.log")]
    (io/make-parents log-path)
    (with-open [log (io/writer log-path)]
      (doseq [pkg sorted]
        (print (format "  %-22s" (pkg-display pkg)))
        (flush)
        (binding [fs/*log* log]
          (try
            (deploy/build pkg)
            (println "  ✓")
            (catch Exception e
              (println)
              (print-error e)
              (System/exit 1))))))
    (println (str "\nLog: " log-path))))

(defn- run-install [{:keys [opts args]}]
  (let [force?   (:force opts)
        fail?    (:fail opts)
        sorted   (deps/toposort (deps/closure (resolve-packages args)))
        log-path (str (fs/deployed-root) "/last-run.log")
        notes    (atom [])]
    (io/make-parents log-path)
    (with-open [log (io/writer log-path)]
      (doseq [pkg sorted]
        (print (format "  %-22s" (pkg-display pkg)))
        (flush)
        (binding [fs/*log* log]
          (try
            (let [post (deploy/install pkg force? fail?)]
              (println "  ✓")
              (when (seq post)
                (swap! notes conj [pkg post])))
            (catch Exception e
              (println)
              (print-error e)
              (System/exit 1))))))
    (when (seq @notes)
      (println "\nPost-install notes:")
      (doseq [[pkg text] @notes]
        (println (str "  " (pkg-display pkg) ":"))
        (doseq [line (str/split-lines text)]
          (println (str "    " line)))))
    (println (str "\nLog: " log-path))))

(defn- run-down [{:keys [args]}]
  (doseq [pkg (resolve-packages args)]
    (deploy/uninstall pkg)))

(defn- run-diff [{:keys [args]}]
  (let [pkgs (if (empty? args) (deps/list-deployed) (resolve-packages args))]
    (doseq [pkg pkgs]
      (when (> (count pkgs) 1)
        (println (str "==> " (pkg-display pkg))))
      (deploy/diff pkg))))

(defn- run-verify [{:keys [args]}]
  (let [pkgs (if (empty? args) (deps/list-deployed) (resolve-packages args))]
    (doseq [pkg pkgs]
      (when (> (count pkgs) 1)
        (println (str "==> " (pkg-display pkg))))
      (deploy/verify pkg))))

(defn- run-list [_]
  (doseq [p (deps/list-deployed)]
    (println (pkg-display p))))

(defn- test-repo-local [repo-name]
  (let [repo-info (get (deps/load-repos) (keyword repo-name))
        _         (when-not repo-info
                    (binding [*out* *err*]
                      (println (str "powr: repo not found: " repo-name)))
                    (System/exit 1))
        repo-path (:root repo-info)
        pkgs-edn  (bfs/path repo-path "packages.edn")
        _         (when-not (bfs/exists? pkgs-edn)
                    (binding [*out* *err*]
                      (println (str "powr: no packages.edn in repo: " repo-path)))
                    (System/exit 1))
        all-pkgs  (mapv #(keyword repo-name (name %))
                        (keys (clojure.edn/read-string (slurp (str pkgs-edn)))))
        sorted    (deps/toposort (deps/closure all-pkgs))
        log-path  (str (fs/deployed-root) "/last-run.log")
        pass      (atom 0)
        fail      (atom 0)]
    (io/make-parents log-path)
    (with-open [log (io/writer log-path)]
      (doseq [pkg sorted]
        (print (format "  %-24s" (pkg-display pkg)))
        (flush)
        (binding [fs/*log* log]
          (try
            (deploy/build pkg)
            (deploy/install pkg true false)
            (println "ok")
            (swap! pass inc)
            (catch Exception e
              (println "FAIL")
              (print-error e)
              (swap! fail inc))))))
    (println (format "\n%d passed, %d failed" @pass @fail))
    (when (pos? @fail) (System/exit 1))))

(defn- run-test [{:keys [opts args]}]
  (let [repo-name (first args)
        _         (when-not repo-name
                    (println "Usage: powr test <repo>") (System/exit 1))
        local?    (:local opts)]
    (if local?
      (test-repo-local repo-name)
      (let [repos     (deps/load-repos)
            repo-info (get repos (keyword repo-name))
            _         (when-not repo-info
                        (binding [*out* *err*]
                          (println (str "powr: repo not found: " repo-name)))
                        (System/exit 1))
            repo-path (:root repo-info)
            tmp-cfg   (bfs/create-temp-dir)
            repos-d   (bfs/path tmp-cfg "repos.d")]
        (bfs/create-dirs repos-d)
        (spit (str (bfs/path repos-d (str repo-name ".edn"))) (pr-str {:root "/repo"}))
        (babashka.process/shell
          "podman" "run" "--rm"
          "-v" (str powr-src ":/powr-src:z,ro")
          "-v" (str repo-path ":/repo:z,ro")
          "-v" (str tmp-cfg ":/tmp/powr-test-home/.config/powr:z,ro")
          "-e" "HOME=/tmp/powr-test-home"
          "-e" "MISE_DATA_DIR=/root/.local/share/mise"
          "-e" "MISE_CACHE_DIR=/root/.local/cache/mise"
          "-e" "MISE_TRUSTED_CONFIG_PATHS=/powr:/repo"
          "-e" "POWR_QUIET=1"
          "-e" "POWR_CACHE_ROOT=/tmp/powr-test-home/.local/cache/powr"
          "-e" "POWR_DATA_ROOT=/tmp/powr-test-home/.local/share/powr"
          "powr-test"
          "mise" "exec" "-C" "/powr" "--"
          "bb" "-cp" "/powr-src" "-m" "powr.core"
          "test" "--local" repo-name)))))

;; ── Repo subcommands ──────────────────────────────────────────────────────────

(defn- repo-add [{:keys [opts]}]
  (when-not (:path opts)
    (println "Usage: powr repo add <path> [--name <name>]") (System/exit 1))
  (let [root      (str (bfs/real-path (:path opts)))
        repo-name (or (:name opts) (str (bfs/file-name root)))
        dest      (bfs/path deps/repos-dir (str repo-name ".edn"))]
    (when (bfs/exists? dest)
      (binding [*out* *err*]
        (println (str "powr: repo already configured: " repo-name
                      " (" (:root (clojure.edn/read-string (slurp (str dest)))) ")")))
      (System/exit 1))
    (bfs/create-dirs deps/repos-dir)
    (spit (str dest) (pr-str {:root root}))
    (println (str "Added repo '" repo-name "' → " root))))

(defn- repo-remove [{:keys [opts]}]
  (when-not (:name opts)
    (println "Usage: powr repo remove <name>") (System/exit 1))
  (let [repo-name (:name opts)
        dest      (bfs/path deps/repos-dir (str repo-name ".edn"))]
    (when-not (bfs/exists? dest)
      (binding [*out* *err*]
        (println (str "powr: repo not found: " repo-name)))
      (System/exit 1))
    (bfs/delete dest)
    (println (str "Removed repo: " repo-name))))

(defn- repo-list [_]
  (if (bfs/exists? deps/repos-dir)
    (doseq [f (filter bfs/regular-file? (bfs/glob deps/repos-dir "*.edn"))]
      (let [name (str/replace (str (bfs/file-name f)) #"\.edn$" "")
            root (:root (clojure.edn/read-string (slurp (str f))))]
        (println (str name " → " root))))
    (println "No repos configured.")))

;; ── Init subcommands ──────────────────────────────────────────────────────────

(def ^:private packages-edn-template
  ";; Package registry — maps keyword name → directory path (relative to repo root).\n{}\n")

(def ^:private package-edn-template
  ";; package.edn — declarative manifest for the :%s package.
;;
;; :depends  keywords of packages that must be built before this one.
;; :files    staging ops, executed in order:
;;
;;   [:put  [:src  \"file\"]    [:stage \".config/%s/file\"]]         single file
;;   [:put  [:src  \"file\"]    [:stage \".config/%s/file\"] {:mode \"755\"}]  with mode
;;   [:tree [:src  \"dir\"]     [:stage \".config/%s/dir\"]]          recursive copy
;;   [:put  [:build \"out\"]    [:stage \".config/%s/out\"]]          from prepare hook
;;   [:put  [:other/build \"f\"] [:stage \".config/%s/f\"]]           from dep's build dir
;;
;; For imperative logic (generate configs, run tools, post-install hooks)
;; create build.clj alongside this file. Hooks: prereq prepare stage
;; pre-install post-install pre-uninstall post-uninstall.
;; pkg.fs (as fs) and pkg.core (as p) are in scope automatically.

{:name    :%s
 :depends []
 :files   [[:put [:src \"TODO\"] [:stage \".config/%s/TODO\"]]]}
")

(defn- run-init-repo [{:keys [opts]}]
  (let [path      (or (:path opts) ".")
        root      (str (bfs/real-path path))
        pkgs-edn  (bfs/path root "packages.edn")]
    (when (bfs/exists? pkgs-edn)
      (binding [*out* *err*]
        (println (str "powr: packages.edn already exists: " pkgs-edn)))
      (System/exit 1))
    (spit (str pkgs-edn) packages-edn-template)
    (println (str "Created " pkgs-edn))
    (when-not (:no-register opts)
      (let [repo-name (or (:name opts) (str (bfs/file-name root)))
            dest      (bfs/path deps/repos-dir (str repo-name ".edn"))]
        (if (bfs/exists? dest)
          (println (str "Note: repo '" repo-name "' already registered, skipping."))
          (do
            (bfs/create-dirs deps/repos-dir)
            (spit (str dest) (pr-str {:root root}))
            (println (str "Registered repo '" repo-name "' → " root))))))))

(defn- run-init-package [{:keys [opts]}]
  (let [pkg-name (:name opts)
        _        (when-not pkg-name
                   (println "Usage: powr init-package <name> [dir]") (System/exit 1))
        dir      (or (:dir opts) pkg-name)
        root     (bfs/real-path (or (:repo opts) "."))
        pkg-dir  (bfs/path root dir)
        pkg-edn  (bfs/path pkg-dir "package.edn")
        pkgs-edn (bfs/path root "packages.edn")
        dry-run? (:dry-run opts)
        edn-content (apply format package-edn-template (repeat 8 pkg-name))]
    (when (and (not dry-run?) (bfs/exists? pkg-edn))
      (binding [*out* *err*]
        (println (str "powr: package.edn already exists: " pkg-edn)))
      (System/exit 1))
    (if dry-run?
      (do
        (println (str "── " pkg-edn " ──"))
        (print edn-content)
        (when (bfs/exists? pkgs-edn)
          (let [rel (str (bfs/relativize root pkg-dir))]
            (println (str "\n── " pkgs-edn " (add) ──"))
            (println (str "  :" pkg-name " \"" rel "\"")))))
      (do
        (bfs/create-dirs pkg-dir)
        (spit (str pkg-edn) edn-content)
        (println (str "Created " pkg-edn))
        (when (bfs/exists? pkgs-edn)
          (let [rel      (str (bfs/relativize root pkg-dir))
                contents (slurp (str pkgs-edn))
                updated  (str/replace contents #"\}\s*$"
                                      (str "  :" pkg-name " \"" rel "\"\n}"))]
            (spit (str pkgs-edn) updated)
            (println (str "Added :" pkg-name " to " pkgs-edn))))))))

;; ── Dispatch ──────────────────────────────────────────────────────────────────

(def ^:private pkg-flags
  {:force {:coerce :boolean :alias :f}
   :fail  {:coerce :boolean}})

(def ^:private dispatch-table
  [{:cmds ["up"]            :fn run-up      :spec pkg-flags}
   {:cmds ["build"]         :fn run-build   :args->opts []}
   {:cmds ["install"]       :fn run-install :spec pkg-flags}
   {:cmds ["down"]          :fn run-down    :args->opts []}
   {:cmds ["diff"]          :fn run-diff    :args->opts []}
   {:cmds ["verify"]        :fn run-verify  :args->opts []}
   {:cmds ["list"]          :fn run-list    :args->opts []}
   {:cmds ["test"]          :fn run-test    :spec {:local {:coerce :boolean} :repo-root {:coerce :string}}}
   {:cmds ["repo" "add"]      :fn repo-add         :args->opts [:path] :spec {:name {:coerce :string}}}
   {:cmds ["repo" "remove"]   :fn repo-remove      :args->opts [:name]}
   {:cmds ["repo" "list"]     :fn repo-list        :args->opts []}
   {:cmds ["init-repo"]       :fn run-init-repo    :args->opts [:path] :spec {:name {:coerce :string} :no-register {:coerce :boolean}}}
   {:cmds ["init-package"]    :fn run-init-package :args->opts [:name :dir] :spec {:repo {:coerce :string} :dry-run {:coerce :boolean}}}
   {:cmds []                :fn (fn [_]
                                  (println "Usage: powr {up|build|install|down|diff|list|verify|test} [pkg...]")
                                  (println "       powr repo {add|remove|list}")
                                  (println "       powr {init-repo|init-package}")
                                  (System/exit 1))}])

(defn -main [& args]
  (try
    (cli/dispatch dispatch-table args {})
    (catch clojure.lang.ExceptionInfo e
      (binding [*out* *err*]
        (println (str "error: " (ex-message e))))
      (System/exit 1))))
