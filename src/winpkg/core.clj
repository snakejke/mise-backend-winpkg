(ns winpkg.core
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]
            [winpkg.providers.msvc :as msvc]
            [winpkg.providers.sdk :as sdk]
            [winpkg.providers.store :as store]
            [winpkg.providers.winget :as winget]))

(defn log [& args]
  (binding [*out* *err*]
    (apply println "[winpkg]" args)
    (flush)))

(defn parse-tool-spec
  "Parses 'store/9N0W1B2BXGNZ' -> {:provider :store :id '9N0W1B2BXGNZ'}"
  [tool]
  (let [[provider id] (str/split (str tool) #"/" 2)]
    (when (or (str/blank? provider) (str/blank? id))
      (throw (ex-info (str "Invalid tool format '" tool "'. Expected '<provider>/<id>', e.g. store/9N0W1B2BXGNZ or winget/Microsoft.WinDbg")
                      {:tool tool})))
    {:provider (keyword (str/lower-case provider))
     :id id}))

(defn- resolve-provider [provider-kw]
  (case provider-kw
    :store  {:list-versions store/list-versions
             :install       store/install}
    :winget {:list-versions winget/list-versions
             :install       winget/install}
    :sdk    {:list-versions sdk/list-versions
             :install       sdk/install}
    :msvc   {:list-versions msvc/list-versions
             :install       msvc/install}
    (throw (ex-info (str "Unknown winpkg provider: " (name provider-kw))
                    {:provider provider-kw}))))

(defn parse-bin-dirs [options default-dirs]
  (if-let [raw (get options "bin_dirs")]
    (->> (str/split raw #",")
         (map str/trim)
         (remove str/blank?)
         (mapv #(if (= "." %) "payload" (str "payload/" %))))
    default-dirs))

(defn write-mise-env!
  "Writes mise-env.json into install_path for fast hot-path reading from Lua."
  [install-path {:keys [path-dirs env-vars version source-meta]}]
  (let [manifest {:path_dirs (vec path-dirs)
                  :env_vars  (vec (or env-vars []))
                  :version   version
                  :meta      (or source-meta {})}
        out-file (fs/file install-path "mise-env.json")]
    (spit out-file (json/generate-string manifest {:pretty true}))))

(defn verify-check-exe! [install-path options]
  (when-let [rel (get options "check_exe")]
    (let [payload (fs/path install-path "payload")
          ;; A '*' in check_exe means glob — for versioned path components,
          ;; e.g. "VC/Tools/MSVC/*/bin/Hostx64/x64/cl.exe"
          glob?   (str/includes? rel "*")
          found?  (if glob?
                    (seq (fs/glob payload rel))
                    (fs/exists? (fs/path payload rel)))
          ;; NB: (fs/path payload rel) with '*' throws InvalidPathException
          ;; on Windows — build the glob error string without fs/path
          expected (if glob?
                     (str payload "/" rel)
                     (str (fs/path payload rel)))]
      (when-not found?
        (throw (ex-info (str "Expected binary not found after install: " expected)
                        {:expected expected}))))))

(defn -main [& [action]]
  (try
    (let [raw-ctx (System/getenv "WINPKG_CTX_JSON")
          ctx     (if (str/blank? raw-ctx) {} (json/parse-string raw-ctx true))
          ;; keep options with string keys (from TOML)
          options (when (map? (:options ctx))
                    (into {} (map (fn [[k v]] [(name k) v]) (:options ctx))))
          {:keys [provider id]} (parse-tool-spec (:tool ctx))
          handlers (resolve-provider provider)
          req (assoc ctx :id id :options (or options {}))]
      (case action
        "list-versions"
        (let [versions ((:list-versions handlers) req)]
          (println (json/generate-string {:versions (vec versions)})))

        "install"
        (let [res ((:install handlers) req)
              path-dirs (parse-bin-dirs (:options req) (or (:path-dirs res) ["payload"]))]
          (verify-check-exe! (:install_path req) (:options req))
          (write-mise-env! (:install_path req)
                           {:path-dirs   path-dirs
                            :env-vars    (:env-vars res)
                            :version     (or (:installed-version res) (:version req))
                            :source-meta (:meta res)})
          (println (json/generate-string {:ok true})))

        (throw (ex-info (str "Unknown action: " action) {:action action}))))
    (catch Throwable t
      (binding [*out* *err*]
        (println "[winpkg ERROR]" (.getMessage t))
        (when-let [d (ex-data t)]
          (println "[winpkg DATA]" (pr-str d))))
      (System/exit 1))))
