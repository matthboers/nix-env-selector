(ns vscode.env
  (:require ["vscode" :refer [env]]))

(set! *warn-on-infer* false)

(def app-name (.-appName env))

(def ^:private clipboard' (.-clipboard env))

(defn clipboard-write [s]
  (.writeText clipboard' s))
