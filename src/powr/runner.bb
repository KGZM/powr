(ns powr.runner
  (:require [babashka.fs    :as bfs]
            [pkg.fs         :as fs]
            [pkg.core       :as p]
            [clojure.string :as str]))

;; pkg.fs and pkg.core are required above so their aliases (fs, p) are in scope
;; when load-file evaluates build.clj — no require boilerplate needed in build files.

;; Reconstruct a package context map from POWR_* environment variables.
;; The parent powr process sets these before spawning this subprocess.
(defn- ctx-from-env []
  (let [g #(System/getenv %)]
    (cond-> {}
      (g "POWR_SRCDIR")     (assoc :src        (g "POWR_SRCDIR"))
      (g "POWR_BUILDDIR")   (assoc :build      (g "POWR_BUILDDIR"))
      (g "POWR_BUILD_ROOT") (assoc :build-root (g "POWR_BUILD_ROOT"))
      (g "POWR_STAGEDIR")   (assoc :stage      (g "POWR_STAGEDIR"))
      (g "POWR_REPO")       (assoc :repo       (keyword (g "POWR_REPO")))
      (g "POWR_REPO_ROOT")  (assoc :repo-root  (g "POWR_REPO_ROOT"))
      (g "POWR_SRCDIR")     (assoc :pkg
                              (let [p (bfs/path (g "POWR_SRCDIR") "package.edn")]
                                (when (bfs/exists? p)
                                  (clojure.edn/read-string (slurp (str p))))))
      true (assoc :staged
             (->> (System/getenv)
                  (filter #(str/starts-with? (key %) "POWR_STAGED_"))
                  (into {} (map (fn [[k v]]
                                  ;; POWR_STAGED_FOO_BAR → :foo-bar
                                  [(keyword (str/replace (str/lower-case (subs k 12)) "_" "-"))
                                   v]))))))))

(let [[build-clj hook-str] *command-line-args*
      hook (keyword hook-str)
      ctx  (ctx-from-env)]
  (when-not (bfs/exists? (bfs/path build-clj))
    (binding [*out* *err*]
      (println (str "runner: no build.clj: " build-clj)))
    (System/exit 1))
  (load-file build-clj)
  (try
    (let [hook-fn (resolve (symbol hook-str))]
      (when-not hook-fn
        (binding [*out* *err*]
          (println (str "runner: hook not found: " hook-str)))
        (System/exit 1))
      (case hook
        :prereq (when-not (hook-fn ctx)
                  (System/exit 1))
        (hook-fn ctx)))
    (catch Exception e
      (binding [*out* *err*]
        (println (str "hook error (" hook-str "): " (ex-message e)))
        (when (instance? clojure.lang.ExceptionInfo e)
          (println (str "  " (pr-str (ex-data e))))))
      (System/exit 1))))
