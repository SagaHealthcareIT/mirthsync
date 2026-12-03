(ns mirthsync.apis-test
  (:require [clojure.data :as cd]
            [clojure.data.zip.xml :as cdzx]
            [clojure.java.io :as io]
            [clojure.string :as cs]
            [clojure.test :as ct]
            [clojure.zip :as cz]
            [mirthsync.apis :as ma]
            [mirthsync.http-client :as mhttp]
            [mirthsync.cli :as cli]
            [mirthsync.interfaces]
            [mirthsync.cross-platform-utils :as cpu]
            [mirthsync.files :as mf]
            [mirthsync.fixture-tools :refer [build-path]]
            [mirthsync.logging :as log]
            [mirthsync.xml :as mx]
            [slingshot.slingshot :refer [throw+]]))

(defn update-id [loc]
  (-> loc
      (cdzx/xml1-> :id)
      cz/next
      (cz/replace "1234b87b-71a7-42dd-b00e-049d28adae64")
      cz/root
      cz/xml-zip))

(def channel-groups-loc (mx/to-zip "<?xml version=\"1.0\" encoding=\"UTF-8\"?>
<set>
  <channelGroup version=\"3.11.0\">
    <id>630d82bd-0727-48d6-bf13-bfa86080d9f5</id>
    <name>/this\\ is /a \\ group/\\with weird\\characters/</name>
    <revision>1</revision>
    <lastModified>
      <time>1640210846851</time>
      <timezone>America/New_York</timezone>
    </lastModified>
    <description/>
    <channels>
      <channel version=\"3.11.0\">
        <id>de5a1a40-3f1e-44e1-b3cb-60d6772234ae</id>
        <revision>0</revision>
      </channel>
    </channels>
  </channelGroup>
  <channelGroup version=\"3.11.0\">
    <id>2b8b91c1-0340-4e44-af3b-333aae9c7262</id>
    <name>This is a group</name>
    <revision>1</revision>
    <lastModified>
      <time>1640210846973</time>
      <timezone>America/New_York</timezone>
    </lastModified>
    <description>This is the group's description</description>
    <channels>
      <channel version=\"3.11.0\">
        <id>2521ed7e-156d-47dd-b701-0705583b99ec</id>
        <revision>0</revision>
      </channel>
      <channel version=\"3.11.0\">
        <id>fab4b87b-71a7-42dd-b00e-049d28adae64</id>
        <revision>0</revision>
      </channel>
    </channels>
  </channelGroup>
</set>"))

(def channel-group-loc (mx/to-zip (slurp (build-path "target" "test-data" "mirth-3-11-baseline" "Channels" "This is a group" "index.xml"))))

(def channel-in-group-loc
  (mx/to-zip (slurp (build-path "target" "test-data" "mirth-3-11-baseline" "Channels" "This is a group" "Http Hello2 3081.xml"))))

(def channel-without-group-loc
  (mx/to-zip (slurp (build-path "target" "test-data" "mirth-3-11-baseline" "Channels" "Default Group" "Http 3080.xml"))))

(def updated-channel-group-loc
  (update-id channel-group-loc))

(def codetemplate-libraries-loc (mirthsync.xml/to-zip "<?xml version=\"1.0\" encoding=\"UTF-8\"?>
<list>
  <codeTemplateLibrary version=\"3.11.0\">
    <id>3e5488e0-2c95-456e-bce3-0178d365d198</id>
    <name>Library 1</name>
    <revision>1</revision>
    <lastModified>
      <time>1640210846608</time>
      <timezone>America/New_York</timezone>
    </lastModified>
    <description/>
    <includeNewChannels>false</includeNewChannels>
    <enabledChannelIds/>
    <disabledChannelIds>
      <string>2521ed7e-156d-47dd-b701-0705583b99ec</string>
      <string>51a75675-33cc-4d87-87c6-2a337dedff67</string>
    </disabledChannelIds>
    <codeTemplates>
      <codeTemplate version=\"3.11.0\">
        <id>66d76711-0274-49e4-b92a-73c4690bcbe7</id>
      </codeTemplate>
      <codeTemplate version=\"3.11.0\">
        <id>62288726-4e95-478f-9fd7-5d2d709e805e</id>
      </codeTemplate>
    </codeTemplates>
  </codeTemplateLibrary>
  <codeTemplateLibrary version=\"3.11.0\">
    <id>506d3ed2-a38e-46f4-a970-1c99f317a78b</id>
    <name>Library 2</name>
    <revision>1</revision>
    <lastModified>
      <time>1640210846666</time>
      <timezone>America/New_York</timezone>
    </lastModified>
    <description/>
    <includeNewChannels>false</includeNewChannels>
    <enabledChannelIds/>
    <disabledChannelIds>
      <string>2521ed7e-156d-47dd-b701-0705583b99ec</string>
      <string>51a75675-33cc-4d87-87c6-2a337dedff67</string>
    </disabledChannelIds>
    <codeTemplates>
      <codeTemplate version=\"3.11.0\">
        <id>b64edb54-5358-4f6c-b8e1-c66f0b517eab</id>
      </codeTemplate>
    </codeTemplates>
  </codeTemplateLibrary>
</list>"))

(def codetemplate-library-loc
  (mx/to-zip (slurp (build-path "target" "test-data" "mirth-3-11-baseline" "CodeTemplates" "Library 2" "index.xml"))))

(def updated-codetemplate-library-loc
  (update-id codetemplate-library-loc))

(def codetemplate-loc
  (mx/to-zip (slurp (build-path "target" "test-data" "mirth-3-11-baseline" "CodeTemplates" "Library 2" "Template 2.xml"))))

;;;; keeping this here for now as an alternate specter based implementation of
;;;; our add/update function in api.clj.
;; (defn add-update-child-specter
;;   [root child]
;;   (let [id-path [:content ALL (fn [t] (= (:tag t) :id)) :content FIRST]
;;         id (select-one id-path child)
;;         [new-root replaced] (replace-in
;;                              [:content
;;                               ALL
;;                               (fn [t] (and (= (:tag t) (:tag child))
;;                                           (= id (select-one id-path t))))]
;;                              (fn [old] [child old])
;;                              root)]
;;     (if (nil? replaced)
;;       (setval [:content AFTER-ELEM] child root)
;;       new-root)))


(ct/deftest test-nested-file-path
  (ct/testing "Nested channel path is valid"
    (ct/is (= (build-path "target" "Channels" "This is a group" "Http Hello2 3081.xml")
              (ma/nested-file-path channel-groups-loc
                                   [:channelGroup :channels :channel]
                                   {:target "target"
                                    :el-loc channel-in-group-loc
                                    :api :channels}))))

  (ct/testing "Default Group channel path is valid"
    (ct/is (= (build-path "target" "Channels" "Default Group" "Http 3080.xml")
              (ma/nested-file-path channel-groups-loc
                                   [:channelGroup :channels :channel]
                                   {:target "target"
                                    :el-loc channel-without-group-loc
                                    :api :channels}))))

  (ct/testing "Nested code template path is valid"
    (ct/is (= (build-path "target" "CodeTemplates" "Library 2" "Template 2.xml")
              (ma/nested-file-path codetemplate-libraries-loc
                                   [:codeTemplateLibrary :codeTemplates :codeTemplate]
                                   {:target "target"
                                    :el-loc codetemplate-loc
                                    :api :code-templates})))))

(ct/deftest test-add-update-child
  (ct/testing "Update results in identical codetemplate library xml"
    (let [[a b] (cd/diff
                 (cz/node codetemplate-libraries-loc)
                 (cz/node (mx/add-update-child codetemplate-libraries-loc codetemplate-library-loc)))]
      (ct/is (= [nil nil] [a b]))))

  (ct/testing "Update results in identical channel group xml"
    (let [[a b] (cd/diff
                 (cz/node channel-groups-loc)
                 (cz/node (mx/add-update-child channel-groups-loc channel-group-loc)))]
      (ct/is (= [nil nil] [a b]))))

  (ct/testing "Add results in addition to right side of diff and nothing on left"
    (let [[a b] (cd/diff
                 (cz/node channel-groups-loc)
                 (cz/node (mx/add-update-child channel-groups-loc updated-channel-group-loc)))]
      (ct/is (= nil a))
      (ct/is (not= nil b)))))

(ct/deftest test-safe-file-paths
  (ct/testing "File names don't traverse paths"
    (ct/are [x y] (= x y)
      "foo.xml" (mf/safe-name "foo.xml")
      "%2Fpath chars in%2F%5C%5C%2F%5C%2F name.ext%2F" (mf/safe-name "/path chars in/\\\\/\\/ name.ext/")
      "!@#$%25^&%2A()_+-=[]{}%7C%7C;%3A'%22,%3C.%3E%2F%3F.xml" (mf/safe-name "!@#$%^&*()_+-=[]{}||;:'\",<.>/?.xml"))))

(ct/deftest test-windows-safe-file-names
  (ct/testing "Characters Windows rejects are percent encoded"
    (ct/are [x y] (= x y)
      "1-Accept message if %22msg['MSH']['MSH.6']%22 equals %2243308%22"
      (mf/safe-name "1-Accept message if \"msg['MSH']['MSH.6']\" equals \"43308\"")

      "MSH (out) %3C-- Message Header (MSH) (in)" (mf/safe-name "MSH (out) <-- Message Header (MSH) (in)")
      "a%3Ab%2Ac%3Fd%7Ce%3Ef" (mf/safe-name "a:b*c?d|e>f")
      "tab%09newline%0A" (mf/safe-name "tab\tnewline\n")
      "trailing%2E%2E" (mf/safe-name "trailing..")
      "trailing space%20" (mf/safe-name "trailing space ")
      "inner. dots .stay" (mf/safe-name "inner. dots .stay")))

  (ct/testing "Percent signs are encoded, so a name never shares a file with its encoded form"
    (ct/are [x y] (= x y)
      "50%25 off" (mf/safe-name "50% off")
      "a%253Ab" (mf/safe-name "a%3Ab")
      "AU%2558" (mf/safe-name "AU%58"))
    (doseq [n ["Set NTE.2.1 to \"TX\"" "a:b*c?d|e>f" "a/b" "trailing.. " "AUX" "nul.backup" "NUL .txt"]]
      (ct/is (not= (mf/safe-name n) (mf/safe-name (mf/safe-name n))) n)))

  (ct/testing "Names with slashes keep the file names earlier versions wrote"
    (ct/are [x y] (= x y)
      "a%2Fb" (mf/safe-name "a/b")
      "a%5Cb" (mf/safe-name "a\\b"))))

(ct/deftest test-windows-reserved-file-names
  (ct/testing "Reserved device names are encoded, with or without an extension, in any case"
    (ct/are [x y] (= x y)
      "CO%4E" (mf/safe-name "CON")
      "PR%4E" (mf/safe-name "PRN")
      "AU%58" (mf/safe-name "AUX")
      "nu%6C" (mf/safe-name "nul")
      "COM%31" (mf/safe-name "COM1")
      "lpt%39" (mf/safe-name "lpt9")
      "COM%30" (mf/safe-name "COM0")
      "COM%B9" (mf/safe-name "COM¹")
      "NU%4C.txt" (mf/safe-name "NUL.txt")
      "Au%78.tar.gz" (mf/safe-name "Aux.tar.gz")))

  (ct/testing "Spaces between a reserved name and its extension still count as reserved"
    (ct/are [x y] (= x y)
      "NU%4C .txt" (mf/safe-name "NUL .txt")
      "au%78  .tar.gz" (mf/safe-name "aux  .tar.gz")
      "COM%31 .log" (mf/safe-name "COM1 .log")
      "CON%20" (mf/safe-name "CON ")))

  (ct/testing "Names that only contain a reserved name are unchanged"
    (ct/are [x] (= x (mf/safe-name x))
      "CONSOLE"
      "AUX Results"
      "AUX Results .txt"
      "COM10"
      "LPT"
      "MyNUL.txt"
      "results.NUL")))

(ct/deftest test-assert-file-name
  (ct/testing "Single names pass through unchanged"
    (ct/is (= "Step %22a%22.js" (mf/assert-file-name "Step %22a%22.js"))))
  (ct/testing "Names that leave the directory are rejected"
    (doseq [bad [".." "." "../x.js" "a/b.js" (str "a" java.io.File/separator "b.js")]]
      (ct/is (thrown? AssertionError (mf/assert-file-name bad)) bad))))

(ct/deftest test-long-file-names
  (let [long-a (str (apply str (repeat 300 "a")) "-one")
        long-b (str (apply str (repeat 300 "a")) "-two")]
    (ct/testing "Names that fit are unchanged"
      (ct/is (= (apply str (repeat 240 "a")) (mf/safe-name (apply str (repeat 240 "a"))))))

    (ct/testing "Long names are shortened to at most 200 UTF-8 bytes and stay distinct"
      (ct/is (>= 200 (count (.getBytes ^String (mf/safe-name long-a) "UTF-8"))))
      (ct/is (re-matches #"a+-[0-9a-f]{8}" (mf/safe-name long-a)))
      (ct/is (not= (mf/safe-name long-a) (mf/safe-name long-b)))
      (ct/is (= (mf/safe-name long-a) (mf/safe-name long-a))))

    (ct/testing "Multi-byte characters are never split"
      (let [shortened (mf/safe-name (apply str (repeat 150 "é")))]
        (ct/is (>= 200 (count (.getBytes ^String shortened "UTF-8"))))
        (ct/is (re-matches #"é+-[0-9a-f]{8}" shortened))))))

(ct/deftest test-correct-apis-for-conf
  (ct/testing "Apis function returns the correct apis depending on app-conf"
    (ct/is (= [:server-configuration]
              (ma/apis {:disk-mode "backup"})))
    (ct/is (= [:configuration-map
               :global-scripts
               :resources
               :code-template-libraries
               :code-templates
               :channel-groups
               :channels
               :alerts]
              (ma/apis {:disk-mode "groups" :include-configuration-map true})))
    (ct/is (= [:global-scripts
               :resources
               :code-template-libraries
               :code-templates
               :channel-groups
               :channels
               :alerts]
              (ma/apis {:disk-mode "groups" :include-configuration-map false})))))

(defn- assert-deployment-xml
  "Compare the complete XML tree, including any unexpected text around IDs."
  [expected actual]
  (ct/is (= (cz/node (mx/to-zip expected))
            (cz/node (mx/to-zip actual)))))

(ct/deftest bulk-deployment-tests
  (ct/testing "Deploy all channels function creates correct XML"
    (let [app-conf {:bulk-deploy-channels (atom ["channel1" "channel2" "channel3"])}
          expected-xml "<set><string>channel1</string><string>channel2</string><string>channel3</string></set>"
          calls (atom [])]
      (with-redefs [mhttp/post-xml (fn [conf path body params multipart?]
                                     (swap! calls conj [conf path body params multipart?])
                                     {:status 200 :body "<map/>"})]
        (ma/deploy-all-channels app-conf))
      (ct/is (= 1 (count @calls)))
      (let [[conf path body params multipart?] (first @calls)]
        (ct/is (= [app-conf "/channels/_deploy" {:returnErrors "true" :debug "false"} false]
                  [conf path params multipart?]))
        (assert-deployment-xml expected-xml body))))

  (ct/testing "Deploy all channels handles empty channel list"
    (let [app-conf {:bulk-deploy-channels (atom [])}
          calls (atom [])]
      (with-redefs [mhttp/post-xml (fn [& args] (swap! calls conj args))]
        (ma/deploy-all-channels app-conf))
      ;; An empty list makes no deploy request
      (ct/is (empty? @calls))))

  (ct/testing "Deploy all channels with nil atom"
    (let [app-conf {:bulk-deploy-channels nil}]
      ;; Should handle nil atom gracefully
      (ct/is (nil? (:bulk-deploy-channels app-conf))))))

(ct/deftest channel-after-push-tests
  (ct/testing "Channel after-push collects IDs for bulk deployment"
    (let [app-conf {:deploy-all true :bulk-deploy-channels (atom [])}
          api :channels
          el-loc (mx/to-zip "<channel><id>test-channel-id</id><name>Test Channel</name></channel>")
          result {:status 200 :body "true"}]
      ;; Mock the find-id function behavior
      (with-redefs [mirthsync.interfaces/find-id (fn [_ _] "test-channel-id")]
        (mirthsync.interfaces/after-push api (assoc app-conf :el-loc el-loc) result)
        (ct/is (= ["test-channel-id"] @(:bulk-deploy-channels app-conf))))))

  (ct/testing "Channel after-push doesn't collect IDs when deploy-all is false"
    (let [app-conf {:deploy false :deploy-all false :bulk-deploy-channels (atom [])}
          api :channels
          el-loc (mx/to-zip "<channel><id>test-channel-id</id><name>Test Channel</name></channel>")
          result {:status 200 :body "true"}]
      ;; Mock the find-id function behavior
      (with-redefs [mirthsync.interfaces/find-id (fn [_ _] "test-channel-id")]
        (mirthsync.interfaces/after-push api (assoc app-conf :el-loc el-loc) result)
        (ct/is (empty? @(:bulk-deploy-channels app-conf))))))

  (ct/testing "Channel after-push handles failed channel push"
    (let [app-conf {:deploy-all true :bulk-deploy-channels (atom [])}
          api :channels
          el-loc (mx/to-zip "<channel><id>test-channel-id</id><name>Test Channel</name></channel>")
          result {:status 400 :body "error"}]
      ;; When push fails, should not collect channel ID and should return false
      (ct/is (= false (mirthsync.interfaces/after-push api (assoc app-conf :el-loc el-loc) result)))
      (ct/is (empty? @(:bulk-deploy-channels app-conf))))))

(def ^:private changed-statuses-xml
  "<list>
     <dashboardStatus>
       <channelId>positive-delta</channelId><name>Positive delta</name>
       <deployedRevisionDelta>2</deployedRevisionDelta><codeTemplatesChanged>false</codeTemplatesChanged>
     </dashboardStatus>
     <dashboardStatus>
       <channelId>unchanged</channelId><name>Unchanged</name>
       <deployedRevisionDelta>0</deployedRevisionDelta><codeTemplatesChanged>false</codeTemplatesChanged>
     </dashboardStatus>
     <dashboardStatus>
       <channelId>templates-only</channelId><name>Templates only</name>
       <deployedRevisionDelta>0</deployedRevisionDelta><codeTemplatesChanged>true</codeTemplatesChanged>
     </dashboardStatus>
     <dashboardStatus>
       <channelId>negative-delta</channelId><name>Negative delta</name>
       <deployedRevisionDelta>-1</deployedRevisionDelta><codeTemplatesChanged>false</codeTemplatesChanged>
     </dashboardStatus>
     <dashboardStatus>
       <channelId>both-changed</channelId><name>Both changed</name>
       <deployedRevisionDelta>1</deployedRevisionDelta><codeTemplatesChanged>true</codeTemplatesChanged>
     </dashboardStatus>
   </list>")

(defn- assert-deploy-changed-request
  "Run the real deployment function with HTTP stubs and inspect its requests."
  [app-conf statuses-xml expected-xml]
  (let [calls (atom [])]
    (with-redefs [mhttp/get-xml (fn [conf path]
                                (swap! calls conj [:get conf path])
                                statuses-xml)
                  mhttp/post-xml (fn [conf path body params multipart?]
                                  (swap! calls conj [:post conf path body params multipart?])
                                  {:status 200 :body "<map/>"})]
      (ma/deploy-changed-channels app-conf))
    (ct/is (= [:get app-conf "/channels/statuses"] (first @calls)))
    (ct/is (= (if expected-xml 2 1) (count @calls)))
    (when expected-xml
      (let [[method conf path body params multipart?] (second @calls)]
        (ct/is (= [:post app-conf "/channels/_deploy" {:returnErrors "true" :debug "false"} false]
                  [method conf path params multipart?]))
        (assert-deployment-xml expected-xml body)))))

(ct/deftest deploy-changed-channels-tests
  (doseq [[templates-pushed expected-xml]
          [[true "<set><string>positive-delta</string><string>templates-only</string><string>negative-delta</string><string>both-changed</string></set>"]
           [false "<set><string>positive-delta</string><string>negative-delta</string><string>both-changed</string></set>"]
           [nil "<set><string>positive-delta</string><string>negative-delta</string><string>both-changed</string></set>"]]]
    (ct/testing (str "Revision changes always deploy; template changes require templates pushed: " templates-pushed)
      (assert-deploy-changed-request {:code-templates-pushed templates-pushed}
                                     changed-statuses-xml expected-xml)))

  (doseq [templates-pushed [true false]
          statuses-xml ["<list/>"
                        "<list><dashboardStatus><channelId>unchanged</channelId><deployedRevisionDelta>0</deployedRevisionDelta><codeTemplatesChanged>false</codeTemplatesChanged></dashboardStatus></list>"]]
    (ct/testing "No pending changes means no deploy request"
      (assert-deploy-changed-request {:code-templates-pushed templates-pushed} statuses-xml nil)))

  (doseq [delta-element ["" "<deployedRevisionDelta/>"
                         "<deployedRevisionDelta>invalid</deployedRevisionDelta>"
                         "<deployedRevisionDelta>2147483648</deployedRevisionDelta>"]
          templates-pushed [true false]]
    (ct/testing (str "Missing or invalid deltas still allow template-only changes: " delta-element)
      (assert-deploy-changed-request
       {:code-templates-pushed templates-pushed}
       (str "<list><dashboardStatus><channelId>templates-only</channelId>"
            delta-element
            "<codeTemplatesChanged>true</codeTemplatesChanged></dashboardStatus></list>")
       (when templates-pushed "<set><string>templates-only</string></set>")))))

(ct/deftest deploy-new-channels-tests
  (ct/testing "Changed and undeployed IDs are combined once in discovery order"
    (let [pushed-ids (atom ["unchanged" "new-channel" "positive-delta" "new-channel"])]
      (assert-deploy-changed-request
       {:code-templates-pushed false :pushed-channel-ids pushed-ids}
       changed-statuses-xml
       "<set><string>positive-delta</string><string>negative-delta</string><string>both-changed</string><string>new-channel</string></set>")
      (ct/is (= ["unchanged" "new-channel" "positive-delta" "new-channel"] @pushed-ids))))

  (ct/testing "Every pushed channel is new when the dashboard is empty"
    (assert-deploy-changed-request
     {:pushed-channel-ids (atom ["new-channel" "another-new-channel" "new-channel"])}
     "<list/>"
     "<set><string>new-channel</string><string>another-new-channel</string></set>"))

  (ct/testing "Already deployed and unchanged channels are not redeployed by deploy-new"
    (assert-deploy-changed-request
     {:pushed-channel-ids (atom ["unchanged"])}
     "<list><dashboardStatus><channelId>unchanged</channelId><deployedRevisionDelta>0</deployedRevisionDelta></dashboardStatus></list>"
     nil))

  (ct/testing "Empty tracking does not request deployment"
    (assert-deploy-changed-request {:pushed-channel-ids (atom [])} "<list/>" nil))

  (ct/testing "Repeated dashboard entries are deployed only once"
    (assert-deploy-changed-request
     {}
     "<list><dashboardStatus><channelId>changed</channelId><deployedRevisionDelta>1</deployedRevisionDelta></dashboardStatus><dashboardStatus><channelId>changed</channelId><deployedRevisionDelta>2</deployedRevisionDelta></dashboardStatus></list>"
     "<set><string>changed</string></set>")))

(ct/deftest deploy-changed-failure-tests
  (doseq [failure-stage [:get :post]]
    (ct/testing (str "HTTP failure at " failure-stage " returns false without retrying")
      (let [calls (atom [])
            app-conf {:pushed-channel-ids (atom ["new-channel"])}]
        (with-redefs [mhttp/get-xml (fn [_ _]
                                    (swap! calls conj :get)
                                    (if (= :get failure-stage)
                                      (throw+ {:status 500 :body "Status lookup failed"})
                                      "<list/>"))
                      mhttp/post-xml (fn [& _]
                                      (swap! calls conj :post)
                                      (throw+ {:status 500 :body "Deployment failed"}))]
          (ct/is (false? (ma/deploy-changed-channels app-conf))))
        (ct/is (= (if (= :get failure-stage) [:get] [:get :post]) @calls))
        (ct/is (= ["new-channel"] @(:pushed-channel-ids app-conf))))))

  (ct/testing "Malformed dashboard XML does not deploy pushed IDs as new channels"
    (let [calls (atom [])]
      (with-redefs [mhttp/get-xml (fn [_ _] "<list>")
                    mhttp/post-xml (fn [& args] (swap! calls conj args))]
        (ct/is (false? (ma/deploy-changed-channels {:pushed-channel-ids (atom ["new-channel"])}))))
      (ct/is (empty? @calls)))))

(ct/deftest deploy-changed-refresh-tests
  (ct/testing "Each invocation rechecks dashboard state before deciding to deploy"
    (let [calls (atom [])
          deployed? (atom false)
          app-conf {:pushed-channel-ids (atom ["new-channel"])}]
      (with-redefs [mhttp/get-xml (fn [_ _]
                                  (swap! calls conj :get)
                                  (if @deployed?
                                    "<list><dashboardStatus><channelId>new-channel</channelId><deployedRevisionDelta>0</deployedRevisionDelta></dashboardStatus></list>"
                                    "<list/>"))
                    mhttp/post-xml (fn [_ _ body _ _]
                                    (swap! calls conj :post)
                                    (assert-deployment-xml "<set><string>new-channel</string></set>" body)
                                    (reset! deployed? true)
                                    {:status 200 :body "<map/>"})]
        (ma/deploy-changed-channels app-conf)
        (ma/deploy-changed-channels app-conf))
      (ct/is (= [:get :post :get] @calls)))))

(ct/deftest deploy-new-tracking-tests
  (ct/testing "Only successful saves are tracked, including repeated saves"
    (let [pushed-ids (atom [])
          el-loc (mx/to-zip "<channel><id>new-channel</id><name>New Channel</name></channel>")
          app-conf {:pushed-channel-ids pushed-ids :el-loc el-loc}]
      (doseq [result [{:status 200 :body "true"}
                      {:status 200 :body "<boolean>true</boolean>"}
                      {:status 200 :body "{\"boolean\":true}"}]]
        (ct/is (true? (mirthsync.interfaces/after-push :channels app-conf result))))
      (ct/is (= ["new-channel" "new-channel" "new-channel"] @pushed-ids))
      (doseq [result [{:status 200 :body "false"} {:status 400 :body "error"}]]
        (ct/is (false? (mirthsync.interfaces/after-push :channels app-conf result))))
      (ct/is (= ["new-channel" "new-channel" "new-channel"] @pushed-ids))))

  (ct/testing "Saving a channel without tracking still succeeds"
    (let [app-conf {:el-loc (mx/to-zip "<channel><id>new-channel</id></channel>")}]
      (ct/is (true? (mirthsync.interfaces/after-push :channels app-conf {:status 200 :body "true"})))
      (ct/is (nil? (:pushed-channel-ids app-conf)))))

  (ct/testing "Bulk deployment and new-channel tracking both receive successful saves"
    (let [app-conf {:deploy-all true
                    :bulk-deploy-channels (atom [])
                    :pushed-channel-ids (atom [])
                    :el-loc (mx/to-zip "<channel><id>new-channel</id></channel>")}]
      (ct/is (true? (mirthsync.interfaces/after-push :channels app-conf {:status 200 :body "true"})))
      (ct/is (= ["new-channel"] @(:bulk-deploy-channels app-conf)))
      (ct/is (= ["new-channel"] @(:pushed-channel-ids app-conf))))))

(ct/deftest forward-slash-restrict-to-path-pull-writes-file
  ;; A restrict-to-path supplied with forward slashes must still match the
  ;; OS-native file paths that serialize-node compares against via
  ;; String/startsWith. config normalizes the separators; this drives the real
  ;; serialize-node filter+write path end-to-end (no server) and asserts the
  ;; file is written even when the path is given with forward slashes.
  (let [target (build-path "target" "restrict-to-path-sep-test")
        fpath (build-path target "Channels" "GroupA" "ChannelA.xml")
        el-loc (mx/to-zip "<channel><id>id-1</id><name>ChannelA</name></channel>")
        ;; restrict-to-path given with forward slashes
        restrict-to-path (:restrict-to-path
                          (cli/config ["-s" "https://localhost:8443/api"
                                       "-u" "admin" "-p" "password"
                                       "-t" target
                                       "-r" "Channels/GroupA/ChannelA" "pull"]))
        app-conf {:api :channels
                  :el-loc el-loc
                  :target target
                  :restrict-to-path restrict-to-path
                  :disk-mode "code"}]
    (when (.exists (io/file target)) (cpu/delete-recursive target :allowed-dir "target"))
    (with-redefs [mirthsync.interfaces/should-skip? (fn [_ _ _] false)
                  mirthsync.interfaces/file-path (fn [_ _] fpath)
                  mirthsync.interfaces/deconstruct-node (fn [_ _ _] [[fpath "<channel><id>id-1</id></channel>"]])]
      (mx/serialize-node app-conf)
      (ct/testing "Forward-slash restrict-to-path writes the channel file"
        (ct/is (.exists (io/file fpath)))))
    (when (.exists (io/file target)) (cpu/delete-recursive target :allowed-dir "target"))))

(def ^:private regroup-groups-xml
  "<list>
     <channelGroup version=\"4.5.2\">
       <id>lab-id</id><name>Lab</name><revision>3</revision>
       <channels>
         <channel version=\"4.5.2\"><id>in-lab</id><revision>0</revision></channel>
       </channels>
     </channelGroup>
     <channelGroup version=\"4.5.2\">
       <id>weird-id</id><name>a/b: c</name><revision>1</revision>
       <channels/>
     </channelGroup>
     <channelGroup version=\"4.5.2\">
       <id>bare-id</id><name>Bare</name><revision>1</revision>
     </channelGroup>
   </list>")

(defn- parse-groups [xml]
  (filter #(= :channelGroup (:tag %)) (cz/children (mx/to-zip xml))))

(defn- regroup-groups [] (parse-groups regroup-groups-xml))

(def ^:private pulled-groups
  "The local index.xml files as a pull of regroup-groups-xml writes them."
  {"lab-id" {:revision "3" :channel-ids #{"in-lab"}}
   "weird-id" {:revision "1" :channel-ids #{}}
   "bare-id" {:revision "1" :channel-ids #{}}})

(defn- members
  "Group name -> IDs of the channels it holds."
  [groups]
  (into {} (map (fn [group]
                  (let [loc (cz/xml-zip group)]
                    [(cdzx/xml1-> loc :name cdzx/text)
                     (vec (cdzx/xml-> loc :channels :channel :id cdzx/text))])))
        groups))

(defn- regroup
  ([channel-folders] (regroup channel-folders {}))
  ([channel-folders {:keys [groups local force?]
                     :or {groups (regroup-groups) local pulled-groups}}]
   (#'ma/regroup-channels groups local channel-folders force?)))

(ct/deftest regroup-channels-follows-folders
  (ct/testing "A channel already in its folder's group changes nothing"
    (let [{:keys [groups moves skipped]} (regroup {"in-lab" {:name "In Lab" :folder "Lab"}})]
      (ct/is (empty? moves))
      (ct/is (empty? skipped))
      (ct/is (= {"Lab" ["in-lab"] "a/b: c" [] "Bare" []} (members groups)))))

  (ct/testing "A new channel is added to its folder's group, with the group's version"
    (let [{:keys [groups moves]} (regroup {"new" {:name "New" :folder "Lab"}})]
      (ct/is (= [{:id "new" :name "New" :folder "Lab" :from "Default Group" :to "Lab"}]
                (map #(select-keys % [:id :name :folder :from :to]) moves)))
      (ct/is (= ["in-lab" "new"] (get (members groups) "Lab")))
      (ct/is (= "4.5.2" (-> (cz/xml-zip (first groups))
                            (cdzx/xml1-> :channels :channel :id (cdzx/text= "new"))
                            cz/up cz/node :attrs :version)))))

  (ct/testing "A channel moved to another group folder leaves its old group"
    (let [folder (mf/safe-name "a/b: c")
          {:keys [groups moves changed-group-ids]} (regroup {"in-lab" {:name "In Lab" :folder folder}})]
      (ct/is (= #{"lab-id" "weird-id"} changed-group-ids))
      (ct/is (= [["Lab" "a/b: c"]] (map (juxt :from :to) moves)))
      (ct/is (= {"Lab" [] "a/b: c" ["in-lab"] "Bare" []} (members groups)))))

  (ct/testing "A channel in the Default Group folder leaves every group"
    (let [{:keys [groups moves]} (regroup {"in-lab" {:name "In Lab" :folder "Default Group"}})]
      (ct/is (= [["Lab" "Default Group"]] (map (juxt :from :to) moves)))
      (ct/is (= [] (get (members groups) "Lab")))))

  (ct/testing "A group without a <channels> element gets one"
    (let [{:keys [groups]} (regroup {"new" {:name "New" :folder "Bare"}})]
      (ct/is (= ["new"] (get (members groups) "Bare")))))

  (ct/testing "A folder that names no group leaves the channel as it is"
    (let [{:keys [groups moves skipped]} (regroup {"in-lab" {:name "In Lab" :folder "Nowhere"}})]
      (ct/is (empty? moves))
      (ct/is (= [[:unknown "In Lab" "Nowhere"]] (map (juxt :reason :name :folder) skipped)))
      (ct/is (= ["in-lab"] (get (members groups) "Lab"))))))

(def ^:private moved-on-server
  "Groups after someone put in-lab, which the pull left in the Default
  Group, in Lab: Lab's revision went from 2 to 3."
  {"lab-id" {:revision "2" :channel-ids #{}}
   "weird-id" {:revision "1" :channel-ids #{}}
   "bare-id" {:revision "1" :channel-ids #{}}})

(ct/deftest regroup-channels-respects-server-changes
  (ct/testing "Without -f, a channel moved on the server since the pull stays where it is"
    (let [{:keys [groups moves skipped]} (regroup {"in-lab" {:name "In Lab" :folder "Default Group"}}
                                                  {:local moved-on-server})]
      (ct/is (empty? moves))
      (ct/is (= [[:changed-on-server "Lab" "Default Group"]]
                (map (juxt :reason :from :to) skipped)))
      (ct/is (= ["in-lab"] (get (members groups) "Lab")))))

  (ct/testing "With -f it is moved anyway"
    (let [{:keys [groups moves skipped]} (regroup {"in-lab" {:name "In Lab" :folder "Default Group"}}
                                                  {:local moved-on-server :force? true})]
      (ct/is (= [["Lab" "Default Group"]] (map (juxt :from :to) moves)))
      (ct/is (empty? skipped))
      (ct/is (= [] (get (members groups) "Lab")))))

  (ct/testing "A group that only the server has counts as changed"
    (let [{:keys [skipped]} (regroup {"in-lab" {:name "In Lab" :folder "Default Group"}}
                                     {:local (dissoc pulled-groups "lab-id")})]
      (ct/is (= [:changed-on-server] (map :reason skipped)))))

  (ct/testing "A change to the local index.xml alone is not a server change"
    ;; The user listed `new` in Lab's index.xml without pushing it; Lab is
    ;; unchanged on the server.
    (let [local (assoc-in pulled-groups ["lab-id" :channel-ids] #{"in-lab" "new"})
          {:keys [moves skipped]} (regroup {"new" {:name "New" :folder "Lab"}} {:local local})]
      (ct/is (= [["Default Group" "Lab" nil]] (map (juxt :from :to :put-back?) moves)))
      (ct/is (empty? skipped))))

  (ct/testing "A channel the server has in no group goes where its folder and index.xml agree"
    ;; As when it is promoted with -r to a server whose groups have other
    ;; revisions than the server the files were pulled from.
    (let [local (-> pulled-groups
                    (assoc-in ["lab-id" :revision] "2")
                    (assoc-in ["lab-id" :channel-ids] #{"in-lab" "new"}))
          {:keys [moves skipped]} (regroup {"new" {:name "New" :folder "Lab"}} {:local local})]
      (ct/is (= [["Default Group" "Lab" true]] (map (juxt :from :to :put-back?) moves)))
      (ct/is (empty? skipped))))

  (ct/testing "The local index.xml files are not read when no check needs them"
    (let [unreadable (delay (throw (Exception. "local index.xml read")))]
      (ct/is (= [["Lab" "Default Group"]]
                (map (juxt :from :to)
                     (:moves (regroup {"in-lab" {:name "In Lab" :folder "Default Group"}}
                                      {:local unreadable :force? true})))))
      (ct/is (empty? (:moves (regroup {"in-lab" {:name "In Lab" :folder "Lab"}}
                                      {:local unreadable}))))))

  (ct/testing "A channel moved by an earlier push without a pull since is already in place"
    (let [local (assoc-in pulled-groups ["lab-id" :revision] "2")
          {:keys [moves skipped]} (regroup {"in-lab" {:name "In Lab" :folder "Lab"}} {:local local})]
      (ct/is (empty? moves))
      (ct/is (empty? skipped)))))

(ct/deftest regroup-channels-skips-ambiguous-folders
  (ct/testing "Two groups whose names give the same folder leave the channel as it is"
    (let [groups (parse-groups
                  "<list>
                     <channelGroup><id>a</id><name>Lab</name><revision>1</revision>
                       <channels><channel><id>c</id><revision>0</revision></channel></channels>
                     </channelGroup>
                     <channelGroup><id>b</id><name>Lab</name><revision>1</revision><channels/></channelGroup>
                   </list>")
          {:keys [moves skipped]} (regroup {"c" {:name "C" :folder "Lab"} "n" {:name "N" :folder "Lab"}}
                                           {:groups groups :local {}})]
      (ct/is (empty? moves))
      (ct/is (= [[:ambiguous ["'Lab'" "'Lab'"]] [:ambiguous ["'Lab'" "'Lab'"]]]
                (map (juxt :reason :candidates) skipped)))))

  (ct/testing "A group named Default Group does not take the channels that are in no group"
    (let [groups (parse-groups
                  "<list>
                     <channelGroup><id>d</id><name>Default Group</name><revision>1</revision>
                       <channels><channel><id>grouped</id><revision>0</revision></channel></channels>
                     </channelGroup>
                   </list>")
          {:keys [groups moves skipped]} (regroup {"grouped" {:name "Grouped" :folder "Default Group"}
                                                   "ungrouped" {:name "Ungrouped" :folder "Default Group"}}
                                                  {:groups groups :local {}})]
      (ct/is (empty? moves))
      (ct/is (= [[:ambiguous ["no group" "'Default Group'"]] [:ambiguous ["no group" "'Default Group'"]]]
                (map (juxt :reason :candidates) skipped)))
      (ct/is (= {"Default Group" ["grouped"]} (members groups))))))

(ct/deftest channel-group-folder-keeps-symlinked-folder-names
  (let [base (.getCanonicalFile (io/file (build-path "target" "channel-group-folder-test")))
        target (io/file base "repo")
        shared (io/file base "shared" "lab")
        channel-file (io/file target "Channels" "Lab" "C.xml")
        folder-of (fn [^java.io.File file]
                    (#'ma/channel-group-folder
                     {:target (.getPath target)
                      :el-loc (vary-meta (mx/to-zip "<channel><id>c</id></channel>")
                                         assoc :mirthsync.actions/source-file file)}))]
    (when (.exists base) (cpu/delete-recursive (.getPath base) :allowed-dir "target"))
    (try
      (.mkdirs shared)
      (.mkdirs (io/file target "Channels"))
      (spit (io/file shared "C.xml") "<channel/>")
      (java.nio.file.Files/createSymbolicLink (.toPath (io/file target "Channels" "Lab"))
                                              (.toPath shared)
                                              (make-array java.nio.file.attribute.FileAttribute 0))
      (ct/testing "A channel in a symlinked group folder gets the link's name"
        (ct/is (= "Lab" (folder-of channel-file))))
      (ct/testing "A channel directly under Channels has no group folder"
        (ct/is (nil? (folder-of (io/file target "Channels" "C.xml")))))
      (ct/testing "A channel read from no file has no group folder"
        (ct/is (nil? (#'ma/channel-group-folder {:target (.getPath target)
                                                 :el-loc (mx/to-zip "<channel/>")}))))
      (catch UnsupportedOperationException _
        (println "Skipping the symlink test: this file system has no symbolic links"))
      (catch java.nio.file.FileSystemException _
        (println "Skipping the symlink test: symbolic links cannot be created here"))
      (finally
        (cpu/delete-recursive (.getPath base) :allowed-dir "target")))))

(defn- sync-groups
  "Runs sync-channel-groups with the groups on a stubbed server and the
  given local index.xml files. Returns the resulting app-conf, the POSTs it
  made, the files under the target afterwards (relative path -> content)
  and what it logged."
  ([channel-folders post-response] (sync-groups channel-folders post-response {} false))
  ([channel-folders post-response index-files force?]
   (sync-groups channel-folders post-response index-files force? regroup-groups-xml))
  ([channel-folders post-response index-files force? server-after]
   (let [target (io/file (build-path "target" "sync-groups-test"))
         posts (atom [])
         app-conf {:server "https://test.invalid/api" :exit-code 0 :force force?
                   :target (.getPath target)
                   :pushed-channel-folders (atom channel-folders)}]
     (when (.exists target) (cpu/delete-recursive (.getPath target) :allowed-dir "target"))
     (doseq [[path content] index-files]
       (let [file (io/file target path)]
         (io/make-parents file)
         (spit file content)))
     (try
       ;; The server has regroup-groups-xml until the save, server-after after it.
       (with-redefs [mhttp/fetch-all (fn [conf find-elements]
                                       (ct/is (= :channel-groups (:api conf)))
                                       (find-elements (mx/to-zip (if (seq @posts) server-after regroup-groups-xml))))
                     mhttp/post-xml (fn [_ path params query-params multipart?]
                                      (swap! posts conj [path params query-params multipart?])
                                      post-response)]
         (let [out (java.io.StringWriter.)
               conf (log/with-log-writers out out (ma/sync-channel-groups app-conf))
               base (.toPath (.getCanonicalFile target))
               files (into {} (for [^java.io.File f (file-seq (.getCanonicalFile target))
                                    :when (.isFile f)]
                                [(str (.relativize base (.toPath f))) (slurp f)]))]
           [conf @posts files (str out)]))
       (finally
         (cpu/delete-recursive (.getPath target) :allowed-dir "target"))))))

(ct/deftest sync-channel-groups-saves-only-moves
  (ct/testing "Nothing is fetched or saved when no channel was pushed"
    (with-redefs [mhttp/fetch-all (fn [& _] (throw (Exception. "no fetch expected")))]
      (ct/is (= {:exit-code 0} (ma/sync-channel-groups {:exit-code 0})))
      (ct/is (= 0 (:exit-code (ma/sync-channel-groups {:exit-code 0 :pushed-channel-folders (atom {})}))))))

  (ct/testing "No save when every channel is already in its group"
    (let [[conf posts] (sync-groups {"in-lab" {:name "In Lab" :folder "Lab"}} nil)]
      (ct/is (= 0 (:exit-code conf)))
      (ct/is (empty? posts))))

  (ct/testing "Every group is saved in one bulk update when a channel moves"
    (let [[conf posts files out] (sync-groups {"new" {:name "New" :folder "Lab"}} {:status 200 :body "true"})
          [path params query-params multipart?] (first posts)]
      (ct/is (re-find #"Moved channel 'New' from group 'Default Group' to 'Lab'" out))
      (ct/testing "and no local index.xml is created for a group the target does not have"
        (ct/is (empty? files))
        (ct/is (re-find #"Group 'Lab' has no readable local index.xml, so none was updated" out)))
      (ct/is (= 0 (:exit-code conf)))
      (ct/is (= 1 (count posts)))
      (ct/is (= ["/channelgroups/_bulkUpdate" {"override" "false"} true] [path query-params multipart?]))
      (ct/is (= "<set/>" (get params "removedChannelGroupsIds")))
      (ct/is (= {"Lab" ["in-lab" "new"] "a/b: c" [] "Bare" []}
                (members (parse-groups (get params "channelGroups")))))))

  (ct/testing "A rejected save fails the push and names the channels it did not move"
    (let [[conf _ files out] (sync-groups {"new" {:name "New" :folder "Lab"}} {:status 200 :body "false"})]
      (ct/is (= 1 (:exit-code conf)))
      (ct/is (re-find #"so these channels were not moved: 'New' \(from 'Default Group' to 'Lab'\)" out))
      (ct/is (not (re-find #"Moved channel" out)))
      (ct/is (empty? files))))

  (ct/testing "A channel put back in a group that changed on the server is warned about"
    ;; Lab was pulled at revision 2, listing `new`, which the server has in no group.
    (let [index {"Channels/Lab/index.xml"
                 "<channelGroup version=\"4.5.2\"><id>lab-id</id><name>Lab</name><revision>2</revision><channels><channel><id>new</id><revision>0</revision></channel></channels></channelGroup>"}
          [conf posts _ out] (sync-groups {"new" {:name "New" :folder "Lab"}} {:status 200 :body "true"} index false)]
      (ct/is (= 0 (:exit-code conf)))
      (ct/is (= 1 (count posts)))
      (ct/is (re-find #"Channel 'New' was put in group 'Lab'.*changed there since the last pull" out))))

  (ct/testing "The local index.xml files show a server change, which only -f overrides"
    ;; Lab was pulled at revision 2 without in-lab; the server has it at 3 with in-lab.
    (let [index {"Channels/Lab/index.xml"
                 "<channelGroup version=\"4.5.2\"><id>lab-id</id><name>Lab</name><revision>2</revision><channels/></channelGroup>"}
          folders {"in-lab" {:name "In Lab" :folder "Default Group"}}
          [conf posts] (sync-groups folders {:status 200 :body "true"} index false)
          [forced-conf forced-posts] (sync-groups folders {:status 200 :body "true"} index true)]
      (ct/is (= 0 (:exit-code conf)))
      (ct/is (empty? posts))
      (ct/is (= 0 (:exit-code forced-conf)))
      (ct/is (= 1 (count forced-posts)))
      (ct/is (= {"override" "true"} (nth (first forced-posts) 2)))
      (ct/is (= [] (get (members (parse-groups (get (second (first forced-posts)) "channelGroups"))) "Lab")))))

  (ct/testing "An index.xml that cannot be read does not stop the moves it has no part in"
    (let [[conf posts] (sync-groups {"new" {:name "New" :folder "Lab"}} {:status 200 :body "true"}
                                    {"Channels/Billing/index.xml" "<channelGroup><id>billing"} false)]
      (ct/is (= 0 (:exit-code conf)))
      (ct/is (= 1 (count posts)))))

  (ct/testing "A group whose index.xml cannot be read counts as changed on the server"
    (let [[conf posts] (sync-groups {"in-lab" {:name "In Lab" :folder "Default Group"}}
                                    {:status 200 :body "true"}
                                    {"Channels/Lab/index.xml" "<<<<<<< HEAD"} false)]
      (ct/is (= 0 (:exit-code conf)))
      (ct/is (empty? posts)))))

(def ^:private lab-after-save
  "regroup-groups-xml as the server has it once `new` is added to Lab."
  (-> regroup-groups-xml
      (cs/replace "<revision>3</revision>" "<revision>4</revision>")
      (cs/replace "<channel version=\"4.5.2\"><id>in-lab</id><revision>0</revision></channel>"
                  "<channel version=\"4.5.2\"><id>in-lab</id><revision>0</revision></channel><channel version=\"4.5.2\"><id>new</id><revision>0</revision></channel>")))

(defn- lab-index
  "Lab's local index.xml at the given revision, with a description of its
  own and the given channels."
  [revision & channel-ids]
  (str "<?xml version=\"1.0\" encoding=\"UTF-8\"?><channelGroup version=\"4.5.2\"><id>lab-id</id><name>Lab</name>"
       "<revision>" revision "</revision><description>Edited locally</description><channels>"
       (apply str (map #(str "<channel version=\"4.5.2\"><id>" % "</id><revision>0</revision></channel>")
                       channel-ids))
       "</channels></channelGroup>"))

(defn- local-lab [files]
  (let [group (cz/xml-zip (cz/node (mx/to-zip (get files (build-path "Channels" "Lab" "index.xml")))))]
    {:revision (cdzx/xml1-> group :revision cdzx/text)
     :description (cdzx/xml1-> group :description cdzx/text)
     :channels (vec (cdzx/xml-> group :channels :channel :id cdzx/text))}))

(ct/deftest sync-channel-groups-updates-local-indexes
  (ct/testing "Only the moves are applied to an up-to-date local index.xml, which takes the new revision"
    (let [[conf _ files out] (sync-groups {"new" {:name "New" :folder "Lab"}} {:status 200 :body "true"}
                                          {"Channels/Lab/index.xml" (lab-index 3 "in-lab")} false
                                          lab-after-save)]
      (ct/is (= 0 (:exit-code conf)))
      (ct/is (= {:revision "4" :description "Edited locally" :channels ["in-lab" "new"]} (local-lab files)))
      (ct/is (re-find #"Updated .*index.xml\n" out))))

  (ct/testing "A local index.xml behind the server keeps its revision and gets only the moves"
    ;; Someone else added `other` to Lab since the pull: the local file does
    ;; not take it in, and its old revision lets the next push notice.
    (let [after (cs/replace lab-after-save "<id>new</id>" "<id>new</id></channel><channel><id>other</id>")
          [conf _ files out] (sync-groups {"new" {:name "New" :folder "Lab"}} {:status 200 :body "true"}
                                          {"Channels/Lab/index.xml" (lab-index 2 "in-lab")} false
                                          after)]
      (ct/is (= 0 (:exit-code conf)))
      (ct/is (= {:revision "2" :description "Edited locally" :channels ["in-lab" "new"]} (local-lab files)))
      (ct/is (re-find #"keeping its revision, since group 'Lab' also changed on the server" out))))

  (ct/testing "A channel moved out of a group is taken out of its local index.xml"
    (let [[_ _ files] (sync-groups {"in-lab" {:name "In Lab" :folder "Default Group"}} {:status 200 :body "true"}
                                   {"Channels/Lab/index.xml" (lab-index 3 "in-lab")} false)]
      (ct/is (= {:revision "3" :description "Edited locally" :channels []} (local-lab files)))))

  (ct/testing "Two local index.xml files with the same group are both left alone"
    (let [index (lab-index 3 "in-lab")
          [conf _ files out] (sync-groups {"new" {:name "New" :folder "Lab"}} {:status 200 :body "true"}
                                          {"Channels/Lab/index.xml" index "Channels/Lab copy/index.xml" index}
                                          false lab-after-save)]
      (ct/is (= 0 (:exit-code conf)))
      (ct/is (= #{index} (set (vals files))))
      (ct/is (re-find #"More than one local index.xml holds group 'Lab'" out)))))

(comment
  (ct/deftest iterate-apis
    (ct/is (= "target/foo/blah.xm" (local-path-str "foo/blah.xml" "target")))))
