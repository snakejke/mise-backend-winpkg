(ns winpkg.providers.winget
  (:require [babashka.fs :as fs]
            [babashka.http-client :as http]
            [cheshire.core :as json]
            [clj-yaml.core :as yaml]
            [clojure.string :as str]
            [winpkg.zip-range :as zr]))

(defn- gh-headers []
  (let [tok (or (System/getenv "GITHUB_TOKEN") (System/getenv "GH_TOKEN"))]
    (cond-> {"Accept" "application/vnd.github+json"
             "User-Agent" "mise-backend-winpkg"}
      (not (str/blank? tok)) (assoc "Authorization" (str "Bearer " tok)))))

(defn pkg-id->manifest-dir
  "Microsoft.WinDbg -> 'manifests/m/Microsoft/WinDbg'"
  [pkg-id]
  (let [parts (str/split pkg-id #"\.")
        first-char (str/lower-case (subs (first parts) 0 1))]
    (str "manifests/" first-char "/" (str/join "/" parts))))

(defn version-sort-key [v]
  (mapv (fn [part]
          (if (re-matches #"\d+" part)
            [0 (Long/parseLong part) ""]
            [1 0 part]))
        (str/split v #"[\.\-\+]")))

(defn list-versions [{:keys [id]}]
  (let [dir  (pkg-id->manifest-dir id)
        url  (str "https://api.github.com/repos/microsoft/winget-pkgs/contents/" dir)
        resp (http/get url {:headers (gh-headers) :throw false})]
    (when (not= 200 (:status resp))
      (throw (ex-info (str "GitHub API HTTP " (:status resp) " for winget package " id)
                      {:url url})))
    (->> (json/parse-string (:body resp) true)
         (filter #(= "dir" (:type %)))
         (map :name)
         (sort-by version-sort-key)
         vec)))

(defn select-installer
  "Applies winget manifest field inheritance and selects the installer for the target architecture."
  [manifest target-arch]
  (let [defaults (select-keys manifest [:InstallerType :NestedInstallerType :NestedInstallerFiles :Architecture])
        entries  (map #(merge defaults %) (:Installers manifest))]
    (or (first (filter #(= target-arch (some-> (:Architecture %) str/lower-case)) entries))
        (first (filter #(= "neutral"   (some-> (:Architecture %) str/lower-case)) entries)))))

(defn- fetch-installer-manifest [pkg-id version]
  (let [dir  (pkg-id->manifest-dir pkg-id)
        base (str "https://raw.githubusercontent.com/microsoft/winget-pkgs/master/" dir "/" version "/")
        r1   (http/get (str base pkg-id ".installer.yaml") {:throw false})
        resp (if (= 200 (:status r1))
               r1
               (http/get (str base pkg-id ".yaml") {:throw false}))]
    (when (not= 200 (:status resp))
      (throw (ex-info (str "Winget installer manifest not found for " pkg-id "@" version)
                      {:status (:status resp)})))
    (yaml/parse-string (:body resp))))

(defn install [{:keys [id version arch install_path download_path options]}]
  (let [manifest  (fetch-installer-manifest id version)
        inst      (or (select-installer manifest arch)
                      (throw (ex-info (str "No " arch " installer in winget manifest for " id "@" version)
                                      {:id id :version version})))
        url       (:InstallerUrl inst)
        sha256    (:InstallerSha256 inst)
        itype     (some-> (:InstallerType inst) str/lower-case)
        dl-dir    (or download_path install_path)
        payload   (str install_path "/payload")
        bundle?   (boolean (re-find #"(?i)\.(msixbundle|appxbundle)$" url))
        strict?   (= "true" (get options "verify_full_sha256"))]
    (cond
      bundle?
      (zr/extract-inner-from-remote-bundle!
       url
       (zr/arch-entry-pred arch)
       dl-dir
       payload
       {:use-range       (and (not strict?) (not= "false" (get options "range")))
        :expected-sha256 (when strict? sha256)})

      (or (= itype "zip") (= itype "msix") (= itype "appx")
          (re-find #"(?i)\.(zip|msix|appx)$" url))
      (let [archive (str dl-dir "/package.zip")]
        (zr/download-file! url archive sha256)
        ;; File is on disk: ZipFile instead of ZipInputStream (MSIX/ZIP64 JDK bug)
        (try
          (zr/unpack-zip-file! archive payload)
          (finally
            (when-not download_path
              (fs/delete-if-exists archive)))))

      (= itype "portable")
      (let [fname (let [p (.getPath (java.net.URI. url))]
                    (last (str/split p #"/")))
            dest  (str payload "/" fname)]
        (fs/create-dirs payload)
        (zr/download-file! url dest sha256))

      :else
      (throw (ex-info (str "Unsupported winget InstallerType '" itype "' (refusing to run opaque GUI/system installer)")
                      {:installer-type itype :url url})))
    {:installed-version version
     :path-dirs         ["payload"]
     :meta              {:provider "winget" :package_id id :url url :sha256 sha256}}))
