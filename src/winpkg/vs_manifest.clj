(ns winpkg.vs-manifest
  (:require [babashka.fs :as fs]
            [babashka.http-client :as http]
            [clojure.java.io :as io]
            [cheshire.core :as json]
            [clojure.string :as str]
            [winpkg.msi :as msi]
            [winpkg.tls :as tls]
            [winpkg.zip-range :as zr]))

(def ^:private CHANNEL-URLS
  {"latest" "https://aka.ms/vs/stable/channel"
   "2026"   "https://aka.ms/vs/18/stable/channel"
   "2022"   "https://aka.ms/vs/17/release/channel"})

(defn- log [& args]
  (binding [*out* *err*]
    (apply println "[winpkg:vs]" args)
    (flush)))

(defn channel-url [channel]
  (or (get CHANNEL-URLS (str/lower-case (or channel "2022")))
      (if (str/starts-with? (str channel) "https://")
        channel
        (throw (ex-info (str "Unknown VS channel: " channel) {:channel channel})))))

(defn- fetch-json [url]
  (let [resp (http/get url {:client (tls/client) :throw false})]
    (when-not (<= 200 (:status resp) 299)
      (throw (ex-info (str "VS manifest HTTP " (:status resp)) {:url url})))
    (json/parse-string (:body resp) true)))

(defn fetch-vsman
  "Fetches the channel manifest and extracts the full VisualStudio.vsman (indexed by lowercase id)."
  [channel]
  (let [ch-url   (channel-url channel)
        ch       (fetch-json ch-url)
        vs-item  (first (filter #(= "Microsoft.VisualStudio.Manifests.VisualStudio" (:id %))
                                (:channelItems ch)))
        vsman-url (some-> vs-item :payloads first :url)]
    (when-not vsman-url
      (throw (ex-info "VisualStudio manifest payload not found in channel" {:url ch-url})))
    (let [vsman (fetch-json vsman-url)
          ;; Group by lowercase id (one id may have several chip/language variants)
          by-id (reduce (fn [m pkg]
                          (let [k (str/lower-case (:id pkg))]
                            (update m k (fnil conj []) pkg)))
                        {}
                        (:packages vsman))]
      {:channel-url ch-url
       :vsman-url   vsman-url
       :packages    by-id})))

(defn by-filename-index
  "Global payload index by lowercase filename (first wins): CABs in vsman
  do not necessarily live in the same package as the referencing MSI (e.g.
  WPTx64 from win11sdk_windowsperformancetoolkit references a cab from the
  main SDK package). Cab names are content-addressed. Built on demand in
  install paths only — list-versions does not need it."
  [by-id]
  (reduce (fn [m pkgs]
            (reduce (fn [acc pkg]
                      (reduce (fn [acc2 p]
                                (let [k (str/lower-case (fs/file-name (:fileName p)))]
                                  (if (contains? acc2 k) acc2 (assoc acc2 k p))))
                              acc
                              (:payloads pkg)))
                    m
                    pkgs))
          {}
          (vals by-id)))

(defn find-package
  "Finds a package by lowercase id, filtering by language (en-US/neutral) and optional chip."
  [by-id id-str & {:keys [chip]}]
  (let [cands (get by-id (str/lower-case id-str))]
    (or (first (filter (fn [p]
                         (and (or (nil? (:language p))
                                  (= "en-us" (str/lower-case (:language p)))
                                  (= "neutral" (str/lower-case (:language p))))
                              (or (nil? chip)
                                  (nil? (:chip p))
                                  (= (str/lower-case chip) (str/lower-case (:chip p))))))
                       cands))
        (first cands))))

(defn list-sdk-packages
  "Returns {build-str -> package-id} for Windows 10/11 SDKs from vsman."
  [by-id]
  (reduce-kv
   (fn [acc pid pkgs]
     (if-let [[_ build] (re-matches #"microsoft\.visualstudio\.component\.windows1[01]sdk\.(\d+)" pid)]
       (let [dep-id (->> (first pkgs) :dependencies keys (map name)
                         (filter #(re-find #"(?i)^win1[01]sdk_" %))
                         first)]
         (if dep-id
           (assoc acc build (str/lower-case dep-id))
           acc))
       acc))
   {}
   by-id))

(defn list-msvc-versions
  "Returns {msvc-ver -> component-id} for MSVC compilers (x86.x64)."
  [by-id]
  (reduce-kv
   (fn [acc pid _]
     (if-let [[_ ver] (re-matches #"microsoft\.visualstudio\.component\.vc\.(\d+\.\d+\.\d+\.\d+)\.x86\.x64" pid)]
       (assoc acc ver pid)
       acc))
   {}
   by-id))

(defn- merge-tree!
  "Merges tree src into dest with overwrite: merging admin images of several MSIs.
  Prefers fs/move (a rename on the same volume, no byte copying), falls
  back to copying on failure (cross-volume, read-only dest, etc.)."
  [src dest]
  (fs/create-dirs dest)
  ;; materialize the file list before moving: do not mutate the tree while walking it
  (doseq [f (vec (filter fs/regular-file? (file-seq (fs/file src))))]
    (let [rel (.relativize (.toAbsolutePath (fs/path src)) (.toAbsolutePath (fs/path f)))
          target (fs/path dest rel)]
      (when-let [p (fs/parent target)] (fs/create-dirs p))
      (try
        (fs/move f target {:replace-existing true})
        (catch Exception _
          (with-open [in  (io/input-stream f)
                      out (java.io.FileOutputStream. (fs/file target))]
            (io/copy in out))
          (fs/delete f))))))

(defn download-and-extract-msi-payloads!
  "Downloads selected .msi payloads of a VS package, extracts their 32-hex
  .cab references, downloads those CABs (all SHA-256 verified) and unpacks
  via msiexec /a. Option :by-filename is the global vsman payload index
  used to locate CABs outside the package."
  ([pkg msi-pred staging-dir target-dir]
   (download-and-extract-msi-payloads! pkg msi-pred staging-dir target-dir {}))
  ([pkg msi-pred staging-dir target-dir {:keys [by-filename]}]
   (let [payloads  (:payloads pkg)
         by-name   (into {} (map (fn [p]
                                   [(str/lower-case (fs/file-name (:fileName p))) p])
                                 payloads))
         ;; Extraction order is by filename (as in portable-msvc): Universal
         ;; CRT must come BEFORE Windows SDK Desktop Headers, otherwise its
         ;; admin install fails with 1603 over already-created ucrt files.
         msi-items (sort-by (fn [p] (str/lower-case (fs/file-name (:fileName p))))
                            (filter #(msi-pred (fs/file-name (:fileName %))) payloads))]
     (when (empty? msi-items)
       (throw (ex-info "No matching MSI payloads found in VS package"
                       {:package (:id pkg)
                        :available-msis (->> payloads
                                             (map #(fs/file-name (:fileName %)))
                                             (filter #(str/ends-with? (str/lower-case %) ".msi"))
                                             vec)})))
     (fs/create-dirs staging-dir)
     (let [downloaded-msis
           (doall
            (for [item msi-items
                  :let [fname (fs/file-name (:fileName item))
                        dest  (fs/file staging-dir fname)]]
              (do
                (log "Downloading MSI:" fname)
                (zr/download-file! (:url item) dest (:sha256 item))
                dest)))
           needed-cabs (->> downloaded-msis
                            (mapcat msi/extract-cab-refs)
                            distinct)]
       (log "Downloading" (count needed-cabs) "referenced CAB files...")
       (doseq [cab needed-cabs]
         (if-let [citem (or (get by-name cab) (get by-filename cab))]
           (let [dest (fs/file staging-dir (fs/file-name (:fileName citem)))]
             (when-not (fs/exists? dest)
               (zr/download-file! (:url citem) dest (:sha256 citem))))
          ;; Some regex hits in the MSI binary are embedded cabs, not external
          ;; files (verified on WPTx64: msiexec /a works with only the cabs that
          ;; really exist in vsman/layout). Warn and skip; if a cab is truly
          ;; needed, msiexec will fail with a clear error.
           (log "WARNING: referenced CAB not found in vsman, skipping:" cab)))
      ;; Each MSI extracts into its OWN temp dir, then merges: sequential
      ;; admin installs into one folder hit file conflicts (1603: UCRT after
      ;; Desktop Headers, Desktop Tools after UCRT+Headers+Libs — verified
      ;; live on SDK 26100).
       (doseq [[idx mfile] (map-indexed vector downloaded-msis)]
         (let [tmp (fs/file staging-dir (str "extract-" idx))]
           (log "Extracting MSI:" (fs/file-name mfile))
           (msi/admin-extract-msi! mfile tmp)
           (merge-tree! tmp target-dir)
           (fs/delete-tree tmp)))))))

