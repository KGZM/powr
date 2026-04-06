(ns pkg.fs
  (:require [babashka.fs      :as bfs]
            [babashka.process :as proc]
            [clojure.string   :as str]))

(defn- octal->posix
  "Convert a 3-digit octal mode string (e.g. \"755\") to a PosixFilePermission set."
  [s]
  (let [tbl {\0 "---" \1 "--x" \2 "-w-" \3 "-wx"
             \4 "r--" \5 "r-x" \6 "rw-" \7 "rwx"}
        sym  (apply str (map tbl (take-last 3 s)))]
    (bfs/str->posix sym)))

;; ── Environment ───────────────────────────────────────────────────────────────

(def home-dir    (bfs/path (or (System/getenv "HOME") (str (bfs/home)))))
(def cache-root  (bfs/path (or (System/getenv "POWR_CACHE_ROOT") (str (bfs/path home-dir ".local/cache/powr")))))
(def data-root   (bfs/path (or (System/getenv "POWR_DATA_ROOT")  (str (bfs/path home-dir ".local/share/powr")))))
(def repo-root   (some-> (System/getenv "POWR_REPO_ROOT") bfs/path))

;; ── Context path helpers ──────────────────────────────────────────────────────

(defn src   [ctx & parts] (apply bfs/path (:src   ctx) parts))
(defn build [ctx & parts] (apply bfs/path (:build ctx) parts))
(defn stage [ctx & parts] (apply bfs/path (:stage ctx) parts))
(defn home  [& parts]     (apply bfs/path home-dir parts))

(defn staged-path
  "Path within a dependency's staged files directory.
  (fs/staged-path ctx :themes \".config/theme.edn\")"
  [ctx dep & parts]
  (let [dep-stage (get-in ctx [:staged dep])]
    (when-not dep-stage
      (throw (ex-info (str "No staged path for dependency: " dep)
                      {:dep dep :available (keys (:staged ctx))})))
    (apply bfs/path dep-stage parts)))

;; ── Install ───────────────────────────────────────────────────────────────────

(defn- display-dst
  "Show a put destination as a home-relative path by stripping everything up
  to and including the last /files/ component. Works for tmpfs stage dirs,
  the staged store, and the deployed store."
  [dst]
  (let [s (str dst)
        m (re-find #"/files/(.*)" s)]
    (if m (second m) s)))

(defn- file-bytes [path] (bfs/read-all-bytes path))

(defn same-content? [src dst]
  (and (bfs/exists? dst)
       (= (bfs/size src) (bfs/size dst))
       (java.util.Arrays/equals (file-bytes src) (file-bytes dst))))

(defn put
  "Copy src to dst. Creates parent dirs, skips if content is identical.
   mode is a 3-digit octal string; if omitted, the source file's mode is preserved.
   Writes atomically via a temp file. Returns true if written, nil if skipped."
  ([src dst] (put src dst {}))
  ([src dst {:keys [mode]}]
   (let [src (bfs/path src)
         dst (bfs/path dst)]
     (when-not (bfs/exists? src)
       (throw (ex-info (str "put: source not found: " src) {:src src})))
     (when-not (same-content? src dst)
       (let [perms (if mode
                     (octal->posix mode)
                     (bfs/posix-file-permissions src))
             tmp   (bfs/path (bfs/parent dst) (str ".tmp." (bfs/file-name dst)))]
         (bfs/create-dirs (bfs/parent dst))
         (try
           (bfs/copy src tmp {:replace-existing true})
           (bfs/set-posix-file-permissions tmp perms)
           (bfs/move tmp dst {:replace-existing true :atomic-move true})
           (catch Exception e
             (bfs/delete-if-exists tmp)
             (throw e))))
       true))))

(defn put-dir
  "Recursively put all files from src-dir into dst-dir."
  ([src-dir dst-dir] (put-dir src-dir dst-dir {}))
  ([src-dir dst-dir opts]
   (let [src-dir (bfs/path src-dir)]
     (doseq [f (filter bfs/regular-file? (bfs/glob src-dir "**"))]
       (let [rel (bfs/relativize src-dir f)
             dst (bfs/path dst-dir rel)]
         (put f dst opts))))))

;; ── Log ───────────────────────────────────────────────────────────────────────

;; Bound to a Writer by core/run-up. When set, fs/sh redirects subprocess
;; stdout/stderr here instead of letting them through to the terminal.
(def ^:dynamic *log* nil)

(defn- log! [& parts]
  (when *log*
    (.write *log* (str (str/join "" parts) "\n"))
    (.flush *log*)))

;; ── Shell helpers ─────────────────────────────────────────────────────────────

(defn sh
  "Run a shell command. When *log* is bound, captures stdout/stderr to the log
  instead of inheriting the terminal. Throws on non-zero exit."
  [& args]
  (if *log*
    (let [result (apply proc/shell {:out :string :err :string :continue true} args)]
      (when (seq (str/trim (:out result))) (log! (str/trim (:out result))))
      (when (seq (str/trim (:err result))) (log! (str/trim (:err result))))
      (when-not (zero? (:exit result))
        (throw (ex-info (str "Command failed: " (first args))
                        {:cmd args :exit (:exit result) :err (:err result)}))))
    (apply proc/shell args)))

(defn sh-out
  "Run a shell command and return stdout as a trimmed string."
  [& args]
  (-> (apply proc/shell {:out :string} args) :out str/trim))

(defn which
  "Returns the path to bin if found on PATH, else nil."
  [bin]
  (bfs/which bin))

;; ── Glob ──────────────────────────────────────────────────────────────────────

(defn glob
  "Return all files matching pattern under dir."
  [dir pattern]
  (sort (filter bfs/regular-file? (bfs/glob (bfs/path dir) pattern))))

;; ── Cache paths ───────────────────────────────────────────────────────────────

(defn cache-name
  "Stable filesystem name for a qualified package keyword.
  :repo/pkg → 'repo__pkg';  :repo/vcs/git → 'repo__vcs__git'."
  [pkg]
  (let [ns-part   (namespace pkg)
        name-part (name pkg)]
    (str/replace (if ns-part (str ns-part "/" name-part) name-part) "/" "__")))

(defn staged-dir       [pkg] (bfs/path cache-root "staged"   (cache-name pkg)))
(defn staged-files-dir [pkg] (bfs/path (staged-dir pkg) "files"))
(defn deployed-dir     [pkg] (bfs/path data-root  "deployed" (cache-name pkg)))
(defn deployed-root    []    (bfs/path data-root  "deployed"))

;; ── Staging DSL ───────────────────────────────────────────────────────────────

(defn resolve-spec
  "Resolve a [specifier path] pair to an absolute filesystem path.
  Specifier keywords:
    :src   — package source dir
    :build — own package build subdir
    :stage — own package staging dir (dest only)
    :pkg/build — another package's build subdir (same run)"
  [ctx [loc path]]
  (let [ns-str   (namespace loc)
        loc-name (name loc)]
    (if ns-str
      ;; Cross-package: :themes/build → resolved within same repo, then cache-named
      (let [repo-ns        (some-> (:repo ctx) name)
            dep-pkg        (if repo-ns (keyword repo-ns ns-str) (keyword ns-str))
            dep-cache-name (cache-name dep-pkg)]
        (case loc-name
          "build" (bfs/path (:build-root ctx) dep-cache-name path)))
      ;; Own package
      (case loc-name
        "src"   (bfs/path (:src ctx) path)
        "build" (bfs/path (:build ctx) path)
        "stage" (bfs/path (:stage ctx) path)))))

(defn stage-files
  "Execute a declarative staging ops vector.
  Each op is [:put src-spec dst-spec] or [:put src-spec dst-spec opts],
  where src/dst are [specifier path] pairs (see resolve-spec).
  :tree recursively copies a directory; :glob copies files matching a pattern."
  [ctx ops]
  (doseq [[op src-spec dst-spec & [opts]] ops]
    (let [dst (resolve-spec ctx dst-spec)]
      (case op
        :put  (put (resolve-spec ctx src-spec) dst (or opts {}))
        :tree (put-dir (resolve-spec ctx src-spec) dst (or opts {}))
        :glob (let [[loc pat] src-spec
                    base      (resolve-spec ctx [loc "."])]
                (doseq [f (glob base pat)]
                  (let [rel (bfs/relativize base f)]
                    (put f (bfs/path dst rel) (or opts {})))))))))
