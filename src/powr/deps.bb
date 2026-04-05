(ns powr.deps
  (:require [babashka.fs    :as bfs]
            [clojure.edn    :as edn]
            [clojure.string :as str]
            [pkg.fs         :as fs]))

;; ── Repo loading ──────────────────────────────────────────────────────────────

(def repos-dir (bfs/path fs/home-dir ".config" "powr" "repos.d"))

(defn load-repos
  "Read all *.edn files from repos.d. Returns {repo-keyword {:root path}}."
  []
  (if (bfs/exists? repos-dir)
    (->> (filter bfs/regular-file? (bfs/glob repos-dir "*.edn"))
         (into {} (map (fn [f]
                         [(keyword (str/replace (str (bfs/file-name f)) #"\.edn$" ""))
                          (edn/read-string (slurp (str f)))]))))
    {}))

;; ── Registry ──────────────────────────────────────────────────────────────────

(def registry
  "Map of qualified keyword (:repo/pkg) → {:root repo-root :path pkg-dir :repo repo-kw}.
  Built once at startup from repos.d entries."
  (into {}
    (for [[repo-kw {:keys [root]}] (load-repos)
          :when (bfs/exists? (bfs/path root "packages.edn"))
          [pkg-kw rel-path] (edn/read-string (slurp (str (bfs/path root "packages.edn"))))]
      [(keyword (name repo-kw) (name pkg-kw))
       {:root root
        :path (str (bfs/path root rel-path))
        :repo repo-kw}])))

(defn pkg-dir
  "Absolute path to a package's source directory."
  [pkg]
  (if-let [entry (get registry pkg)]
    (bfs/path (:path entry))
    (throw (ex-info (str "Unknown package: " (namespace pkg) "/" (name pkg))
                    {:package pkg}))))

(defn pkg-repo-root
  "Absolute path to the repo root for a package."
  [pkg]
  (if-let [entry (get registry pkg)]
    (:root entry)
    (throw (ex-info (str "Unknown package: " (namespace pkg) "/" (name pkg))
                    {:package pkg}))))

(defn exists?  [pkg] (contains? registry pkg))
(defn discover [] (vec (sort (keys registry))))

;; ── Name resolution ───────────────────────────────────────────────────────────

(defn resolve-name
  "Resolve a package name string to a qualified keyword.
  Accepts 'repo:pkg' or bare 'pkg' (unambiguous across repos).
  Returns nil if not found."
  [s]
  (if (str/includes? s "/")
    (let [[repo pkg] (str/split s #"/" 2)]
      (keyword repo pkg))
    (let [matches (filterv #(= (name %) s) (keys registry))]
      (case (count matches)
        0 nil
        1 (first matches)
        (throw (ex-info (str "Ambiguous package '" s "' — qualify with repo/pkg (repos: "
                             (str/join ", " (sort (map namespace matches))) ")")
                        {:name s :matches matches}))))))

;; ── Metadata ─────────────────────────────────────────────────────────────────

(def ^:private known-hooks
  '#{prereq prepare stage pre-install post-install pre-uninstall post-uninstall})

(defn- read-build-hooks
  "Extract the set of hook keywords defined in a build.clj file.
  Scans top-level (defn <name> ...) forms for names in known-hooks."
  [clj-path]
  (let [reader (java.io.PushbackReader. (java.io.StringReader. (slurp clj-path)))
        forms  (loop [acc []]
                 (let [f (read reader false ::eof)]
                   (if (= f ::eof) acc (recur (conj acc f)))))]
    (->> forms
         (filter #(and (list? %)
                       (= 'defn (first %))
                       (symbol? (second %))
                       (contains? known-hooks (second %))))
         (map (comp keyword name second))
         set)))

(defn- read-meta
  "Read :depends, :hooks, and :files from a package directory.
  package.edn is required. build.clj is optional (hooks-only)."
  [pkg]
  (let [dir        (pkg-dir pkg)
        edn-path   (str (bfs/path dir "package.edn"))
        build-path (str (bfs/path dir "build.clj"))]
    (when-not (bfs/exists? edn-path)
      (throw (ex-info (str "Missing package.edn: " edn-path) {:package pkg})))
    (let [edn (clojure.edn/read-string (slurp edn-path))]
      {:depends (:depends edn [])
       :hooks   (if (bfs/exists? build-path)
                  (read-build-hooks build-path)
                  #{})
       :files   (:files edn [])})))

(defn get-edn
  "Return the raw parsed package.edn map for pkg."
  [pkg]
  (clojure.edn/read-string (slurp (str (bfs/path (pkg-dir pkg) "package.edn")))))

(defn get-depends
  "Return direct dependencies of pkg as qualified keywords, resolved within
  the same repo first, falling back to global bare-name resolution."
  [pkg]
  (let [repo-ns   (namespace pkg)
        bare-deps (:depends (read-meta pkg))]
    (mapv (fn [dep]
            (let [same-repo (keyword repo-ns (name dep))]
              (if (contains? registry same-repo)
                same-repo
                (or (resolve-name (name dep))
                    (throw (ex-info (str "Unknown dependency: " dep)
                                    {:dep dep :package pkg}))))))
          bare-deps)))

(defn get-hooks [pkg] (:hooks (read-meta pkg)))
(defn get-files [pkg] (:files (read-meta pkg)))

;; ── Transitive closure ────────────────────────────────────────────────────────

(defn closure
  "Return the full set of packages including transitive dependencies."
  [pkg-names]
  (loop [to-visit (set pkg-names)
         visited  #{}]
    (if (empty? to-visit)
      visited
      (let [pkg      (first to-visit)
            deps     (get-depends pkg)
            new-deps (remove visited deps)]
        (recur (-> to-visit (disj pkg) (into new-deps))
               (conj visited pkg))))))

;; ── Topological sort (Kahn's algorithm) ──────────────────────────────────────

(defn toposort
  "Return packages in dependency order (dependencies first). Throws on cycles."
  [pkg-names]
  (let [pkgs   (set pkg-names)
        deps   (into {} (map (fn [p] [p (filterv pkgs (get-depends p))]) pkgs))
        in-deg (into {} (map (fn [p] [p (count (get deps p))]) pkgs))
        queue  (into clojure.lang.PersistentQueue/EMPTY
                     (keep #(when (zero? (val %)) (key %)) in-deg))]
    (loop [queue  queue
           in-deg in-deg
           result []]
      (if (empty? queue)
        (if (= (count result) (count pkgs))
          result
          (throw (ex-info "Cycle detected in package dependencies"
                          {:packages pkgs :resolved result})))
        (let [pkg        (peek queue)
              queue      (pop queue)
              result     (conj result pkg)
              dependents (filter (fn [p] (some #{pkg} (get deps p))) pkgs)
              [queue in-deg]
              (reduce (fn [[q d] dep]
                        (let [n (dec (get d dep))]
                          (if (zero? n)
                            [(conj q dep) (assoc d dep n)]
                            [q (assoc d dep n)])))
                      [queue in-deg]
                      dependents)]
          (recur queue in-deg result))))))

;; ── Deployed package list ─────────────────────────────────────────────────────

(defn- cache-name->keyword
  "Reverse of fs/cache-name: 'repo__pkg' → :repo/pkg, 'pkg' → :pkg."
  [s]
  (if (str/includes? s "__")
    (let [idx (.indexOf s "__")]
      (keyword (subs s 0 idx) (subs s (+ idx 2))))
    (keyword s)))

(defn list-deployed
  "List currently deployed package names as qualified keywords."
  []
  (let [d (fs/deployed-root)]
    (if (bfs/exists? d)
      (->> (bfs/list-dir d)
           (filter bfs/directory?)
           (map #(cache-name->keyword (str (bfs/file-name %))))
           sort
           vec)
      [])))
