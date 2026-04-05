(ns pkg.core)

(defn fail
  "Abort the build with an error message."
  [msg]
  (binding [*out* *err*]
    (println (str "error: " msg)))
  (System/exit 1))
