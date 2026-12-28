(ns winpkg.msi
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.io FileOutputStream]
           [java.net URLDecoder]
           [java.nio.charset StandardCharsets]
           [java.util.zip ZipEntry ZipFile]))

(defn- log [& args]
  (binding [*out* *err*]
    (apply println "[winpkg:msi]" args)
    (flush)))

(defn to-win-abs-path
  "Absolute path with backslashes (msiexec /a is picky about / and relative paths)."
  [p]
  (str/replace (str (.normalize (.toAbsolutePath (fs/path p)))) "/" "\\"))

(defn extract-cab-refs
  "Scans raw .msi bytes and returns the external .cab names (32-hex.cab)
  referenced by Windows SDK / VS MSIs."
  [msi-file]
  (let [raw (String. (fs/read-all-bytes msi-file) StandardCharsets/ISO_8859_1)]
    (->> (re-seq #"(?i)[0-9a-f]{32}\.cab" raw)
         (map str/lower-case)
         distinct
         vec)))

(defn admin-extract-msi!
  "Unpacks an .msi into target-dir via msiexec /a (no UAC, no registry writes).
  All needed .cab files must sit next to msi-file."
  [msi-file target-dir]
  (fs/create-dirs target-dir)
  (let [msi-abs    (to-win-abs-path msi-file)
        target-abs (to-win-abs-path target-dir)
        log-file   (fs/file (fs/parent msi-file) (str (fs/file-name msi-file) ".log"))
        res        @(proc/process ["msiexec.exe" "/a" msi-abs
                                   "/qn"
                                   "/l*v" (to-win-abs-path log-file)
                                   (str "TARGETDIR=" target-abs)]
                                  {:out :string :err :string :shutdown nil})]
    (when-not (zero? (:exit res))
      (throw (ex-info (str "msiexec /a failed (exit " (:exit res) ") for " (fs/file-name msi-file))
                      {:exit (:exit res)
                       :msi  msi-abs
                       :log  (str log-file)})))
    ;; msiexec /a copies the .msi itself into TARGETDIR root — remove the copy
    (let [copied-msi (fs/file target-dir (fs/file-name msi-file))]
      (fs/delete-if-exists copied-msi))
    (fs/delete-if-exists log-file)
    target-dir))

(defn decode-vsix-path
  "URL-decodes a VSIX path, preserving literal '+' (e.g. c++)."
  [s]
  (URLDecoder/decode (str/replace s "+" "%2B") "UTF-8"))

(defn unpack-vsix!
  "Unpacks only Contents/* from a .vsix into dest-dir, with URL decoding and Zip Slip protection."
  [vsix-file dest-dir]
  (let [dest-root (.normalize (.toAbsolutePath (fs/path dest-dir)))]
    (fs/create-dirs dest-root)
    (with-open [zf (ZipFile. (fs/file vsix-file))]
      (doseq [^ZipEntry entry (enumeration-seq (.entries zf))
              :let [raw-name (str/replace (.getName entry) "\\" "/")]
              :when (and (not (.isDirectory entry))
                         (str/starts-with? raw-name "Contents/"))]
        (let [rel    (decode-vsix-path (subs raw-name (count "Contents/")))
              target (.normalize (.resolve dest-root rel))]
          (when-not (.startsWith target dest-root)
            (throw (ex-info (str "Zip Slip blocked in VSIX: " rel) {:entry raw-name})))
          (when-let [p (fs/parent target)] (fs/create-dirs p))
          (with-open [in  (.getInputStream zf entry)
                      fos (FileOutputStream. (.toFile target))]
            (io/copy in fos)))))
    (log "Unpacked VSIX:" (fs/file-name vsix-file))))
