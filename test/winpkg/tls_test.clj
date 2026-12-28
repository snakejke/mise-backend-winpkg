(ns winpkg.tls-test
  (:require [clojure.java.io :as io]
            [clojure.test :as t]
            [winpkg.tls :as tls])
  (:import [java.security.cert CertificateFactory]))

(t/deftest tls-context-builds-test
  ;; Building the composite context exercises bundled-cert loading from
  ;; resources/ (ms-update-secure-ca21.pem, ms-root-2011.pem).
  ;; Live handshake against fe3 is covered by the manual smoke test, not here.
  (t/is (some? (tls/ssl-context)))
  (t/is (some? (tls/client))))

(t/deftest bundled-certs-valid-test
  ;; ms-update-secure-ca21.pem expires 2027-06-21 — this test goes red the
  ;; day it lapses, long before relying on it in production traffic.
  ;; Refresh from the AIA URL in the fe3 leaf certificate when it fails.
  (let [cf (CertificateFactory/getInstance "X.509")
        now (java.util.Date.)]
    (doseq [resource ["ms-update-secure-ca21.pem" "ms-root-2011.pem"]]
      (with-open [in (io/input-stream (io/resource resource))]
        (let [cert (.generateCertificate cf in)]
          ;; checkValidity throws CertificateExpiredException/NotYetValidException
          (.checkValidity cert now)
          (t/is (some? cert) (str resource " parses and is valid now")))))))
