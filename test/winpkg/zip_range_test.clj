(ns winpkg.zip-range-test
  (:require [babashka.fs :as fs]
            [clojure.test :as t]
            [winpkg.zip-range :as zr])
  (:import [java.io ByteArrayInputStream ByteArrayOutputStream]
           [java.util.zip CRC32 ZipEntry ZipOutputStream]))

(defn- bytes-of [s]
  (.getBytes ^String s "UTF-8"))

(defn- build-zip
  "entries: seq of [name :stored|:deflated content-bytes]"
  [entries]
  (let [baos (ByteArrayOutputStream.)
        zos  (ZipOutputStream. baos)]
    (doseq [[n method content] entries]
      (let [e (ZipEntry. ^String n)]
        (if (= method :stored)
          (let [crc (CRC32.)]
            (.update crc content)
            (.setMethod e ZipEntry/STORED)
            (.setSize e (alength content))
            (.setCompressedSize e (alength content))
            (.setCrc e (.getValue crc)))
          (.setMethod e ZipEntry/DEFLATED))
        (.putNextEntry zos e)
        (.write zos content)
        (.closeEntry zos)))
    (.close zos)
    (.toByteArray baos)))

(defn- index-of-sig
  "Offset of the first Central Directory header (PK\\x01\\x02) in the bytes."
  [^bytes arr]
  (let [len (alength arr)]
    (loop [i 0]
      (cond
        (>= (+ i 4) len) (throw (ex-info "CD signature not found" {}))
        (and (= 0x50 (bit-and 0xff (aget arr i)))
             (= 0x4B (bit-and 0xff (aget arr (+ i 1))))
             (= 0x01 (bit-and 0xff (aget arr (+ i 2))))
             (= 0x02 (bit-and 0xff (aget arr (+ i 3))))) i
        :else (recur (inc i))))))

(t/deftest parse-cd-entries-test
  (let [zip-bytes (build-zip [["hello.txt" :deflated (bytes-of "hello world")]
                              ["inner/stored.bin" :stored (byte-array (repeat 5000 65))]
                              ["inner/deflated.bin" :deflated (bytes-of (apply str (repeat 3000 "ab")))]])
        cd-start  (index-of-sig zip-bytes)
        entries   (zr/parse-cd-entries (java.util.Arrays/copyOfRange zip-bytes cd-start (alength zip-bytes)))]
    (t/is (= 3 (count entries)))
    (t/is (= ["hello.txt" "inner/stored.bin" "inner/deflated.bin"] (mapv :name entries)))
    (t/is (= 8 (:method (nth entries 0))) "DEFLATED method")
    (t/is (= 0 (:method (nth entries 1))) "STORED method")
    (t/is (= 11 (:uncompressed-size (nth entries 0))))
    (t/is (= 5000 (:uncompressed-size (nth entries 1))))
    (t/is (= 5000 (:compressed-size (nth entries 1))) "STORED: compressed == uncompressed")
    (t/is (= 0 (:local-header-offset (nth entries 0))))
    (t/is (pos? (:local-header-offset (nth entries 1))))
    (t/is (< (:local-header-offset (nth entries 0))
             (:local-header-offset (nth entries 1))
             (:local-header-offset (nth entries 2))))))

(t/deftest unpack-extracts-contents-test
  (let [root (fs/create-temp-dir {:prefix "winpkg-unpack-test"})
        dest (fs/path root "out")]
    (try
      (zr/unpack-zip-stream!
       (ByteArrayInputStream.
        (build-zip [["a.txt" :deflated (bytes-of "AAA")]
                    ["sub/b.txt" :stored (bytes-of "BBB")]]))
       dest)
      (t/is (= "AAA" (slurp (str (fs/path dest "a.txt")))))
      (t/is (= "BBB" (slurp (str (fs/path dest "sub" "b.txt")))))
      (finally
        (fs/delete-tree root)))))

(t/deftest parse-content-range-total-test
  (t/is (= 123456789 (zr/parse-content-range-total "bytes 0-0/123456789")))
  (t/is (= 42 (zr/parse-content-range-total "bytes 0-41/42")))
  (t/is (nil? (zr/parse-content-range-total "bytes */123")))
  (t/is (nil? (zr/parse-content-range-total nil))))

(t/deftest arch-entry-pred-test
  (let [x64   (zr/arch-entry-pred "x64")
        arm64 (zr/arch-entry-pred "arm64")]
    (t/is (x64 {:name "windbg_win-x64.msix"}))
    (t/is (x64 {:name "Microsoft.WindowsPerformanceAnalyzer_x64_11.10.74.appx"}))
    (t/is (arm64 {:name "windbg_win-arm64.msix"}))
    (t/is (not (x64 {:name "windbg_win-arm64.msix"})))
    (t/is (not (x64 {:name "windbg_win-x86.msix"})))
    (t/is (not (x64 {:name "windbg_win-x64.msixbundle"})) "bundle itself is excluded")
    (t/is (not (x64 {:name "x64foo.msix"})) "arch must be a delimited token")))

(t/deftest unpack-zip-file-test
  (let [root     (fs/create-temp-dir {:prefix "winpkg-zipfile-test"})
        zip-file (fs/path root "inner.appx")
        dest     (fs/path root "out")]
    (try
      (fs/write-bytes zip-file (build-zip [["deep/nested.bin" :deflated (bytes-of "nested-content")]
                                           ["top.txt" :stored (bytes-of "top")]]))
      (zr/unpack-zip-file! zip-file dest)
      (t/is (= "nested-content" (slurp (str (fs/path dest "deep" "nested.bin")))))
      (t/is (= "top" (slurp (str (fs/path dest "top.txt")))))
      (finally
        (fs/delete-tree root)))))

(t/deftest unpack-zip-file-blocks-zip-slip-test
  (let [root     (fs/create-temp-dir {:prefix "winpkg-zipfile-slip-test"})
        zip-file (fs/path root "evil.appx")
        dest     (fs/path root "out")]
    (try
      (fs/write-bytes zip-file (build-zip [["../evil.txt" :deflated (bytes-of "evil")]]))
      (let [thrown (try
                     (zr/unpack-zip-file! zip-file dest)
                     nil
                     (catch clojure.lang.ExceptionInfo e e))]
        (t/is (some? thrown) "Zip Slip entry must throw via ZipFile path"))
      (t/is (not (fs/exists? (fs/path root "evil.txt"))))
      (finally
        (fs/delete-tree root)))))

(t/deftest unpack-blocks-zip-slip-test
  (let [root (fs/create-temp-dir {:prefix "winpkg-zipslip-test"})
        dest (fs/path root "out")]
    (try
      (let [thrown (try
                     (zr/unpack-zip-stream!
                      (ByteArrayInputStream.
                       (build-zip [["../evil.txt" :deflated (bytes-of "evil")]]))
                      dest)
                     nil
                     (catch clojure.lang.ExceptionInfo e e))]
        (t/is (some? thrown) "Zip Slip entry must throw")
        (t/is (= "../evil.txt" (:entry (ex-data thrown)))))
      (t/is (not (fs/exists? (fs/path root "evil.txt"))))
      (finally
        (fs/delete-tree root)))))
