(ns winpkg.vs-manifest-test
  (:require [clojure.test :as t]
            [winpkg.vs-manifest :as vsm]))

(def ^:private fixture-by-id
  {"microsoft.visualstudio.component.windows11sdk.26100"
   [{:id           "Microsoft.VisualStudio.Component.Windows11SDK.26100"
     :dependencies {:Win11SDK_26100 {}}}]
   "microsoft.visualstudio.component.windows10sdk.19041"
   [{:id           "Microsoft.VisualStudio.Component.Windows10SDK.19041"
     :dependencies {:Win10SDK_19041 {}}}]
   "microsoft.visualstudio.component.vc.14.44.17.14.x86.x64" [{}]
   "microsoft.visualstudio.component.vc.14.29.16.11.x86.x64" [{}]
   "something.else"                                            [{}]})

(t/deftest list-sdk-packages-test
  (t/is (= {"26100" "win11sdk_26100"
            "19041" "win10sdk_19041"}
           (vsm/list-sdk-packages fixture-by-id))))

(t/deftest list-msvc-versions-test
  (t/is (= {"14.44.17.14" "microsoft.visualstudio.component.vc.14.44.17.14.x86.x64"
            "14.29.16.11" "microsoft.visualstudio.component.vc.14.29.16.11.x86.x64"}
           (vsm/list-msvc-versions fixture-by-id))))

(t/deftest by-filename-index-test
  (let [idx (vsm/by-filename-index
             {"a" [{:payloads [{:fileName "X.cab" :url "u1"}
                               {:fileName "y.msi"}]}]
              "b" [{:payloads [{:fileName "x.cab" :url "u2"}
                               {:fileName "Z.CAB"}]}]})]
    (t/is (= "u1" (:url (get idx "x.cab"))) "first payload wins on duplicate filename")
    (t/is (contains? idx "y.msi"))
    (t/is (contains? idx "z.cab") "keys are lower-cased")
    (t/is (= 3 (count idx)))))

(t/deftest channel-url-test
  (t/is (= "https://aka.ms/vs/17/release/channel" (vsm/channel-url "2022")))
  (t/is (= "https://aka.ms/vs/stable/channel" (vsm/channel-url "latest")))
  (t/is (= "https://aka.ms/vs/18/stable/channel" (vsm/channel-url "2026")))
  (t/is (try
          (vsm/channel-url "bogus")
          false
          (catch Exception _ true))))
