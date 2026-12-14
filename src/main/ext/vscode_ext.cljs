(ns ext.vscode-ext
  (:require ["child_process" :refer [execSync]]
            ["fs" :refer [accessSync constants existsSync lstatSync mkdirSync readdirSync readFileSync readlinkSync statSync symlinkSync unlinkSync]]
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

;; ---------------------------------------------------------------------------
;; Writable check and shadow detection
;; ---------------------------------------------------------------------------

(defn- nearest-existing [p]
  (loop [p p]
    (cond
      (existsSync p) p
      (= p (dirname p)) p
      :else (recur (dirname p)))))

(defn ensure-writable!
  "Throw ex-info with :readonly? when extensions-dir (or its nearest existing
  ancestor) is not writable — e.g. VS Code was started with --extensions-dir
  pointing into the read-only /nix/store."
  [extensions-dir]
  (let [target (nearest-existing extensions-dir)]
    (try
      (accessSync target (.-W_OK constants))
      (catch :default _
        (throw (ex-info (str "VS Code extensions directory \"" extensions-dir
                             "\" is not writable (nearest existing ancestor \"" target
                             "\" denies write access). If VS Code was started with "
                             "--extensions-dir pointing into the read-only nix store, "
                             "declare the flake's extensions in your VS Code nix "
                             "expression instead of syncing them at runtime.")
                        {:readonly? true :dir extensions-dir}))))))

(defn- read-ext-version
  "Version string from an extension dir's package.json, or nil."
  [ext-path]
  (try
    (.-version (js/JSON.parse (readFileSync (join ext-path "package.json") "utf8")))
    (catch :default _ nil)))

(defn version-newer?
  "True when version string a is strictly newer than b (dot-separated numeric
  parts, compared pairwise)."
  [a b]
  (let [parts (fn [v] (mapv #(js/parseInt % 10) (s/split (str v) #"\.")))
        pa    (parts a)
        pb    (parts b)
        n     (max (count pa) (count pb))
        pa    (into pa (repeat (- n (count pa)) 0))
        pb    (into pb (repeat (- n (count pb)) 0))]
    (pos? (compare pa pb))))

(defn shadowed-copies
  "Real (non-symlink) directories in extensions-dir named `<name>-<version>` whose
  package.json version is newer than the version in desired-path. VS Code
  dedupes extensions by id keeping the highest version, so these shadow the
  symlinked nix extension."
  [extensions-dir name desired-path]
  (let [desired-version (read-ext-version desired-path)]
    (if (nil? desired-version)
      []
      (into []
            (keep (fn [entry]
                    (let [p  (join extensions-dir entry)
                          st (safe-lstat p)]
                      (when (and st
                                 (not (.isSymbolicLink st))
                                 (.isDirectory st)
                                 (s/starts-with? entry (str name "-")))
                        (let [v (read-ext-version p)]
                          (when (and v (version-newer? v desired-version))
                            {:name entry :version v}))))))
            (readdirSync extensions-dir)))))

(defn- sync-entries!
  "Link entries (map of extension dir name -> absolute path) into
  extensions-dir.

  Only symlinks whose target starts with managed-prefix (\"/nix/store\" by
  default) are managed: a real file/dir that already exists under the same
  name is left untouched (reported :skipped), and stale managed symlinks are
  removed. Returns a summary map with :added, :updated, :removed and
  :skipped name vectors."
  [entries extensions-dir managed-prefix]
  (ensure-writable! extensions-dir)
  (let [desired       entries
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
       (doseq [ext-name (concat (:added summary) (:updated summary))
               shadow   (shadowed-copies extensions-dir ext-name (get desired ext-name))]
         (logger/warn (str "VS Code extension \"" ext-name "\" is also installed as \""
                           (:name shadow) "\" (version " (:version shadow)
                           "); VS Code keeps the highest version per extension id, so the "
                           "flake's copy may not activate — remove the installed copy to use it")))
       summary)))

(defn sync-extensions!
  "Link every extension found in store-paths into extensions-dir. See
  sync-entries! for the management semantics."
  ([store-paths extensions-dir]
   (sync-extensions! store-paths extensions-dir "/nix/store"))
  ([store-paths extensions-dir managed-prefix]
   (sync-entries! (into {} (mapcat extension-dirs) store-paths)
                  extensions-dir
                  managed-prefix)))

;; ---------------------------------------------------------------------------
;; Orchestration
;; ---------------------------------------------------------------------------

(def extensions-dir-env-var "NIX_ENV_SELECTOR_EXTENSIONS_DIR")

(defn- install-dir?
  "True when dir looks like a VS Code extensions dir the running extension is
  installed in (it contains the extensions.json manifest)."
  [dir]
  (and (not-empty dir)
       (existsSync (join dir "extensions.json"))))

(defn app-default-dir
  "The app-default user extensions dir: ~/.vscode-oss/extensions for Codium,
  ~/.vscode/extensions otherwise. This is what an unwrapped VS Code scans, and
  a writable fallback when the scanned dir is a read-only nix-store bundle."
  [app-name]
  (join (homedir)
        (if (and (string? app-name) (s/includes? (s/lower-case app-name) "codium"))
          ".vscode-oss"
          ".vscode")
        "extensions"))

(defn extensions-dir
  "Resolve the directory VS Code scans for user-installed extensions.
  Priority:
  1. the $NIX_ENV_SELECTOR_EXTENSIONS_DIR override;
  2. the directory the running extension is installed in, when that directory
     contains extensions.json — covers normal installs (~/.vscode/extensions),
     extension bundles passed via --extensions-dir (e.g. nixpkgs
     vscode-with-extensions, whose bundle dir is read-only), and remote
     sessions (~/.vscode-server/extensions). A dev host
     (--extensionDevelopmentPath pointing at a repo checkout) has no
     extensions.json next to it and falls through;
  3. remote sessions (vscode-remote scheme): dirname of the extension path;
  4. the app-default user dir (see app-default-dir)."
  [{:keys [extension-path extension-scheme app-name]}]
  (or (not-empty (aget js/process.env extensions-dir-env-var))
      (when (not-empty extension-path)
        (let [parent (dirname extension-path)]
          (when (install-dir? parent)
            parent)))
      (when (and (not-empty extension-path) (= "vscode-remote" extension-scheme))
        (dirname extension-path))
      (app-default-dir app-name)))

(defn writable?
  "True when dir (or its nearest existing ancestor) allows writing."
  [dir]
  (try
    (accessSync (nearest-existing dir) (.-W_OK constants))
    true
    (catch :default _ false)))

(defn bundle-entries
  "Map of entry name -> path for every extension entry in an extensions dir
  (e.g. a read-only nix-store --extensions-dir bundle). extensions.json is
  excluded — VS Code manages its own manifest in writable dirs."
  [ext-dir]
  (if (existsSync ext-dir)
    (into {}
          (keep (fn [name]
                  (let [p (join ext-dir name)]
                    (when (and (not= name "extensions.json")
                               (existsSync p)
                               (try (.isDirectory (statSync p))
                                    (catch :default _ false)))
                      [name p]))))
          (readdirSync ext-dir))
    {}))

(defn sync-to-target!
  "Link entries into the scanned extensions dir when it is writable; otherwise
  into fallback (the app-default user dir), additionally merging in the
  read-only scanned dir's own bundle entries so that relaunching VS Code with
  --extensions-dir fallback keeps the bundle's extensions (including this
  one). Returns the sync summary assoc'd with :scanned and :target."
  [entries scanned fallback]
  (let [target  (if (writable? scanned) scanned fallback)
        entries (if (= target scanned)
                  entries
                  (merge (bundle-entries scanned) entries))]
    (when (not= target scanned)
      (logger/warn (str "VS Code extensions dir \"" scanned "\" is read-only; linking into \""
                        target "\" instead. Relaunch VS Code with --extensions-dir \"" target
                        "\" to activate the extensions.")))
    (assoc (sync-entries! entries target "/nix/store")
           :scanned scanned
           :target  target)))

(defn sync-flake-extensions
  "Build `dir#attr` with nix and link the resulting extensions into the VS Code
  extensions dir (see sync-to-target!). Returns the sync summary map (with
  :scanned/:target), or nil when dir/attr are empty or the build produces no
  outputs."
  [{:keys [nix-bin dir attr extension-path extension-scheme app-name]}]
  (when (and (not-empty dir) (not-empty attr))
    (let [store-paths (build-flake-extensions nix-bin dir attr)]
      (if (empty? store-paths)
        (do (logger/warn (str "Flake attribute \"" attr "\" produced no build outputs"))
            nil)
        (let [scanned (extensions-dir {:extension-path   extension-path
                                       :extension-scheme extension-scheme
                                       :app-name         app-name})]
          (sync-to-target! (into {} (mapcat extension-dirs) store-paths)
                           scanned
                           (app-default-dir app-name)))))))
