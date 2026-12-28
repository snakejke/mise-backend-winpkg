(ns winpkg.providers.msvc
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [winpkg.msi :as msi]
            [winpkg.providers.winget :as winget]
            [winpkg.vs-manifest :as vsm]
            [winpkg.zip-range :as zr]))

(defn- log [& args]
  (binding [*out* *err*]
    (apply println "[winpkg:msvc]" args)
    (flush)))

(defn- sdk-msi-patterns [host-arch target-arch]
  ;; Minimal set for native C/C++ builds (no UWP/WinRT extras)
  ["universal crt headers libraries and sources-x86_en-us.msi"
   "windows sdk desktop headers x86-x86_en-us.msi"
   (str "windows sdk desktop headers " target-arch "-x86_en-us.msi")
   (str "windows sdk desktop libs " target-arch "-x86_en-us.msi")
   "windows sdk for windows store apps headers-x86_en-us.msi"
   ;; carries shared/winapifamily.h without which windows.h does not compile (26100)
   "windows sdk for windows store apps headers onecoreuap-x86_en-us.msi"
   "windows sdk for windows store apps libs-x86_en-us.msi"
   "windows sdk for windows store apps tools-x86_en-us.msi"
   "windows sdk signing tools-x86_en-us.msi"
   ;; Desktop Tools carry bin/<ver>/<host> tools (rc.exe/mt.exe): PATH gets
   ;; the host variant; the target variant is only needed for headers/libs
   "windows sdk desktop tools x86-x86_en-us.msi"
   (str "windows sdk desktop tools " host-arch "-x86_en-us.msi")])

(defn- msvc-vsix-ids [msvc-ver host target]
  ;; Standard minimal portable-msvc VSIX set
  [(format "microsoft.vc.%s.tools.host%s.target%s.base" msvc-ver host target)
   (format "microsoft.vc.%s.tools.host%s.target%s.res.base" msvc-ver host target)
   (format "microsoft.vc.%s.crt.headers.base" msvc-ver)
   (format "microsoft.vc.%s.crt.%s.desktop.base" msvc-ver target)
   (format "microsoft.vc.%s.crt.%s.store.base" msvc-ver target)
   (format "microsoft.vc.%s.crt.source.base" msvc-ver)
   (format "microsoft.vc.%s.asan.headers.base" msvc-ver)
   (format "microsoft.vc.%s.asan.%s.base" msvc-ver target)
   (format "microsoft.vc.%s.pgo.headers.base" msvc-ver)
   (format "microsoft.vc.%s.pgo.%s.base" msvc-ver target)])

(defn list-versions [{:keys [options]}]
  (let [channel (get options "channel" "2022")
        {:keys [packages]} (vsm/fetch-vsman channel)
        msvcs (vsm/list-msvc-versions packages)]
    (->> (keys msvcs)
         (sort-by winget/version-sort-key)
         vec)))

(defn- single-subdir-name [dir]
  (let [dirs (filter fs/directory? (fs/list-dir dir))]
    (when (empty? dirs)
      (throw (ex-info (str "No version subdirectory found in " dir) {:dir (str dir)})))
    (fs/file-name (last (sort-by #(winget/version-sort-key (fs/file-name %)) dirs)))))

(defn install [{:keys [version arch install_path download_path options]}]
  (let [channel (get options "channel" "2022")
        host    arch
        target  (get options "target" arch)
        {:keys [packages]} (vsm/fetch-vsman channel)
        msvcs   (vsm/list-msvc-versions packages)
        sdks    (vsm/list-sdk-packages packages)
        msvc-ver (if (= version "latest")
                   (last (sort-by winget/version-sort-key (keys msvcs)))
                   version)
        _        (when-not (contains? msvcs msvc-ver)
                   (throw (ex-info (str "MSVC version " msvc-ver " not found in VS channel " channel)
                                   {:requested msvc-ver :available (sort (keys msvcs))})))
        sdk-build (or (get options "sdk_version")
                      (last (sort-by winget/version-sort-key (keys sdks))))
        sdk-id    (or (get sdks sdk-build)
                      (throw (ex-info (str "Windows SDK " sdk-build " not found") {:available (keys sdks)})))
        sdk-pkg   (vsm/find-package packages sdk-id)
        payload   (fs/file install_path "payload")
        staging   (fs/file (or download_path install_path) (str "msvc-staging-" msvc-ver))]
    (try
      (fs/create-dirs staging)
      (doseq [pid (msvc-vsix-ids msvc-ver host target)]
        (when-let [pkg (vsm/find-package packages pid)]
          (doseq [p (:payloads pkg)
                  :let [fname (fs/file-name (:fileName p))]
                  :when (str/ends-with? (str/lower-case fname) ".vsix")]
            (let [dest (fs/file staging fname)]
              (log "Downloading VSIX:" fname)
              (zr/download-file! (:url p) dest (:sha256 p))
              (msi/unpack-vsix! dest payload)))))

      ;; DIA SDK (msdia140.dll, used for PDBs by profilers/tools)
      (when-let [pkg (vsm/find-package packages "Microsoft.VisualCpp.DIA.SDK")]
        (doseq [p (:payloads pkg)
                :let [fname (fs/file-name (:fileName p))]
                :when (str/ends-with? (str/lower-case fname) ".vsix")]
          (let [dest (fs/file staging fname)]
            (log "Downloading VSIX:" fname)
            (zr/download-file! (:url p) dest (:sha256 p))
            (msi/unpack-vsix! dest payload))))

      (let [wanted (set (sdk-msi-patterns host target))]
        (vsm/download-and-extract-msi-payloads!
         sdk-pkg
         #(contains? wanted (str/lower-case %))
         (fs/file staging "sdk")
         payload
         {:by-filename (vsm/by-filename-index packages)}))

      ;; vctip.exe is a telemetry/IntelliSense server auto-started by every
      ;; cl/link run; it keeps payload files busy and breaks uninstall and
      ;; force-reinstall. portable-msvc deletes it — so do we.
      (doseq [candidate (fs/glob payload "VC/Tools/MSVC/**/vctip.exe")]
        (log "Removing vctip.exe:" (str candidate))
        (fs/delete-if-exists candidate))

      (let [vc-full  (single-subdir-name (fs/file payload "VC" "Tools" "MSVC"))
            sdk-full (single-subdir-name (fs/file payload "Windows Kits" "10" "Include"))
            vc-rel   (str "payload/VC/Tools/MSVC/" vc-full)
            wk-rel   "payload/Windows Kits/10"
            inc-rel  (str wk-rel "/Include/" sdk-full)
            lib-rel  (str wk-rel "/Lib/" sdk-full)
            bin-rel  (str wk-rel "/bin/" sdk-full "/" host)]
        {:installed-version msvc-ver
         :path-dirs         [(str vc-rel "/bin/Host" host "/" target)
                             bin-rel]
         :env-vars          [{:key "VCToolsInstallDir" :value vc-rel :relative true :trailing_sep true}
                             {:key "WindowsSdkDir"     :value wk-rel :relative true :trailing_sep true}
                             {:key "UniversalCRTSdkDir" :value wk-rel :relative true :trailing_sep true}
                             {:key "WindowsSDKVersion" :value (str sdk-full "\\")}
                             {:key "INCLUDE"
                              :relative_paths [(str vc-rel "/include")
                                               (str inc-rel "/ucrt")
                                               (str inc-rel "/shared")
                                               (str inc-rel "/um")
                                               (str inc-rel "/winrt")
                                               (str inc-rel "/cppwinrt")]}
                             {:key "LIB"
                              :relative_paths [(str vc-rel "/lib/" target)
                                               (str lib-rel "/ucrt/" target)
                                               (str lib-rel "/um/" target)]}]
         :meta              {:provider "msvc" :channel channel :vc_full vc-full :sdk_full sdk-full}})
      (finally
        (fs/delete-tree staging)))))

