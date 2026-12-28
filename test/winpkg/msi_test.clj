(ns winpkg.msi-test
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :as t]
            [winpkg.msi :as msi])
  (:import [java.io FileOutputStream]
           [java.util.zip ZipEntry ZipOutputStream]))

(defn- make-zip [path entries]
  (with-open [zos (ZipOutputStream. (FileOutputStream. (fs/file path)))]
    (doseq [[entry-name content] entries]
      (.putNextEntry zos (ZipEntry. ^String entry-name))
      (.write zos (.getBytes ^String content "UTF-8"))
      (.closeEntry zos))))

(defn- with-temp-dir [f]
  (let [dir (fs/create-temp-dir)]
    (try
      (f dir)
      (finally
        (fs/delete-tree dir)))))

(t/deftest extract-cab-refs-test
  (with-temp-dir
    (fn [dir]
      (let [f (fs/file dir "fake.msi")]
        (spit f (str "junk ABCDEF0123456789ABCDEF0123456789.cab middle "
                     "0123456789abcdef0123456789abcdef.CAB tail "
                     "notacab.zzz ABCDEF0123456789ABCDEF0123456789.cab"))
        (t/is (= ["abcdef0123456789abcdef0123456789.cab"
                  "0123456789abcdef0123456789abcdef.cab"]
                 (msi/extract-cab-refs f)))))))

(t/deftest decode-vsix-path-test
  (t/is (= "DIA SDK/c++/foo+bar.h" (msi/decode-vsix-path "DIA%20SDK/c++/foo%2Bbar.h")))
  (t/is (= "a+b" (msi/decode-vsix-path "a+b")) "literal plus is preserved, not a space")
  (t/is (= "../evil.txt" (msi/decode-vsix-path "%2e%2e/evil.txt"))))

(t/deftest unpack-vsix-test
  (with-temp-dir
    (fn [dir]
      (let [zip  (fs/file dir "pkg.vsix")
            dest (fs/file dir "out")]
        (make-zip zip [["Contents/DIA%20SDK/msdia140.dll" "dll-bytes"]
                       ["Contents/VC/Tools/cl.exe" "exe-bytes"]
                       ["other/skip.txt" "skip-me"]])
        (msi/unpack-vsix! zip dest)
        (t/is (= "dll-bytes" (slurp (fs/file dest "DIA SDK" "msdia140.dll"))))
        (t/is (= "exe-bytes" (slurp (fs/file dest "VC" "Tools" "cl.exe"))))
        (t/is (not (fs/exists? (fs/file dest "other" "skip.txt")))
              "entries outside Contents/ are skipped")))))

(t/deftest unpack-vsix-zip-slip-test
  (with-temp-dir
    (fn [dir]
      (let [zip  (fs/file dir "evil.vsix")
            dest (fs/file dir "out")]
        (make-zip zip [["Contents/%2e%2e/evil.txt" "boom"]])
        (t/is (try
                (msi/unpack-vsix! zip dest)
                false
                (catch Exception _ true))
              "Zip Slip after URL decoding is blocked")
        (t/is (not (fs/exists? (fs/file dir "evil.txt"))))))))

(t/deftest to-win-abs-path-test
  (let [p (msi/to-win-abs-path "relative\\path/msi.clj")]
    (t/is (not (str/includes? p "/")) "all separators are backslashes")
    (t/is (re-find #"^[A-Za-z]:\\" p))))
