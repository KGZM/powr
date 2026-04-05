;; Generate and stage the powr wrapper script.
;; The src tree staging is handled by package.edn.
(defn stage [ctx]
  (let [wrapper (str "#!/usr/bin/env bash\n"
                     "exec bb"
                     " -cp \"$(dirname \"$(realpath \"$0\")\")/../lib/powr/src\""
                     " -m powr.core \"$@\"\n")
        tmp     (fs/build ctx "powr")]
    (spit (str tmp) wrapper)
    (fs/put tmp (fs/stage ctx ".local/bin/powr") {:mode "755"})))
