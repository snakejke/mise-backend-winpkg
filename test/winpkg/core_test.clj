(ns winpkg.core-test
  (:require [babashka.fs :as fs]
            [clojure.test :as t]
            [winpkg.core :as core]))

(defn- with-install-dir [f]
  (let [dir (fs/create-temp-dir)]
    (try
      (let [cl (fs/file dir "payload" "VC" "Tools" "MSVC" "14.44.35207"
                        "bin" "Hostx64" "x64" "cl.exe")]
        (fs/create-dirs (fs/parent cl))
        (spit cl "")
        (f dir))
      (finally
        (fs/delete-tree dir)))))

(defn- expected-error?
  "True only for our own 'Expected binary not found' ex-info: catches exactly
  ExceptionInfo with that message, not any Exception (e.g. InvalidPathException
  from fs/path with '*' in a glob path on Windows)."
  [f]
  (try
    (f)
    false
    (catch Exception e
      (and (instance? clojure.lang.ExceptionInfo e)
           (boolean (re-find #"Expected binary not found" (.getMessage e)))))))

(t/deftest verify-check-exe-plain-test
  (with-install-dir
    (fn [dir]
      (t/is (nil? (core/verify-check-exe! dir {"check_exe" "VC/Tools/MSVC/14.44.35207/bin/Hostx64/x64/cl.exe"})))
      (t/is (expected-error? #(core/verify-check-exe! dir {"check_exe" "nope.exe"})))
      (t/is (nil? (core/verify-check-exe! dir {})) "no check_exe option — no-op"))))

(t/deftest verify-check-exe-glob-test
  (with-install-dir
    (fn [dir]
      (t/is (nil? (core/verify-check-exe! dir {"check_exe" "VC/Tools/MSVC/*/bin/Hostx64/x64/cl.exe"}))
            "glob matches the versioned MSVC dir without hardcoding 14.44.35207")
      (t/is (expected-error? #(core/verify-check-exe! dir {"check_exe" "VC/Tools/MSVC/*/bin/Hostx64/x64/link.exe"}))
            "glob miss still fails verification"))))
