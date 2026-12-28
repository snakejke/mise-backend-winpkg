(ns winpkg.winget-test
  (:require [clojure.test :as t]
            [winpkg.providers.winget :as winget]))

(t/deftest pkg-id->manifest-dir-test
  (t/is (= "manifests/m/Microsoft/WinDbg"
           (winget/pkg-id->manifest-dir "Microsoft.WinDbg")))
  (t/is (= "manifests/g/gerardog/gsudo"
           (winget/pkg-id->manifest-dir "gerardog.gsudo"))))

(t/deftest version-sort-key-test
  (t/is (= ["1.9.0" "1.10.0" "1.2612.1001.0"]
           (sort-by winget/version-sort-key
                    ["1.2612.1001.0" "1.10.0" "1.9.0"]))))

(t/deftest select-installer-inheritance-test
  (let [manifest {:InstallerType "msix"
                  :Installers    [{:Architecture "x86" :InstallerUrl "u86"}
                                  {:Architecture "x64" :InstallerUrl "u64"}]}
        inst     (winget/select-installer manifest "x64")]
    (t/is (= "u64" (:InstallerUrl inst)))
    (t/is (= "msix" (:InstallerType inst)) "InstallerType inherited from manifest root"))

  (t/is (= "uneutral"
           (:InstallerUrl (winget/select-installer
                           {:Installers [{:Architecture "neutral"
                                          :InstallerUrl "uneutral"}]}
                           "x64")))
        "neutral fallback when arch missing")

  (t/is (= "zip"
           (:InstallerType (winget/select-installer
                            {:InstallerType "msix"
                             :Installers    [{:Architecture "x64"
                                              :InstallerType "zip"
                                              :InstallerUrl "uzip"}]}
                            "x64")))
        "per-installer fields override manifest defaults"))
