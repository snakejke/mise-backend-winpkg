(ns winpkg.providers.sdk
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.string :as str]
            [winpkg.msi :as msi]
            [winpkg.providers.winget :as winget]
            [winpkg.vs-manifest :as vsm]
            [winpkg.zip-range :as zr]))

(defn- log [& args]
  (binding [*out* *err*]
    (apply println "[winpkg:sdk]" args)
    (flush)))

(defn- debuggers-msi-pred [arch]
  (let [prefix (str arch " debuggers and tools-")]
    (fn [fname]
      (let [lc (str/lower-case fname)]
        (and (str/ends-with? lc ".msi")
             (str/starts-with? lc prefix))))))

(defn- wpt-msi-pred
  "WPT is installed as a pair of MSIs into one folder: DesktopEditions
  (WPA/wpaexporter) and OnecoreUAP (legacy xperf.exe/wpr.exe — xperf.exe
  is absent from the DesktopEditions variant, verified live on 26100)."
  [arch]
  (fn [fname]
    (let [lc (str/lower-case fname)]
      (or (= lc (str "wpt" arch " (desktopeditions)-" arch "_en-us.msi"))
          (= lc (str "wpt" arch " (onecoreuap)-" arch "_en-us.msi"))))))

(defn- wpt-package-id [sdk-id]
  ;; main: win11sdk_10.0.26100 -> win11sdk_windowsperformancetoolkit (separate vsman package)
  (let [idx (.indexOf sdk-id "_")]
    (if (pos? idx)
      (str (subs sdk-id 0 (inc idx)) "windowsperformancetoolkit")
      "win11sdk_windowsperformancetoolkit")))

(defn- find-parent-rel
  "Finds filename in the payload tree and returns its parent directory
  relative to install_path (with forward slashes)."
  [install-path payload filename]
  (let [root (.toAbsolutePath (fs/path install-path))
        found (first (filter #(= filename (fs/file-name %))
                             (filter fs/regular-file? (file-seq (fs/file payload)))))]
    (when-not found
      (throw (ex-info (str "Extracted payload does not contain " filename)
                      {:file filename :payload (str payload)})))
    (-> (.relativize root (.toAbsolutePath (fs/parent (.toAbsolutePath (fs/path found)))))
        str
        (str/replace "\\" "/"))))

(defn- install-debuggers-via-layout!
  "The Debuggers MSI is not a vsman payload: it lives in the remote
  payloads of winsdksetup.exe (Burn bootstrapper from the main SDK
  package). Download the bootstrapper, run /layout for the Debuggers
  feature only (no UAC, verified live), extract the MSI via msiexec /a."
  [sdk-pkg arch staging payload]
  (let [setup-item (first (filter #(= "winsdksetup.exe" (fs/file-name (:fileName %)))
                                  (:payloads sdk-pkg)))
        _ (when-not setup-item
            (throw (ex-info "winsdksetup.exe payload not found in SDK package" {})))
        setup-exe (fs/file staging "winsdksetup.exe")
        layout-dir (fs/file staging "layout")]
    (fs/create-dirs staging)
    (zr/download-file! (:url setup-item) setup-exe (:sha256 setup-item))
    (log "Running winsdksetup /layout (OptionId.WindowsDesktopDebuggers)...")
    (let [res @(proc/process [(msi/to-win-abs-path setup-exe)
                              "/layout" (msi/to-win-abs-path layout-dir)
                              "/features" "OptionId.WindowsDesktopDebuggers"
                              "/quiet" "/norestart"]
                             {:out :string :err :string :shutdown nil})]
      (when-not (zero? (:exit res))
        (throw (ex-info (str "winsdksetup /layout failed (exit " (:exit res) ")")
                        {:exit (:exit res) :out (:out res) :err (:err res)}))))
    (let [installers (fs/file layout-dir "Installers")
          pred (debuggers-msi-pred arch)
          msi-file (first (filter #(pred (fs/file-name %)) (fs/list-dir installers)))]
      (when-not msi-file
        (throw (ex-info "Debuggers MSI not found in winsdksetup layout"
                        {:arch arch
                         :available (vec (map fs/file-name (fs/list-dir installers)))})))
      (log "Extracting MSI:" (fs/file-name msi-file))
      ;; layout CABs sit next to the MSI — msiexec /a finds them itself
      (msi/admin-extract-msi! msi-file payload))))

(defn list-versions [{:keys [options]}]
  (let [channel (get options "channel" "2022")
        {:keys [packages]} (vsm/fetch-vsman channel)
        sdks (vsm/list-sdk-packages packages)]
    (->> (keys sdks)
         (sort-by winget/version-sort-key)
         vec)))

(defn install [{:keys [id version arch install_path download_path options]}]
  (let [channel (get options "channel" "2022")
        {:keys [packages]} (vsm/fetch-vsman channel)
        sdks    (vsm/list-sdk-packages packages)
        build   (if (= version "latest")
                  (last (sort-by winget/version-sort-key (keys sdks)))
                  version)
        sdk-id  (or (get sdks build)
                    (throw (ex-info (str "Windows SDK build " build " not found in VS channel " channel)
                                    {:build build :available (sort (keys sdks))})))
        sdk-pkg (or (vsm/find-package packages sdk-id)
                    (throw (ex-info (str "SDK package not found in vsman: " sdk-id) {:sdk-id sdk-id})))
        payload (fs/file install_path "payload")
        staging (fs/file (or download_path install_path) (str "sdk-staging-" id "-" build))
        component (str/lower-case id)]
    (try
      (case component
        "debuggers" (install-debuggers-via-layout! sdk-pkg arch staging payload)
        "wpt"       (let [toolkit-id (wpt-package-id sdk-id)
                          toolkit-pkg (or (vsm/find-package packages toolkit-id)
                                          (vsm/find-package packages "win11sdk_windowsperformancetoolkit")
                                          (throw (ex-info "WPT toolkit package not found in vsman"
                                                          {:toolkit-id toolkit-id})))]
                      (vsm/download-and-extract-msi-payloads! toolkit-pkg (wpt-msi-pred arch) staging payload {:by-filename (vsm/by-filename-index packages)}))
        (throw (ex-info (str "Unknown sdk component: " id " (supported: debuggers, wpt)") {:id id})))
      (finally
        (fs/delete-tree staging)))
    {:installed-version build
     :path-dirs         [(find-parent-rel install_path payload
                                          (case component
                                            "debuggers" "umdh.exe"
                                            "wpt" "xperf.exe"))]
     :meta              {:provider "sdk" :component id :sdk_pkg sdk-id :channel channel}}))
