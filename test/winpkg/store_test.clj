(ns winpkg.store-test
  (:require [clojure.data.xml :as xml]
            [clojure.test :as t]
            [clojure.string :as str]
            [winpkg.providers.store :as store]))

(defn- esc
  "Escapes an XML fragment for insertion as <Xml> element text (as in FE3 responses)."
  [s]
  (-> s
      (str/replace "&" "&amp;")
      (str/replace "<" "&lt;")
      (str/replace ">" "&gt;")
      (str/replace "\"" "&quot;")))

(def ^:private secured-frag
  (str "<SecuredFragment>"
       "<UpdateIdentity UpdateID=\"upd-neutral\" RevisionNumber=\"7\"/>"
       "</SecuredFragment>"))

(def ^:private secured-frag-x64
  (str "<SecuredFragment>"
       "<UpdateIdentity UpdateID=\"upd-x64\" RevisionNumber=\"3\"/>"
       "</SecuredFragment>"))

(def ^:private files-frag-neutral
  (str "<Files>"
       "<File InstallerSpecificIdentifier=\"Microsoft.WindowsPerformanceAnalyzer_2026.1104.2051.0_neutral_~_8wekyb3d8bbwe\""
       " FileName=\"c2f06dd1.appxbundle\"/>"
       "</Files>"))

(def ^:private files-frag-x64
  (str "<Files>"
       "<File InstallerSpecificIdentifier=\"Microsoft.WindowsPerformanceAnalyzer_11.10.74.0_x64__8wekyb3d8bbwe\""
       " FileName=\"77b08661.appx\"/>"
       "</Files>"))

(defn- fixture-tree []
  (xml/parse-str
   (str "<SyncUpdates>"
        ;; neutral bundle: UpdateInfo + Update
        "<UpdateInfo><ID>id-neutral</ID><Xml>" (esc secured-frag) "</Xml></UpdateInfo>"
        "<Update><ID>id-neutral</ID><Xml>" (esc files-frag-neutral) "</Xml></Update>"
        ;; x64 package: UpdateInfo + Update
        "<UpdateInfo><ID>id-x64</ID><Xml>" (esc secured-frag-x64) "</Xml></UpdateInfo>"
        "<Update><ID>id-x64</ID><Xml>" (esc files-frag-x64) "</Xml></Update>"
        ;; orphan: Update without UpdateInfo/SecuredFragment — must be skipped
        "<Update><ID>id-orphan</ID><Xml>" (esc files-frag-x64) "</Xml></Update>"
        "</SyncUpdates>")))

(t/deftest parse-sync-updates-test
  (let [pkgs (store/parse-sync-updates (fixture-tree))]
    (t/is (= 2 (count pkgs)) "orphan without SecuredFragment is skipped")
    (let [neutral (first (filter :bundle? pkgs))
          x64     (first (filter #(= "x64" (:arch %)) pkgs))]
      (t/is (some? neutral))
      (t/is (= "2026.1104.2051.0" (:version neutral)))
      (t/is (= "neutral" (:arch neutral)))
      (t/is (= "upd-neutral" (:update-id neutral)))
      (t/is (= "7" (:revision neutral)))
      (t/is (str/includes? (:filename neutral) ".appxbundle"))
      (t/is (some? x64))
      (t/is (= "11.10.74.0" (:version x64)))
      (t/is (= "upd-x64" (:update-id x64)))
      (t/is (false? (:bundle? x64))))))
