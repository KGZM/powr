(ns otherpkg
  (:require [pkg.fs   :as fs]
            [pkg.core :as p]))

(p/manifest :otherpkg

  ;; Optional: check tools/env before anything runs.
  ;; Return falsy or call (p/fail "message") to abort.
  ;; (prereq [ctx]
  ;;   (or (fs/which "mytool") (p/fail "mytool not found")))

  ;; Optional: generate derived files into the build dir.
  ;; (prepare [ctx]
  ;;   (spit (str (fs/build ctx "config.toml")) "# generated\n"))

  (stage [ctx]
    (fs/stage-files ctx
      [;; [:put  [:src "config.yaml"] [:stage ".config/otherpkg/config.yaml"]]
       ;; [:tree [:src "conf.d"]      [:stage ".config/otherpkg/conf.d"]]
       ])))

  ;; Optional: runs after files are deployed to $HOME.
  ;; (post-install [ctx]
  ;;   (when (fs/which "mytool")
  ;;     (fs/sh "mytool" "--reload")))
  )
