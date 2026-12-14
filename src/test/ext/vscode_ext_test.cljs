(ns ext.vscode-ext-test
  (:require [cljs.test :refer-macros [deftest testing is]]
            [clojure.string :as s]
            ["fs" :refer [chmodSync existsSync lstatSync mkdirSync readFileSync readlinkSync rmSync symlinkSync writeFileSync]]
            ["os" :refer [tmpdir]]
            ["path" :refer [join]]
            [ext.vscode-ext :as vext]))

(defn- tmpdir! []
  (join (tmpdir) (str "vext-test-" (random-uuid))))

(defn- mk-store!
  "Create a fake built store path with share/vscode/extensions/<name>/package.json."
  [root names]
  (let [ext-root (join root "share" "vscode" "extensions")]
    (doseq [n names]
      (let [d (join ext-root n)]
        (mkdirSync d #js {:recursive true})
        (writeFileSync (join d "package.json") "{}")))
    root))

(defn- rm! [p]
  (rmSync p #js {:recursive true :force true}))

;; ---------------------------------------------------------------------------
;; parse-build-json
;; ---------------------------------------------------------------------------

(deftest parse-build-json-test
  (testing "single build result"
    (is (= ["/nix/store/aaa-out"]
           (vext/parse-build-json "[{\"drvPath\":\"/nix/store/x.drv\",\"outputs\":{\"out\":\"/nix/store/aaa-out\"}}]"))))

  (testing "multiple build results"
    (is (= ["/a" "/b"]
           (vext/parse-build-json "[{\"outputs\":{\"out\":\"/a\"}},{\"outputs\":{\"out\":\"/b\"}}]"))))

  (testing "empty result"
    (is (= [] (vext/parse-build-json "[]")))))

;; ---------------------------------------------------------------------------
;; build-extensions-cmd
;; ---------------------------------------------------------------------------

(deftest build-extensions-cmd-test
  (testing "default nix binary"
    (is (= "nix build --json --no-write-lock-file --no-link \"/r#vscode-extensions\""
           (vext/build-extensions-cmd nil "/r" "vscode-extensions"))))

  (testing "custom nix binary with escaped space"
    (is (= "/opt/my\\ nix/bin/nix build --json --no-write-lock-file --no-link \"/r#vscode-extensions\""
           (vext/build-extensions-cmd "/opt/my nix/bin/nix" "/r" "vscode-extensions")))))

;; ---------------------------------------------------------------------------
;; extension-dirs
;; ---------------------------------------------------------------------------

(deftest extension-dirs-test
  (testing "finds extension dirs in nixpkgs layout"
    (let [root (mk-store! (tmpdir!) ["a.one" "b.two"])]
      (let [dirs (vext/extension-dirs root)]
        (is (= #{"a.one" "b.two"} (set (keys dirs))))
        (is (= (join root "share" "vscode" "extensions" "a.one")
               (get dirs "a.one"))))
      (rm! root)))

  (testing "missing layout yields empty map"
    (let [root (tmpdir!)]
      (is (= {} (vext/extension-dirs root)))
      (rm! root))))

;; ---------------------------------------------------------------------------
;; sync-extensions!
;; ---------------------------------------------------------------------------

(deftest sync-extensions!-test
  (let [base    (join (tmpdir) (str "vext-test-" (random-uuid)))
        store-a (mk-store! (join base "store-a") ["a.one"])
        store-b (mk-store! (join base "store-b") ["b.two"])
        ext-dir (join base "extensions")]
    (try
      (testing "initial sync links all extensions into the extensions dir"
        (let [s (vext/sync-extensions! [store-a store-b] ext-dir base)]
          (is (= #{"a.one" "b.two"} (set (:added s))))
          (is (= [] (:updated s) (:removed s) (:skipped s)))
          (is (= (join store-a "share" "vscode" "extensions" "a.one")
                 (readlinkSync (join ext-dir "a.one"))))
          (is (= (join store-b "share" "vscode" "extensions" "b.two")
                 (readlinkSync (join ext-dir "b.two"))))))

      (testing "re-sync with unchanged stores is a no-op"
        (let [s (vext/sync-extensions! [store-a store-b] ext-dir base)]
          (is (= [] (:added s) (:updated s) (:removed s) (:skipped s)))))

      (testing "changed store path updates the symlink"
        (let [store-a2 (mk-store! (join base "store-a2") ["a.one"])
              s        (vext/sync-extensions! [store-a2 store-b] ext-dir base)]
          (is (= ["a.one"] (:updated s)))
          (is (= (join store-a2 "share" "vscode" "extensions" "a.one")
                 (readlinkSync (join ext-dir "a.one"))))
          (rm! store-a2)))

      (testing "extensions missing from the flake are unlinked"
        (let [s (vext/sync-extensions! [store-b] ext-dir base)]
          (is (= ["a.one"] (:removed s)))
          (is (not (existsSync (join ext-dir "a.one"))))))

      (testing "real (non-symlink) entries are skipped, foreign symlinks kept"
        (let [real-dir (join ext-dir "c.three")
              _        (mkdirSync real-dir #js {:recursive true})
              _        (writeFileSync (join real-dir "package.json") "{}")
              _        (symlinkSync "/tmp" (join ext-dir "other.link"))
              store-c  (mk-store! (join base "store-c") ["c.three"])
              s        (vext/sync-extensions! [store-b store-c] ext-dir base)]
          (is (= ["c.three"] (:skipped s)))
          (is (.isDirectory (lstatSync real-dir)))
          (is (existsSync (join ext-dir "other.link")))
          (rm! store-c)))

      (testing "extensions.json and other VS Code-managed files are never modified"
        (let [manifest (join ext-dir "extensions.json")
              _        (writeFileSync manifest "[{\"identifier\":{\"id\":\"marketplace.ext\"}}]")
              before   (readFileSync manifest "utf8")
              _        (vext/sync-extensions! [store-a store-b] ext-dir base)]
          (is (= before (readFileSync manifest "utf8")))
          (is (.isFile (lstatSync manifest)))))

      (finally
        (rm! base)))))

;; ---------------------------------------------------------------------------
;; extensions-dir
;; ---------------------------------------------------------------------------

(defn- mk-install!
  "Create <root>/extensions/<ext-dir-name> plus an extensions.json manifest in
  <root>/extensions, and return the extension's install path."
  [root ext-dir-name]
  (let [exts   (join root "extensions")
        ext-p  (join exts ext-dir-name)]
    (mkdirSync ext-p #js {:recursive true})
    (writeFileSync (join exts "extensions.json") "[]")
    ext-p))

(deftest extensions-dir-test
  (testing "local VS Code session without extension path uses ~/.vscode/extensions"
    (is (s/ends-with? (vext/extensions-dir {:app-name "Visual Studio Code"})
                       (join ".vscode" "extensions"))))
  (testing "local Codium session uses ~/.vscode-oss/extensions"
    (is (s/ends-with? (vext/extensions-dir {:app-name "VSCodium"})
                       (join ".vscode-oss" "extensions"))))
  (testing "remote session uses the running extension's install location (vscode-server)"
    (is (= "/home/u/.vscode-server/extensions"
           (vext/extensions-dir {:extension-path   "/home/u/.vscode-server/extensions/nix-env-selector-1.3.2"
                                  :extension-scheme "vscode-remote"
                                  :app-name         "Visual Studio Code"}))))
  (testing "dev host (extension in --extensionDevelopmentPath) still uses the app default"
    (is (s/ends-with? (vext/extensions-dir {:extension-path   "/repo/nix-env-selector"
                                            :extension-scheme "file"
                                            :app-name         "Visual Studio Code"})
                       (join ".vscode" "extensions"))))
  (testing "extension installed in a scanned dir (has extensions.json) resolves to that dir"
    (let [base      (tmpdir!)
          ext-path  (mk-install! base "arrterian.nix-env-selector-1.3.2")]
      (try
        (is (= (join base "extensions")
               (vext/extensions-dir {:extension-path   ext-path
                                     :extension-scheme "file"
                                     :app-name         "Visual Studio Code"})))
        (finally (rm! base)))))
  (testing "extension bundle passed via --extensions-dir (nix store) resolves to the bundle's extensions dir"
    (let [base      (tmpdir!)
          ext-path  (mk-install! (join base "store-bundle" "share" "vscode") "arrterian.nix-env-selector")]
      (try
        (is (= (join base "store-bundle" "share" "vscode" "extensions")
               (vext/extensions-dir {:extension-path   ext-path
                                     :extension-scheme "file"
                                     :app-name         "Visual Studio Code"})))
        (finally (rm! base)))))
  (testing "remote session with extensions.json present resolves to the vscode-server dir"
    (let [base     (tmpdir!)
          ext-path (mk-install! (join base ".vscode-server") "arrterian.nix-env-selector-1.3.2")]
      (try
        (is (= (join base ".vscode-server" "extensions")
               (vext/extensions-dir {:extension-path   ext-path
                                     :extension-scheme "vscode-remote"
                                     :app-name         "Visual Studio Code"})))
        (finally (rm! base)))))
  (testing "NIX_ENV_SELECTOR_EXTENSIONS_DIR overrides everything"
    (aset js/process.env vext/extensions-dir-env-var "/custom/ext-dir")
    (try
      (is (= "/custom/ext-dir"
             (vext/extensions-dir {:extension-path   "/x/y"
                                   :extension-scheme "vscode-remote"
                                   :app-name         "Visual Studio Code"})))
      (finally
        (js-delete js/process.env vext/extensions-dir-env-var)))))

;; ---------------------------------------------------------------------------
;; version-newer? / shadowed-copies
;; ---------------------------------------------------------------------------

(deftest version-newer?-test
  (is (vext/version-newer? "2.8.10" "2.8.3"))
  (is (not (vext/version-newer? "2.8.3" "2.8.10")))
  (is (vext/version-newer? "1.0.1" "1.0"))
  (is (not (vext/version-newer? "1.0" "1.0")))
  (is (not (vext/version-newer? "2.8.3" "2.8.3"))))

(deftest shadowed-copies-test
  (let [base    (tmpdir!)
        store   (mk-store! (join base "store") ["a.one"])
        ext-dir (join base "extensions")
        desired (join store "share" "vscode" "extensions" "a.one")]
    (try
      (writeFileSync (join desired "package.json") "{\"version\":\"1.0.0\"}")
      (mkdirSync ext-dir #js {:recursive true})
      (doseq [[d v] [["a.one-2.0.0" "2.0.0"]   ; newer marketplace copy: shadows
                     ["a.one-0.5.0" "0.5.0"]   ; older: does not shadow
                     ["b.two-9.9.9" "9.9.9"]]] ; different id: ignored
        (let [p (join ext-dir d)]
          (mkdirSync p #js {:recursive true})
          (writeFileSync (join p "package.json") (str "{\"version\":\"" v "\"}"))))
      (is (= [{:name "a.one-2.0.0" :version "2.0.0"}]
             (vext/shadowed-copies ext-dir "a.one" desired)))
      (finally
        (rm! base)))))

;; ---------------------------------------------------------------------------
;; read-only extensions dir
;; ---------------------------------------------------------------------------

(deftest sync-extensions!-readonly-test
  (let [base  (tmpdir!)
        store (mk-store! (join base "store") ["a.one"])
        ro    (join base "ro" "extensions")]
    (mkdirSync ro #js {:recursive true})
    (chmodSync ro 8r555)
    (try
      (let [e (try (vext/sync-extensions! [store] ro)
                   (catch :default e e))]
        (is (some? e))
        (is (:readonly? (ex-data e)))
        (is (= ro (:dir (ex-data e)))))
      (finally
        (chmodSync ro 8r755)
        (rm! base)))))

;; ---------------------------------------------------------------------------
;; writable? / sync-to-target!
;; ---------------------------------------------------------------------------

(deftest writable?-test
  (let [base (tmpdir!)]
    (mkdirSync base #js {:recursive true})
    (try
      (is (vext/writable? base))
      (is (vext/writable? (join base "does-not-exist-yet")))
      (chmodSync base 8r555)
      (is (not (vext/writable? base)))
      (is (not (vext/writable? (join base "sub"))))
      (finally
        (chmodSync base 8r755)
        (rm! base)))))

(deftest sync-to-target!-writable-test
  (let [base     (tmpdir!)
        store    (mk-store! (join base "store") ["b.two"])
        scanned  (join base "scanned")
        fallback (join base "fallback")]
    (try
      (let [s (vext/sync-to-target! (vext/extension-dirs store) scanned fallback)]
        (is (= scanned (:scanned s) (:target s)))
        (is (= ["b.two"] (:added s)))
        (is (= (join store "share" "vscode" "extensions" "b.two")
               (readlinkSync (join scanned "b.two")))))
      (finally
        (rm! base)))))

(deftest sync-to-target!-readonly-mirror-test
  (let [base     (tmpdir!)
        store    (mk-store! (join base "store") ["b.two"])
        ext-a    (mk-store! (join base "store-a") ["a.one"])
        bundle   (join base "bundle" "extensions")
        fallback (join base "mirror")]
    (mkdirSync bundle #js {:recursive true})
    (writeFileSync (join bundle "extensions.json") "[]")
    (symlinkSync (get (vext/extension-dirs ext-a) "a.one") (join bundle "a.one"))
    (chmodSync bundle 8r555)
    (try
      (let [s (vext/sync-to-target! (vext/extension-dirs store) bundle fallback)]
        (is (= bundle (:scanned s)))
        (is (= fallback (:target s)))
        (is (= #{"a.one" "b.two"} (set (:added s))))
        ;; bundle entries are mirrored, extensions.json is not
        (is (= (join bundle "a.one") (readlinkSync (join fallback "a.one"))))
        (is (= (join store "share" "vscode" "extensions" "b.two")
               (readlinkSync (join fallback "b.two"))))
        (is (not (existsSync (join fallback "extensions.json"))))
        ;; re-run is a no-op
        (let [s2 (vext/sync-to-target! (vext/extension-dirs store) bundle fallback)]
          (is (= [] (:added s2) (:updated s2) (:removed s2) (:skipped s2)))))
      (finally
        (chmodSync bundle 8r755)
        (rm! base)))))
