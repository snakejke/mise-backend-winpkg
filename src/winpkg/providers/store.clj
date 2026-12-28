(ns winpkg.providers.store
  (:require [babashka.fs :as fs]
            [babashka.http-client :as http]
            [cheshire.core :as json]
            [clojure.data.xml :as xml]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [winpkg.tls :as tls]
            [winpkg.zip-range :as zr])
  (:import [java.time Instant]
           [java.time.temporal ChronoUnit]))

(def ^:private FE3-URL "https://fe3.delivery.mp.microsoft.com/ClientWebService/client.asmx")
(def ^:private FE3-SECURED-URL (str FE3-URL "/secured"))
(def ^:private DEVICE-ATTRS
  (str "BranchReadinessLevel=CB;CurrentBranch=rs_prerelease;OEMModel=Virtual Machine;"
       "FlightRing=WIS;AttrDataVer=21;SystemManufacturer=Microsoft Corporation;InstallLanguage=en-US;"
       "OSUILocale=en-US;InstallationType=Client;FlightingBranchName=external;"
       "FirmwareVersion=Hyper-V UEFI Release v2.5;SystemProductName=Virtual Machine;OSSkuId=48;"
       "FlightContent=Branch;App=WU;OEMName_Uncleaned=Microsoft Corporation;AppVer=10.0.16184.1001;"
       "OSArchitecture=AMD64;SystemSKU=None;UpdateManagementGroup=2;IsFlightingEnabled=1;"
       "IsDeviceRetailDemo=0;TelemetryLevel=3;OSVersion=10.0.16184.1001;DeviceFamily=Windows.Desktop;"))

(defn- iso-utc [delta-sec]
  (str (.truncatedTo (.plusSeconds (Instant/now) delta-sec) ChronoUnit/SECONDS)))

(defn- tag-name [node]
  (when (map? node)
    (some-> (:tag node) name)))

(defn- find-elements [tree local-name]
  (filter #(= local-name (tag-name %)) (tree-seq map? :content tree)))

(defn- text-of [node]
  (apply str (filter string? (:content node))))

(defn- soap-post [url body-xml]
  (let [resp (http/post url {:headers {"Content-Type" "application/soap+xml; charset=utf-8"}
                             :body    body-xml
                             :client  (tls/client)
                             :throw   false})]
    (when-not (<= 200 (:status resp) 299)
      (throw (ex-info (str "FE3 SOAP HTTP " (:status resp)) {:url url})))
    (xml/parse-str (:body resp))))

(defn- get-wu-category-id [product-id]
  (let [url  (str "https://storeedgefd.dsx.mp.microsoft.com/v9.0/products/"
                  product-id "?market=US&locale=en-us&deviceFamily=Windows.Desktop")
        resp (http/get url {:client (tls/client) :throw false})]
    (when (not= 200 (:status resp))
      (throw (ex-info (str "Store Edge API HTTP " (:status resp)) {:product-id product-id})))
    (let [data (json/parse-string (:body resp) true)
          fulf (get-in data [:Payload :Skus 0 :FulfillmentData])]
      (when-not fulf
        (throw (ex-info "No FulfillmentData (possibly an .exe Store app, not MSIX/APPX)"
                        {:product-id product-id})))
      (str (:WuCategoryId (json/parse-string fulf true))))))

(defn- get-cookie []
  (let [xml-body (format
                  "<Envelope xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\" xmlns:xsd=\"http://www.w3.org/2001/XMLSchema\" xmlns=\"http://www.w3.org/2003/05/soap-envelope\">
                     <Header>
                       <Action d3p1:mustUnderstand=\"1\" xmlns:d3p1=\"http://www.w3.org/2003/05/soap-envelope\" xmlns=\"http://www.w3.org/2005/08/addressing\">http://www.microsoft.com/SoftwareDistribution/Server/ClientWebService/GetCookie</Action>
                       <MessageID xmlns=\"http://www.w3.org/2005/08/addressing\">urn:uuid:b9b43757-2247-4d7b-ae8f-a71ba8a22386</MessageID>
                       <To d3p1:mustUnderstand=\"1\" xmlns:d3p1=\"http://www.w3.org/2003/05/soap-envelope\" xmlns=\"http://www.w3.org/2005/08/addressing\">%s</To>
                       <Security d3p1:mustUnderstand=\"1\" xmlns:d3p1=\"http://www.w3.org/2003/05/soap-envelope\" xmlns=\"http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-secext-1.0.xsd\">
                         <Timestamp xmlns=\"http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-utility-1.0.xsd\">
                           <Created>%s</Created><Expires>%s</Expires>
                         </Timestamp>
                         <WindowsUpdateTicketsToken d4p1:id=\"ClientMSA\" xmlns:d4p1=\"http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-utility-1.0.xsd\" xmlns=\"http://schemas.microsoft.com/msus/2014/10/WindowsUpdateAuthorization\">
                           <TicketType Name=\"MSA\" Version=\"1.0\" Policy=\"MBI_SSL\"><User /></TicketType>
                         </WindowsUpdateTicketsToken>
                       </Security>
                     </Header>
                     <Body>
                       <GetCookie xmlns=\"http://www.microsoft.com/SoftwareDistribution/Server/ClientWebService\">
                         <oldCookie></oldCookie><lastChange>%s</lastChange><currentTime>%s</currentTime><protocolVersion>1.40</protocolVersion>
                       </GetCookie>
                     </Body>
                   </Envelope>"
                  FE3-URL (iso-utc 0) (iso-utc (* 27 86400)) (iso-utc (* -2 365 86400)) (iso-utc 0))
        tree (soap-post FE3-URL xml-body)]
    (some-> (first (find-elements tree "EncryptedData")) text-of)))

(defn parse-sync-updates
  "Pure function parsing a SyncUpdates tree -> list of packages without URLs (easy to test)."
  [tree]
  (let [identities
        (into {}
              (for [uinfo (find-elements tree "UpdateInfo")
                    :let [id      (some-> (first (find-elements uinfo "ID")) text-of)
                          xml-str (some-> (first (find-elements uinfo "Xml")) text-of)]
                    :when (and id xml-str (str/includes? xml-str "SecuredFragment"))
                    :let [frag (xml/parse-str (str "<root>" xml-str "</root>"))
                          uid  (first (find-elements frag "UpdateIdentity"))]
                    :when uid]
                [id {:update-id (get-in uid [:attrs :UpdateID])
                     :revision  (get-in uid [:attrs :RevisionNumber])}]))]
    (for [upd (find-elements tree "Update")
          :let [id      (some-> (first (find-elements upd "ID")) text-of)
                ident   (get identities id)
                xml-str (some-> (first (find-elements upd "Xml")) text-of)]
          :when (and ident xml-str (str/includes? xml-str "<Files>"))
          :let [frag  (xml/parse-str (str "<root>" xml-str "</root>"))
                fnode (first (find-elements frag "File"))]
          :when fnode
          :let [prefix (get-in fnode [:attrs :InstallerSpecificIdentifier] "")
                fname  (get-in fnode [:attrs :FileName] "")
                full   (str prefix "_" fname)
                arch   (second (re-find #"_(x64|x86|arm64|arm|neutral)_" full))
                ver    (second (re-find #"_(\d+\.\d+\.\d+\.\d+)_" full))]]
      {:id        id
       :filename  full
       :version   ver
       :arch      (or arch "unknown")
       :bundle?   (boolean (re-find #"(?i)\.(appxbundle|msixbundle)$" full))
       :update-id (:update-id ident)
       :revision  (:revision ident)})))

(defn- fetch-packages [product-id target-arch resolve-urls?]
  (let [wu-cat     (get-wu-category-id product-id)
        cookie     (get-cookie)
        cached-ids (slurp (io/resource "sync_updates_ids.xml"))
        sync-xml   (format
                    "<s:Envelope xmlns:a=\"http://www.w3.org/2005/08/addressing\" xmlns:s=\"http://www.w3.org/2003/05/soap-envelope\">
                       <s:Header>
                         <a:Action s:mustUnderstand=\"1\">http://www.microsoft.com/SoftwareDistribution/Server/ClientWebService/SyncUpdates</a:Action>
                         <a:MessageID>urn:uuid:175df68c-4b91-41ee-b70b-f2208c65438e</a:MessageID>
                         <a:To s:mustUnderstand=\"1\">%s</a:To>
                         <o:Security s:mustUnderstand=\"1\" xmlns:o=\"http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-secext-1.0.xsd\">
                           <Timestamp xmlns=\"http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-utility-1.0.xsd\">
                             <Created>%s</Created><Expires>%s</Expires>
                           </Timestamp>
                           <wuws:WindowsUpdateTicketsToken wsu:id=\"ClientMSA\" xmlns:wsu=\"http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-utility-1.0.xsd\" xmlns:wuws=\"http://schemas.microsoft.com/msus/2014/10/WindowsUpdateAuthorization\">
                             <TicketType Name=\"MSA\" Version=\"1.0\" Policy=\"MBI_SSL\">Retail</TicketType>
                           </wuws:WindowsUpdateTicketsToken>
                         </o:Security>
                       </s:Header>
                       <s:Body>
                         <SyncUpdates xmlns=\"http://www.microsoft.com/SoftwareDistribution/Server/ClientWebService\">
                           <cookie><Expiration>2045-03-11T02:02:48Z</Expiration><EncryptedData>%s</EncryptedData></cookie>
                           <parameters>
                             <ExpressQuery>false</ExpressQuery>
                             %s
                             <SkipSoftwareSync>false</SkipSoftwareSync>
                             <NeedTwoGroupOutOfScopeUpdates>true</NeedTwoGroupOutOfScopeUpdates>
                             <FilterAppCategoryIds><CategoryIdentifier><Id>%s</Id></CategoryIdentifier></FilterAppCategoryIds>
                             <TreatAppCategoryIdsAsInstalled>true</TreatAppCategoryIdsAsInstalled>
                             <AlsoPerformRegularSync>false</AlsoPerformRegularSync>
                             <ComputerSpec/>
                             <ExtendedUpdateInfoParameters>
                               <XmlUpdateFragmentTypes><XmlUpdateFragmentType>Extended</XmlUpdateFragmentType></XmlUpdateFragmentTypes>
                               <Locales><string>en-US</string><string>en</string></Locales>
                             </ExtendedUpdateInfoParameters>
                             <ClientPreferredLanguages><string>en-US</string></ClientPreferredLanguages>
                             <ProductsParameters>
                               <SyncCurrentVersionOnly>false</SyncCurrentVersionOnly>
                               <DeviceAttributes>%s</DeviceAttributes>
                               <CallerAttributes>Interactive=1;IsSeeker=0;</CallerAttributes>
                               <Products/>
                             </ProductsParameters>
                           </parameters>
                         </SyncUpdates>
                       </s:Body>
                     </s:Envelope>"
                    FE3-URL (iso-utc 0) (iso-utc 300) cookie cached-ids wu-cat DEVICE-ATTRS)
        pkgs (->> (soap-post FE3-URL sync-xml)
                  (parse-sync-updates)
                  (filter #(contains? #{target-arch "neutral"} (:arch %))))]
    (if-not resolve-urls?
      pkgs
      (for [pkg pkgs]
        (let [ext-xml (format
                       "<s:Envelope xmlns:a=\"http://www.w3.org/2005/08/addressing\" xmlns:s=\"http://www.w3.org/2003/05/soap-envelope\">
                          <s:Header>
                            <a:Action s:mustUnderstand=\"1\">http://www.microsoft.com/SoftwareDistribution/Server/ClientWebService/GetExtendedUpdateInfo2</a:Action>
                            <a:MessageID>urn:uuid:2cc99c2e-3b3e-4fb1-9e31-0cd30e6f43a0</a:MessageID>
                            <a:To s:mustUnderstand=\"1\">%s</a:To>
                            <o:Security s:mustUnderstand=\"1\" xmlns:o=\"http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-secext-1.0.xsd\">
                              <Timestamp xmlns=\"http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-utility-1.0.xsd\">
                                <Created>%s</Created><Expires>%s</Expires>
                              </Timestamp>
                              <wuws:WindowsUpdateTicketsToken wsu:id=\"ClientMSA\" xmlns:wsu=\"http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-utility-1.0.xsd\" xmlns:wuws=\"http://schemas.microsoft.com/msus/2014/10/WindowsUpdateAuthorization\">
                                <TicketType Name=\"MSA\" Version=\"1.0\" Policy=\"MBI_SSL\">Retail</TicketType>
                              </wuws:WindowsUpdateTicketsToken>
                            </o:Security>
                          </s:Header>
                          <s:Body>
                            <GetExtendedUpdateInfo2 xmlns=\"http://www.microsoft.com/SoftwareDistribution/Server/ClientWebService\">
                              <updateIDs><UpdateIdentity><UpdateID>%s</UpdateID><RevisionNumber>%s</RevisionNumber></UpdateIdentity></updateIDs>
                              <infoTypes>
                                <XmlUpdateFragmentType>FileUrl</XmlUpdateFragmentType>
                                <XmlUpdateFragmentType>FileDecryption</XmlUpdateFragmentType>
                              </infoTypes>
                              <deviceAttributes>%s</deviceAttributes>
                            </GetExtendedUpdateInfo2>
                          </s:Body>
                        </s:Envelope>"
                       FE3-SECURED-URL (iso-utc 0) (iso-utc 300) (:update-id pkg) (:revision pkg) DEVICE-ATTRS)
              tree (soap-post FE3-SECURED-URL ext-xml)
              url  (some-> (first (find-elements tree "FileLocation"))
                           (find-elements "Url")
                           first
                           text-of)]
          (assoc pkg :url url))))))

(defn list-versions [{:keys [id arch]}]
  (let [pkgs    (fetch-packages id arch false)
        bundles (filter :bundle? pkgs)
        chosen  (if (seq bundles) bundles pkgs)]
    (->> chosen
         (keep :version)
         distinct
         sort
         vec)))

(defn install [{:keys [id version arch install_path download_path options]}]
  (let [pkgs    (filter :url (fetch-packages id arch true))
        chosen  (or (first (filter :bundle? pkgs))
                    (first (filter #(= arch (:arch %)) pkgs)))
        payload (str install_path "/payload")]
    (when-not chosen
      (throw (ex-info (str "No downloadable MSIX/APPX package found in Store for " id) {:id id :arch arch})))
    (when (and (not= version "latest") (:version chosen) (not= version (:version chosen)))
      (throw (ex-info (format "Store currently serves %s, requested %s (Store does not archive old builds; use latest or winget provider)"
                              (:version chosen) version)
                      {:requested version :available (:version chosen)})))
    (if (:bundle? chosen)
      (zr/extract-inner-from-remote-bundle!
       (:url chosen)
       (zr/arch-entry-pred arch)
       (or download_path install_path)
       payload
       {:use-range (not= "false" (get options "range"))})
      (let [pkg-file (str (or download_path install_path) "/" (:filename chosen))]
        (zr/download-file! (:url chosen) pkg-file nil)
        ;; File is on disk: unpack via ZipFile (MSIX breaks ZipInputStream)
        (try
          (zr/unpack-zip-file! pkg-file payload)
          (finally
            ;; Without download_path the file sits inside install_path — clean it up
            (when-not download_path
              (fs/delete-if-exists pkg-file))))))
    {:installed-version (or (:version chosen) version)
     :path-dirs         ["payload"]
     :meta              {:provider "store" :product_id id :filename (:filename chosen)}}))
