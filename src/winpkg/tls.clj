(ns winpkg.tls
  "Composite TLS trust for hosts whose servers send incomplete chains.

  fe3.delivery.mp.microsoft.com presents only its leaf certificate; the
  issuer chain (Microsoft Update Secure Server CA 2.1 -> Microsoft Root
  Certificate Authority 2011) must be fetched from Microsoft's public PKI
  AIA endpoints. Windows/Schannel and curl chase AIA or use the Windows
  certificate store, so PowerShell worked; GraalVM's built-in truststore
  in Babashka does neither, and javax.net.ssl.trustStore system properties
  are ignored by the native image. Hence: a composite X509TrustManager
  that delegates in order to (1) the default managers, (2) the Windows
  certificate store (KeyStore type Windows-ROOT, SunMSCAPI via
  GraalVM — present in Babashka, 66 aliases verified 2026-12-28; absent
  on other platforms, then skipped), and (3) a KeyStore built from the
  bundled public Microsoft CA certificates (resources/*.pem).
  Bundled PEMs are a fallback of last resort: the intermediate
  ms-update-secure-ca21.pem expires 2027-06-21 (ms-root-2011.pem is
  long-lived). Refresh them from the AIA URLs in the fe3 leaf before
  expiry; tls_test asserts they are currently valid.
  Verified 2026-12-28 against fe3 / example.com / storeedgefd."
  (:require [babashka.http-client :as http]
            [clojure.java.io :as io])
  (:import [java.io IOException]
           [java.security KeyStore SecureRandom]
           [javax.net.ssl SSLContext TrustManager TrustManagerFactory X509ExtendedTrustManager X509TrustManager]))

(defn- trust-managers [^KeyStore ks]
  (let [tmf (TrustManagerFactory/getInstance (TrustManagerFactory/getDefaultAlgorithm))]
    (.init tmf ks)
    (vec (.getTrustManagers tmf))))

(defn- x509-manager [managers]
  (first (filter #(instance? X509TrustManager %) managers)))

(defn- windows-root-managers
  "Trust managers from the OS store (Windows-ROOT/SunMSCAPI), or [] when
  the platform/JVM has no such KeyStore type. Never fatal: this is only
  one link of the composite chain."
  []
  (try
    (let [ks (KeyStore/getInstance "Windows-ROOT")]
      (.load ks nil nil)
      (trust-managers ks))
    (catch Throwable _
      [])))

(defn- bundled-keystore []
  (let [ks (KeyStore/getInstance "PKCS12")
        cf (java.security.cert.CertificateFactory/getInstance "X.509")]
    (.load ks nil nil)
    (doseq [[cert-alias resource] [["ms-update-secure-ca-21" "ms-update-secure-ca21.pem"]
                                   ["ms-root-ca-2011" "ms-root-2011.pem"]]]
      (with-open [in (io/input-stream (io/resource resource))]
        (.setCertificateEntry ks cert-alias (.generateCertificate cf in))))
    ks))

;; Throw last-err directly: exceptions from the underlying X509TrustManager
;; already are CertificateExceptions (usually CertPathValidatorException)
;; with a full PKIX stack trace, so the SunJSSE contract holds without
;; constructing a CertificateException from SCI (impossible in bb: the
;; class does not resolve and constructor reflection metadata is empty).
(defn- throw-last-err [^Throwable last-err]
  (if last-err
    (throw last-err)
    (throw (IOException. "No trust manager accepted the server chain"))))

(defn- check-server-2 [managers chain auth-type]
  (loop [[tm & more] (seq managers)
         last-err nil]
    (if-not tm
      (throw-last-err last-err)
      (let [res (try
                  (.checkServerTrusted ^X509TrustManager tm chain auth-type)
                  ::ok
                  (catch Exception e e))]
        (when-not (= ::ok res)
          (recur more res))))))

(defn- check-server-3 [managers chain auth-type socket]
  (loop [[tm & more] (seq managers)
         last-err nil]
    (if-not tm
      (throw-last-err last-err)
      (let [res (try
                  (if (instance? X509ExtendedTrustManager tm)
                    (.checkServerTrusted ^X509ExtendedTrustManager tm chain auth-type socket)
                    (.checkServerTrusted ^X509TrustManager tm chain auth-type))
                  ::ok
                  (catch Exception e e))]
        (when-not (= ::ok res)
          (recur more res))))))

(defn- make-context []
  (let [default-tm (x509-manager (trust-managers nil))
        fallback-tms (vec (filter some?
                                  [(x509-manager (windows-root-managers))
                                   (x509-manager (trust-managers (bundled-keystore)))]))
        all-tms (vec (cons default-tm fallback-tms))
        composite
        (proxy [X509ExtendedTrustManager] []
          (checkClientTrusted
            ([chain auth-type]
             (.checkClientTrusted ^X509TrustManager default-tm chain auth-type))
            ([chain auth-type socket]
             (if (instance? X509ExtendedTrustManager default-tm)
               (.checkClientTrusted ^X509ExtendedTrustManager default-tm chain auth-type socket)
               (.checkClientTrusted ^X509TrustManager default-tm chain auth-type))))
          (checkServerTrusted
            ([chain auth-type]
             (check-server-2 all-tms chain auth-type))
            ([chain auth-type socket]
             (check-server-3 all-tms chain auth-type socket)))
          (getAcceptedIssuers []
            (into-array (Class/forName "java.security.cert.X509Certificate")
                        (mapcat #(.getAcceptedIssuers ^X509TrustManager %) all-tms))))
        ctx (SSLContext/getInstance "TLS")]
    (.init ctx nil (into-array TrustManager [composite]) (SecureRandom.))
    ctx))

(defonce ^:private context-delay
  (delay (make-context)))

(defn ssl-context
  "Composite SSLContext (JVM defaults + bundled Microsoft Update chain), built lazily once."
  []
  @context-delay)

(defonce ^:private client-delay
  (delay (http/client (assoc http/default-client-opts :ssl-context (ssl-context)))))

(defn client
  "http-client with the composite SSLContext. Use as {:client tls/client} per request."
  []
  @client-delay)
