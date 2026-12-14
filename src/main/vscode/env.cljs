(ns vscode.env
  (:require ["vscode" :refer [env]]))

(set! *warn-on-infer* false)

(def app-name (.-appName env))
