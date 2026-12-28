(ns winpkg.zip-range
  (:require [babashka.fs :as fs]
            [babashka.http-client :as http]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [winpkg.tls :as tls])
  (:import [java.io FileOutputStream InputStream]
           [java.nio ByteBuffer ByteOrder]
           [java.security MessageDigest]
           [java.util.zip Inflater InflaterInputStream ZipInputStream]))

(def ^:private SIG-EOCD        0x06054b50)
(def ^:private SIG-ZIP64-LOC   0x07064b50)
(def ^:private SIG-ZIP64-EOCD  0x06064b50)
(def ^:private SIG-CD-HEADER   0x02014b50)
(def ^:private SIG-LOCAL-HDR   0x04034b50)
(def ^:private U32-MAX         0xFFFFFFFF)

(defn- log [& args]
  (binding [*out* *err*]
    (apply println "[winpkg:zip]" args)
    (flush)))

(defn- bb-le ^ByteBuffer [^bytes arr]
  (.order (ByteBuffer/wrap arr) ByteOrder/LITTLE_ENDIAN))

(defn- u16 [^ByteBuffer bb pos] (bit-and 0xFFFF (.getShort bb pos)))
(defn- u32 [^ByteBuffer bb pos] (bit-and 0xFFFFFFFF (long (.getInt bb pos))))
(defn- u64 [^ByteBuffer bb pos] (.getLong bb pos))

(defn- http-range-bytes
  "Fetches bytes [start, end] inclusive. Returns {:bytes byte[] :status int}."
  [url start end]
  (let [resp (http/get url {:headers {"Range" (str "bytes=" start "-" end)}
                            :as      :bytes
                            :client  (tls/client)
                            :throw   false})]
    {:status (:status resp)
     :bytes  (:body resp)}))

(defn parse-content-range-total
  "Total size from a Content-Range header (`bytes 0-0/12345` -> 12345), nil if unparsable."
  [header]
  (some-> (re-find #"\d+-\d+/(\d+)\s*$" (str header)) second Long/parseLong))

(defn- headers-map [resp]
  (into {} (map (fn [[k v]] [(str/lower-case (name k)) v]) (:headers resp))))

(defn- head-info [url]
  (let [resp (http/head url {:client (tls/client) :throw false})
        hdrs (headers-map resp)
        cl   (some-> (get hdrs "content-length") Long/parseLong)
        ar   (get hdrs "accept-ranges" "")]
    (if (and cl (str/includes? (str/lower-case ar) "bytes"))
      {:status        (:status resp)
       :content-length cl
       :accept-ranges true}
      ;; Some CDNs break HEAD or omit headers: fall back to a 1-byte Range
      ;; request and read the total size from Content-Range (on 206).
      ;; :as :stream + immediate body close: a CDN ignoring Range would
      ;; return 200 OK with a gigabyte body that must not be read into memory.
      (let [range-resp (http/get url {:headers {"Range" "bytes=0-0"}
                                      :as      :stream
                                      :client  (tls/client)
                                      :throw   false})]
        (try
          (let [total (parse-content-range-total (get (headers-map range-resp) "content-range"))]
            (if (and (= 206 (:status range-resp)) total (pos? total))
              {:status        (:status range-resp)
               :content-length total
               :accept-ranges true}
              {:status        (:status resp)
               :content-length cl
               :accept-ranges (str/includes? (str/lower-case ar) "bytes")}))
          (finally
            (when-let [body (:body range-resp)]
              (.close ^InputStream body))))))))

(defn- find-eocd-offset [^bytes tail]
  (let [bb (bb-le tail)
        max-start (- (alength tail) 22)]
    (loop [i max-start]
      (cond
        (< i 0) nil
        (= SIG-EOCD (.getInt bb i)) i
        :else (recur (dec i))))))

(defn parse-cd-entries
  "Parses all Central Directory entries from a byte array. Pure function (easy to test)."
  [^bytes cd-bytes]
  (let [bb  (bb-le cd-bytes)
        len (alength cd-bytes)]
    (loop [pos 0
           acc []]
      (if (or (> (+ pos 46) len) (not= SIG-CD-HEADER (.getInt bb pos)))
        acc
        (let [method       (u16 bb (+ pos 10))
              comp-raw     (u32 bb (+ pos 20))
              uncomp-raw   (u32 bb (+ pos 24))
              name-len     (u16 bb (+ pos 28))
              extra-len    (u16 bb (+ pos 30))
              comment-len  (u16 bb (+ pos 32))
              lh-off-raw   (u32 bb (+ pos 42))
              entry-name   (String. cd-bytes (+ pos 46) name-len "UTF-8")
              ;; ZIP64 Extra Field (header id 0x0001) when fields == 0xFFFFFFFF
              extra-start  (+ pos 46 name-len)
              extra-end    (+ extra-start extra-len)
              {:keys [uncomp compressed lh-off]}
              (loop [ep extra-start]
                (if (> (+ ep 4) extra-end)
                  {:uncomp uncomp-raw :compressed comp-raw :lh-off lh-off-raw}
                  (let [hid (u16 bb ep)
                        dsz (u16 bb (+ ep 2))]
                    (if (= 0x0001 hid)
                      (let [p  (atom (+ ep 4))
                            rd (fn [] (let [v (u64 bb @p)] (swap! p + 8) v))
                            u  (if (= U32-MAX uncomp-raw) (rd) uncomp-raw)
                            c  (if (= U32-MAX comp-raw)   (rd) comp-raw)
                            lo (if (= U32-MAX lh-off-raw) (rd) lh-off-raw)]
                        {:uncomp u :compressed c :lh-off lo})
                      (recur (+ ep 4 dsz))))))]
          (recur (+ pos 46 name-len extra-len comment-len)
                 (conj acc {:name                entry-name
                            :method              method
                            :compressed-size     compressed
                            :uncompressed-size   uncomp
                            :local-header-offset lh-off})))))))

(defn remote-list-entries
  "Reads the Central Directory of a remote ZIP/MSIXBUNDLE via Range requests."
  [url]
  (let [{:keys [content-length accept-ranges]} (head-info url)]
    (when-not (and content-length (pos? content-length) accept-ranges)
      (throw (ex-info "Server does not support Range requests" {:url url})))
    (let [tail-len  (min 65557 content-length)
          tail-start (- content-length tail-len)
          {:keys [status] :as tail-resp} (http-range-bytes url tail-start (dec content-length))]
      (when (not= 206 status)
        (throw (ex-info "Expected HTTP 206 for EOCD tail" {:status status})))
      (let [eocd-rel (or (find-eocd-offset (:bytes tail-resp))
                         (throw (ex-info "ZIP EOCD signature not found" {:url url})))
            bb       (bb-le (:bytes tail-resp))
            cd-sz32  (u32 bb (+ eocd-rel 12))
            cd-off32 (u32 bb (+ eocd-rel 16))
            ;; ZIP64 Locator sits 20 bytes before the EOCD
            [cd-offset cd-size]
            (if (and (>= eocd-rel 20) (= SIG-ZIP64-LOC (.getInt bb (- eocd-rel 20))))
              (let [z64-eocd-off (u64 bb (- eocd-rel 12))
                    z64-resp     (http-range-bytes url z64-eocd-off (+ z64-eocd-off 55))
                    z64-bb       (bb-le (:bytes z64-resp))]
                (when (not= SIG-ZIP64-EOCD (.getInt z64-bb 0))
                  (throw (ex-info "Invalid ZIP64 EOCD signature" {})))
                [(u64 z64-bb 48) (u64 z64-bb 40)])
              [cd-off32 cd-sz32])
            cd-resp (http-range-bytes url cd-offset (+ cd-offset cd-size -1))]
        (when (not= 206 (:status cd-resp))
          (throw (ex-info "Expected HTTP 206 for Central Directory" {:status (:status cd-resp)})))
        (parse-cd-entries (:bytes cd-resp))))))

(defn unpack-zip-stream!
  "Safely unpacks a ZipInputStream into dest-dir (Zip Slip protected).
  WARNING: ZipInputStream fails on Microsoft MSIX packages (ZIP64 local header +
  data descriptor: 'invalid entry size (expected 0 but got N)'). For .appx/.msix
  use unpack-zip-file!; this variant is only for plain zip streams."
  [^InputStream in dest-dir]
  (let [dest-root (.toAbsolutePath (fs/path dest-dir))]
    (fs/create-dirs dest-root)
    (with-open [zis (ZipInputStream. in)]
      (loop []
        (when-let [entry (.getNextEntry zis)]
          (let [name-clean (str/replace (.getName entry) "\\" "/")
                target     (.normalize (.resolve dest-root name-clean))]
            (when-not (.startsWith target dest-root)
              (throw (ex-info (str "Zip Slip blocked: " name-clean) {:entry name-clean})))
            (if (.isDirectory entry)
              (fs/create-dirs target)
              (do
                (when-let [p (fs/parent target)] (fs/create-dirs p))
                (with-open [fos (FileOutputStream. (.toFile target))]
                  (io/copy zis fos)))))
          (.closeEntry zis)
          (recur))))))

(defn unpack-zip-file!
  "Safely unpacks a zip/msix/appx FILE via ZipFile (sizes from the Central
  Directory) into dest-dir, Zip Slip protected. The main MSIX path: works
  around the ZipInputStream ZIP64 local header + data descriptor bug."
  [zip-file dest-dir]
  (let [dest-root (.toAbsolutePath (fs/path dest-dir))]
    (fs/create-dirs dest-root)
    (with-open [zf (java.util.zip.ZipFile. (fs/file zip-file))]
      (doseq [^java.util.zip.ZipEntry entry (enumeration-seq (.entries zf))]
        (let [name-clean (str/replace (.getName entry) "\\" "/")
              target     (.normalize (.resolve dest-root name-clean))]
          (when-not (.startsWith target dest-root)
            (throw (ex-info (str "Zip Slip blocked: " name-clean) {:entry name-clean})))
          (if (.isDirectory entry)
            (fs/create-dirs target)
            (do
              (when-let [p (fs/parent target)] (fs/create-dirs p))
              (with-open [in  (.getInputStream zf entry)
                          fos (FileOutputStream. (.toFile target))]
                (io/copy in fos)))))))))

(defn- bytes->hex [^bytes arr]
  (apply str (map #(format "%02x" (bit-and 0xff %)) arr)))

(defn download-file!
  "Full download to disk with streaming SHA-256 computation."
  [url dest-file expected-sha256]
  (when-let [p (fs/parent dest-file)] (fs/create-dirs p))
  (let [resp (http/get url {:as :stream :client (tls/client) :throw false})]
    (when-not (<= 200 (:status resp) 299)
      (throw (ex-info (str "Download failed HTTP " (:status resp)) {:url url})))
    (let [md  (MessageDigest/getInstance "SHA-256")
          buf (byte-array 65536)]
      (with-open [^InputStream is (:body resp)
                  fos (FileOutputStream. (fs/file dest-file))]
        (loop []
          (let [n (.read is buf)]
            (when (pos? n)
              (.update md buf 0 n)
              (.write fos buf 0 n)
              (recur)))))
      (let [actual (bytes->hex (.digest md))]
        (when (and expected-sha256
                   (not= (str/lower-case expected-sha256) actual))
          (fs/delete-if-exists dest-file)
          (throw (ex-info "SHA-256 mismatch"
                          {:expected (str/lower-case expected-sha256) :actual actual})))
        {:file dest-file :sha256 actual}))))

(defn arch-entry-pred
  "Bundle-entry predicate for an architecture: name with an arch token at a
  non-alphanumeric boundary (windbg_win-x64.msix, Microsoft..._x64_11.10.74.appx)
  and a .appx/.msix extension (not the bundle itself)."
  [arch]
  (let [arch-re (re-pattern (str "(?i)(?:^|[^a-z0-9])" arch "(?:[^a-z0-9]|$)"))]
    (fn [entry]
      (let [n (:name entry)]
        (and (boolean (re-find arch-re n))
             (boolean (re-find #"(?i)\.(appx|msix)$" n)))))))

(defn extract-inner-from-remote-bundle!
  "Downloads ONLY the matching entry (inner .msix/.appx) from a remote bundle via HTTP Range
   and unpacks it into payload-dir. Falls back to a full download when Range is unsupported."
  [url pred-fn download-dir payload-dir {:keys [use-range expected-sha256] :or {use-range true}}]
  (let [try-range
        (when (and use-range (nil? expected-sha256))
          (try
            (let [entries (remote-list-entries url)
                  target  (first (filter pred-fn entries))]
              (when-not target
                (throw (ex-info "Matching inner package not found in bundle"
                                {:entries (mapv :name entries)})))
              (log "Range-fetching inner package:" (:name target)
                   (format "(%.1f MB)" (/ (:compressed-size target) 1048576.0)))
              ;; 30-byte Local File Header locates the exact data start
              (let [lh-off  (:local-header-offset target)
                    lh-resp (http-range-bytes url lh-off (+ lh-off 29))
                    lh-bb   (bb-le (:bytes lh-resp))]
                (when (not= SIG-LOCAL-HDR (.getInt lh-bb 0))
                  (throw (ex-info "Invalid Local File Header" {:offset lh-off})))
                (let [data-start (+ lh-off 30 (u16 lh-bb 26) (u16 lh-bb 28))
                      data-end   (+ data-start (:compressed-size target) -1)
                      resp       (http/get url {:headers {"Range" (str "bytes=" data-start "-" data-end)}
                                                :as      :stream
                                                :client  (tls/client)
                                                :throw   false})]
                  (when (not= 206 (:status resp))
                    (throw (ex-info "Expected HTTP 206 for entry stream" {:status (:status resp)})))
                  ;; Download ONLY the entry's compressed bytes to a temp file and unpack
                  ;; via ZipFile: streaming into ZipInputStream dies on MSIX (ZIP64+descriptor).
                  (let [inner-file (fs/file download-dir "inner-package.appx")]
                    (when-let [p (fs/parent inner-file)] (fs/create-dirs p))
                    (try
                      (with-open [^InputStream raw (:body resp)
                                  fos (FileOutputStream. inner-file)]
                        (case (:method target)
                          0 (io/copy raw fos)
                          8 (io/copy (InflaterInputStream. raw (Inflater. true)) fos)
                          (throw (ex-info "Unsupported ZIP compression method"
                                          {:method (:method target)}))))
                      (unpack-zip-file! inner-file payload-dir)
                      (finally
                        (fs/delete-if-exists inner-file))))
                  {:mode :range :inner-name (:name target)})))
            (catch Throwable t
              (log "Range optimization skipped, falling back to full download:" (.getMessage t))
              nil)))]
    (or try-range
        (let [bundle-file (fs/file download-dir "bundle.msixbundle")
              ;; download-dir inside install_path (no download_path given) —
              ;; the temp bundle must not stay in the installed-version dir
              in-install? (let [dl (.normalize (.toAbsolutePath (fs/path download-dir)))
                                pl (.normalize (.toAbsolutePath (fs/path payload-dir)))]
                            (.startsWith pl dl))]
          (try
            (log "Downloading full bundle...")
            (download-file! url bundle-file expected-sha256)
            (with-open [zf (java.util.zip.ZipFile. bundle-file)]
              (let [entries (enumeration-seq (.entries zf))
                    target  (first (filter #(pred-fn {:name (.getName ^java.util.zip.ZipEntry %)}) entries))]
                (when-not target
                  (throw (ex-info "Matching inner package not found in downloaded bundle" {})))
                (log "Unpacking inner package:" (.getName target))
                (let [inner-file (fs/file download-dir "inner-package.appx")]
                  (when-let [p (fs/parent inner-file)] (fs/create-dirs p))
                  (try
                    (with-open [is  (.getInputStream zf target)
                                fos (FileOutputStream. inner-file)]
                      (io/copy is fos))
                    (unpack-zip-file! inner-file payload-dir)
                    (finally
                      (fs/delete-if-exists inner-file))))
                {:mode :full :inner-name (.getName target)}))
            (finally
              (when in-install?
                (fs/delete-if-exists bundle-file))))))))
