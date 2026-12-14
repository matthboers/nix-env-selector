(ns ext.vscode-ext
  (:require ["child_process" :refer [execSync]]
            ["fs" :refer [existsSync lstatSync mkdirSync readdirSync readlinkSync statSync symlinkSync unlinkSync]]
            ["os" :refer [homedir]]
            ["path" :refer [dirname join]]
            [clojure.string :as s]
            [utils.interop :refer [js->clj']]
            [utils.logger :as logger]))

;; ---------------------------------------------------------------------------
;; Build the flake's extensions attribute
;; ---------------------------------------------------------------------------

(defn build-extensions-cmd
  "Shell command that builds `dir#attr` and prints the out paths as JSON."
  [nix-bin dir attr]
  (str (if (empty? nix-bin) "nix" (s/replace nix-bin #" " "\\ "))
       " build --json --no-write-lock-file --no-link"
       " \"" dir "#" attr "\""))

(defn parse-build-json
  "Parse `nix build --json` output into a vector of store output paths."
  [json-str]
  (let [parsed  (js->clj' (js/JSON.parse json-str))
        results (if (sequential? parsed) parsed [parsed])]
    (vec (keep #(-> % :outputs :out) results))))

(defn build-flake-extensions
  "Run `nix build --json --no-link <dir>#<attr>` in dir and return the vector
  of built store paths. Throws when the nix command fails."
  [nix-bin dir attr]
  (let [cmd (build-extensions-cmd nix-bin dir attr)]
    (logger/info (str "Running: " cmd " (cwd=" dir ")"))
    (let [stdout (.toString (execSync cmd #js {:cwd dir :maxBuffer (* 64 1024 1024)}))]
      (logger/debug (str "stdout:\n" stdout))
      (parse-build-json stdout))))

;; ---------------------------------------------------------------------------
;; Link built extensions into the VS Code user extensions dir
;; ---------------------------------------------------------------------------

(defn extension-dirs
  "Map of extension dir name -> absolute path inside one built store path.
  Expects the nixpkgs layout <store-path>/share/vscode/extensions/*."
  [store-path]
  (let [root (join store-path "share" "vscode" "extensions")]
    (if (existsSync root)
      (into {}
            (keep (fn [name]
                    (let [p (join root name)]
                      (when (and (existsSync p)
                                 (try (.isDirectory (statSync p))
                                      (catch :default _ false)))
                        [name p]))))
            (readdirSync root))
      (do (logger/warn (str "No share/vscode/extensions directory in " store-path))
          {}))))

(defn- safe-lstat [p]
  (try (lstatSync p) (catch :default _ nil)))

(defn sync-extensions!
  "Link every extension found in store-paths into extensions-dir.

  Only symlinks whose target starts with managed-prefix (\"/nix/store\" by
  default) are managed: a real file/dir that already exists under the same
  name is left untouched (reported :skipped), and stale managed symlinks are
  removed. Returns a summary map with :added, :updated, :removed and
  :skipped name vectors."
  ([store-paths extensions-dir]
   (sync-extensions! store-paths extensions-dir "/nix/store"))
  ([store-paths extensions-dir managed-prefix]
   (let [desired       (into {} (mapcat extension-dirs) store-paths)
         desired-names (set (keys desired))]
     (when-not (existsSync extensions-dir)
       (mkdirSync extensions-dir #js {:recursive true}))
     (let [existing (readdirSync extensions-dir)
           step   (fn [acc name]
                    (let [link-path (join extensions-dir name)
                          target    (get desired name)
                          st        (safe-lstat link-path)]
                      (cond
                        (nil? st)
                        (do (symlinkSync target link-path)
                            (update acc :added conj name))

                        (.isSymbolicLink st)
                        (if (= (readlinkSync link-path) target)
                          acc
                          (do (unlinkSync link-path)
                              (symlinkSync target link-path)
                              (update acc :updated conj name)))

                        :else
                        (do (logger/warn (str "VS Code extension \"" name "\" already exists and is not a nix symlink; skipping"))
                            (update acc :skipped conj name)))))
           clean  (fn [acc name]
                    (if (contains? desired-names name)
                      acc
                      (let [link-path (join extensions-dir name)
                            st        (safe-lstat link-path)]
                        (if (and st
                                 (.isSymbolicLink st)
                                 (s/starts-with? (readlinkSync link-path) managed-prefix))
                          (do (unlinkSync link-path)
                              (update acc :removed conj name))
                          acc))))
           summary (reduce clean
                           (reduce step {:added [] :updated [] :removed [] :skipped []}
                                   (sort desired-names))
                           (sort existing))]
       (doseq [[k v] summary]
         (when (seq v)
           (logger/info (str "VS Code extensions " (name k) ": " (s/join ", " v)))))
       summary))))

;; ---------------------------------------------------------------------------
;; Orchestration
;; ---------------------------------------------------------------------------

(def extensions-dir-env-var "NIX_ENV_SELECTOR_EXTENSIONS_DIR")

(defn extensions-dir
  "Resolve the directory VS Code scans for user-installed extensions.
  Priority: the $NIX_ENV_SELECTOR_EXTENSIONS_DIR override, then the running
  extension's own location in remote sessions (vscode-remote scheme, covers
  ~/.vscode-server), else the app-default user dir — ~/.vscode-oss for
  Codium, ~/.vscode otherwise. The extension's own location is deliberately
  not used for local sessions: in a dev host (--extensionDevelopmentPath) it
  is not the scanned directory."
  [{:keys [extension-path extension-scheme app-name]}]
  (or (not-empty (aget js/process.env extensions-dir-env-var))
      (when (and (not-empty extension-path) (= "vscode-remote" extension-scheme))
        (dirname extension-path))
      (join (homedir)
            (if (and (string? app-name) (s/includes? (s/lower-case app-name) "codium"))
              ".vscode-oss"
              ".vscode")
            "extensions")))

(defn sync-flake-extensions
  "Build `dir#attr` with nix and link the resulting extensions into
  extensions-dir. Returns the sync summary map, or nil when dir/attr are empty
  or the build produces no outputs."
  [{:keys [nix-bin dir attr extensions-dir]}]
  (when (and (not-empty dir) (not-empty attr))
    (let [store-paths (build-flake-extensions nix-bin dir attr)]
      (if (empty? store-paths)
        (do (logger/warn (str "Flake attribute \"" attr "\" produced no build outputs"))
            nil)
        (sync-extensions! store-paths extensions-dir)))))
