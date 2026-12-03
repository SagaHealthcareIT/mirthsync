(ns mirthsync.core-test
  (:require [clj-http.client :as client]
            [clojure.data.zip.xml :as zx]
            [clojure.java.io :as io]
            [clojure.test :refer :all]
            [mirthsync.actions :as actions]
            [mirthsync.core :as core]
            [mirthsync.git :as git]
            [mirthsync.http-client :as http]
            [mirthsync.interfaces :as mi]
            [mirthsync.logging :as log]
            [mirthsync.xml :as xml]
            [slingshot.slingshot :refer [throw+ try+]])
  (:import [java.io StringWriter]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(def ^:private channel-xml
  "<channel><id>channel-1</id><name>Channel</name></channel>")

(def ^:private template-xml
  "<codeTemplate><id>template-1</id><name>Template</name></codeTemplate>")

(def ^:private library-xml
  "<codeTemplateLibrary><id>library-1</id><name>Library</name><codeTemplates/></codeTemplateLibrary>")

(def ^:private template-status-xml
  "<list><dashboardStatus><channelId>channel-1</channelId><deployedRevisionDelta>0</deployedRevisionDelta><codeTemplatesChanged>true</codeTemplatesChanged></dashboardStatus></list>")

(def ^:private changed-status-xml
  "<list><dashboardStatus><channelId>channel-1</channelId><deployedRevisionDelta>1</deployedRevisionDelta><codeTemplatesChanged>false</codeTemplatesChanged></dashboardStatus></list>")

(defn- run-push
  "Exercise CLI parsing, file selection, uploads, and deployment with HTTP stubs."
  [files flags {:keys [fail-at fail-body responses statuses action groups]
                :or {responses {} statuses changed-status-xml action "push"}}]
  (let [target (.toFile (Files/createTempDirectory "mirthsync-core-test-" (make-array FileAttribute 0)))
        requests (atom [])
        commits (atom [])
        uploads (atom [])
        upload actions/upload
        fail! (fn [stage]
                (when (= fail-at stage)
                  (throw+ {:status 500 :body (or fail-body (str "Failure at " (name stage)))})))
        ;; A failed request reaches its caller the way the real helpers
        ;; throw it: described, with the response as ex-data.
        described (fn [method path f]
                    (#'http/describing-failure
                     (#'http/request-failure method (str "https://test.invalid/api" path)) f))
        response (fn [api]
                   (get responses api
                        (case api
                          :server-configuration {:status 204 :body nil}
                          :code-template-libraries {:status 200 :body "<result><overrideNeeded>false</overrideNeeded><librariesSuccess>true</librariesSuccess></result>"}
                          {:status 200 :body "true"})))]
    (try
      (doseq [[path content] files]
        (let [file (io/file target path)]
          (io/make-parents file)
          (spit file content)))
      (with-redefs [http/with-authentication (fn [_ f] (fail! :authentication) (f))
                    actions/upload (fn [conf]
                                     (let [result (upload conf)]
                                       (swap! uploads conj (select-keys result [:api :exit-code :code-templates-pushed]))
                                       result))
                    http/fetch-all (fn [conf find-elements]
                                     (fail! :preprocessing)
                                     (find-elements (xml/to-zip (if (= :channel-groups (:api conf))
                                                                  (or groups "<set/>")
                                                                  "<list/>"))))
                    http/get-xml (fn [_ path]
                                   (swap! requests conj {:method :get :path path})
                                   (fail! :statuses)
                                   statuses)
                    http/put-xml (fn [conf _]
                                   (swap! requests conj {:method :put :api (:api conf)
                                                         :id (mi/find-id (:api conf) (:el-loc conf))})
                                   (fail! :save)
                                   (response (:api conf)))
                    http/post-xml (fn [conf path body _ _]
                                    (swap! requests conj {:method :post :path path :body body})
                                    (described
                                     "POST" path
                                     #(if (= path "/channels/_deploy")
                                        (do (fail! :deployment) {:status 204 :body nil})
                                        (do (fail! :save) (response (:api conf))))))
                    git/auto-commit-after-operation (fn [conf] (swap! commits conj conf))]
        {:exit-code (apply core/main-func
                           (concat ["-s" "https://test.invalid/api" "-u" "admin" "-p" "test"
                                    "-t" (.getPath target) "--auto-commit"] flags [action]))
         :requests @requests
         :uploads @uploads
         :commits @commits})
      (finally
        (doseq [file (reverse (file-seq target))]
          (io/delete-file file))))))

(defn- deploy-requests [result]
  (filter #(= "/channels/_deploy" (:path %)) (:requests result)))

(deftest deployment-failures-reach-cli
  (doseq [[flags failure-stage]
          [[["--deploy-changed"] :statuses]
           [["--deploy-changed"] :deployment]
           [["--deploy-all"] :deployment]]]
    (testing (str flags " failure at " failure-stage)
      (let [result (run-push {"Channels/Default Group/Channel.xml" channel-xml}
                             flags {:fail-at failure-stage})]
        (is (= 1 (:exit-code result)))
        (is (empty? (:commits result)))
        (is (= (if (= :statuses failure-stage) 0 1) (count (deploy-requests result)))))))

  (testing "Malformed status XML fails the command without committing or deploying"
    (let [result (run-push {} ["--deploy-changed" "--deploy-new"] {:statuses "<list>"})]
      (is (= 1 (:exit-code result)))
      (is (empty? (:commits result)))
      (is (empty? (deploy-requests result))))))

(deftest deployment-prerequisite-failures
  (doseq [stage [:authentication :preprocessing :save]]
    (testing (str "No deployment or auto-commit after " stage " fails")
      (let [result (run-push {"Channels/Default Group/Channel.xml" channel-xml}
                             ["--deploy-changed"] {:fail-at stage})]
        (is (= 1 (:exit-code result)))
        (is (empty? (:commits result)))
        (is (empty? (deploy-requests result))))))

  (testing "A rejected save is not hidden by subsequent successful API processing"
    (let [result (run-push {"Channels/Default Group/Channel.xml" channel-xml}
                           ["--deploy-changed"]
                           {:responses {:channels {:status 200 :body "false"}}})]
      (is (= 1 (:exit-code result)))
      (is (not-any? #(= :get (:method %)) (:requests result)))
      (is (empty? (deploy-requests result))))))

(deftest successful-deployment-and-noop
  (doseq [flags [["--deploy-changed"] ["--deploy-all"]]]
    (testing (str "Successful deployment keeps exit code zero: " flags)
      (let [result (run-push {"Channels/Default Group/Channel.xml" channel-xml} flags {})]
        (is (= 0 (:exit-code result)))
        (is (= 1 (count (:commits result))))
        (is (= 1 (count (deploy-requests result)))))))

  (doseq [flags [["--deploy-changed"] ["--deploy-all"]]]
    (testing "An empty deployment selection is a successful no-op"
      (let [result (run-push {} flags {:statuses "<list/>"})]
        (is (= 0 (:exit-code result)))
        (is (= 1 (count (:commits result))))
        (is (empty? (deploy-requests result)))))))

(deftest template-deployment-requires-successful-upload
  (doseq [[label files flags]
          [["empty repository" {} []]
           ["channel-only repository" {"Channels/Default Group/Channel.xml" channel-xml} []]
           ["restricted channel push"
            {"Channels/Default Group/Channel.xml" channel-xml
             "CodeTemplates/Library/Template.xml" template-xml
             "CodeTemplates/Library/index.xml" library-xml}
            ["--restrict-to-path" "Channels"]]]]
    (testing label
      (let [result (run-push files (into ["--deploy-changed"] flags) {:statuses template-status-xml})]
        (is (= 0 (:exit-code result)))
        (is (empty? (deploy-requests result)))
        (is (not (:code-templates-pushed (first (:commits result))))))))

  (doseq [[files flags]
          [[{"CodeTemplates/Library/Template.xml" template-xml} ["--disk-mode" "code"]]
           [{"CodeTemplates/Library/Template.xml" template-xml} ["--disk-mode" "items"]]
           [{"CodeTemplates/Library/index.xml" library-xml} ["--disk-mode" "groups"]]
           [{"FullBackup.xml" "<serverConfiguration><codeTemplateLibraries/></serverConfiguration>"} ["--disk-mode" "backup"]]
           [{"FullBackup.xml" "<serverConfiguration><codeTemplates/></serverConfiguration>"} ["--disk-mode" "backup"]]]]
    (testing (str "Successful template/library save triggers deployment: " flags)
      (let [result (run-push files (into ["--deploy-changed"] flags) {:statuses template-status-xml})
            deployment (first (deploy-requests result))]
        (is (= 0 (:exit-code result)))
        (is (true? (:code-templates-pushed (first (:commits result)))))
        (is (= 1 (count (deploy-requests result))))
        (when deployment
          (is (= ["channel-1"] (vec (zx/xml-> (xml/to-zip (:body deployment)) :string zx/text)))))
        (is (= :get (:method (nth (:requests result) (- (count (:requests result)) 2))))))))

  (testing "A backup without a template section does not imply templates were uploaded"
    (let [result (run-push {"FullBackup.xml" "<serverConfiguration><globalScripts/></serverConfiguration>"}
                           ["--deploy-changed" "--disk-mode" "backup"] {:statuses template-status-xml})]
      (is (= 0 (:exit-code result)))
      (is (empty? (deploy-requests result)))
      (is (not (:code-templates-pushed (first (:commits result)))))))

  (doseq [[files flags responses]
          [[{"CodeTemplates/Library/Template.xml" template-xml} []
            {:code-templates {:status 200 :body "false"}}]
           [{"CodeTemplates/Library/index.xml" library-xml} ["--disk-mode" "groups"]
            {:code-template-libraries {:status 200 :body "<result><overrideNeeded>true</overrideNeeded><librariesSuccess>false</librariesSuccess></result>"}}]
           [{"FullBackup.xml" "<serverConfiguration><codeTemplateLibraries/></serverConfiguration>"}
            ["--disk-mode" "backup"] {:server-configuration {:status 500 :body "error"}}]]]
    (testing "Rejected template saves do not trigger selective deployment"
      (let [result (run-push files (into ["--deploy-changed"] flags)
                             {:statuses template-status-xml :responses responses})]
        (is (= 1 (:exit-code result)))
        (is (empty? (deploy-requests result)))
        (is (not-any? :code-templates-pushed (:uploads result)))))))

(deftest template-tracking-persists-within-one-run
  (testing "Later non-template uploads preserve successful template tracking"
    (let [files {"CodeTemplates/Library/Template.xml" template-xml
                 "Channels/Default Group/Channel.xml" channel-xml}
          result (run-push files ["--deploy-changed"] {:statuses template-status-xml})]
      (is (= 0 (:exit-code result)))
      (is (true? (:code-templates-pushed (first (:commits result)))))
      (is (= [:put :put :get :post] (mapv :method (:requests result))))))

  (testing "A partial push failure suppresses deployment despite earlier template success"
    (let [result (run-push {"CodeTemplates/Library/Template.xml" template-xml
                            "Channels/Default Group/Channel.xml" channel-xml}
                           ["--deploy-changed"]
                           {:statuses template-status-xml :responses {:channels {:status 200 :body "false"}}})]
      (is (= 1 (:exit-code result)))
      (is (empty? (deploy-requests result)))))

  (testing "Template tracking does not leak between CLI invocations"
    (let [first-run (run-push {"CodeTemplates/Library/Template.xml" template-xml}
                              ["--deploy-changed"] {:statuses template-status-xml})
          second-run (run-push {} ["--deploy-changed"] {:statuses template-status-xml})]
      (is (= 1 (count (deploy-requests first-run))))
      (is (empty? (deploy-requests second-run))))))

(deftest deployment-flag-interactions
  (testing "Deploy-new still deploys a saved, undeployed channel after a successful push"
    (let [result (run-push {"Channels/Default Group/Channel.xml" channel-xml}
                           ["--deploy-new" "--deploy-changed"] {:statuses "<list/>"})]
      (is (= 0 (:exit-code result)))
      (is (= [:put :get :post] (mapv :method (:requests result))))
      (is (= 1 (count (deploy-requests result)))))))

(deftest selective-deployment-is-push-only
  (testing "Deploy-new alone does not enable selective deployment"
    (let [result (run-push {"Channels/Default Group/Channel.xml" channel-xml} ["--deploy-new"] {})]
      (is (= 0 (:exit-code result)))
      (is (= [:put] (mapv :method (:requests result))))))

  (testing "Pull ignores deployment flags and still auto-commits on success"
    (let [result (run-push {} ["--deploy-all" "--deploy-changed" "--deploy-new"] {:action "pull"})]
      (is (= 0 (:exit-code result)))
      (is (empty? (:requests result)))
      (is (= 1 (count (:commits result)))))))

(deftest restrict-that-matches-nothing-warns
  (doseq [[restrict warns?] [["Channels/Nope" true] ["Channels" false]]]
    (testing restrict
      (let [err (StringWriter.)
            result (log/with-log-writers (StringWriter.) err
                     (run-push {"Channels/Default Group/Channel.xml" channel-xml}
                               ["--restrict-to-path" restrict] {}))]
        (is (= 0 (:exit-code result)))
        (is (= (if warns? 0 1)
               (count (filter #(= {:method :put :api :channels} (select-keys % [:method :api]))
                              (:requests result)))))
        (is (= warns? (.contains (str err) "matched no items, so nothing was pushed")))))))

(defn- run-pull
  "Run a pull with clj-http stubbed, so the real request helpers and
  main-func handle whatever the stubs throw. Returns the exit code and
  everything that was logged."
  [auth-flags flags {:keys [post get]}]
  (let [out (StringWriter.)]
    (try
      (let [exit-code (binding [log/*out-writer* out
                                log/*err-writer* out]
                        (with-redefs [client/post (or post (fn [& _] {:status 200 :body ""}))
                                      client/get (or get (fn [& _] {:status 200 :body "<list/>"}))]
                          (apply core/main-func
                                 (concat ["-s" "https://test.invalid/api" "-t" "target/core-test-unused"]
                                         auth-flags flags ["pull"]))))]
        ;; the logger ends lines with the platform line separator
        {:exit-code exit-code :out (.replace (str out) "\r\n" "\n")})
      (finally
        (log/set-verbosity! 0)))))

(def ^:private password-auth ["-u" "admin" "-p" "test"])

(defn- stack-trace? [^String out]
  (.contains out "\tat "))

(deftest failed-login-is-explained
  (testing "Wrong credentials"
    (let [{:keys [exit-code ^String out]}
          (run-pull password-auth [] {:post (fn [& _] (throw+ {:status 401 :body "<LoginStatus>\n  <status>FAIL</status>\n  <message>Incorrect &quot;admin&quot; &amp; more</message>\n</LoginStatus>"}))})]
      (is (= 1 exit-code))
      (is (.contains out "Login at https://test.invalid/api/users/_login failed with HTTP 401. Check the username and password."))
      (is (.contains out "The server answered: FAIL Incorrect \"admin\" & more\n"))
      (is (not (stack-trace? out)))))

  (testing "A login endpoint that does not exist points at the server URL"
    (doseq [status [404 405]]
      (let [{:keys [exit-code ^String out]}
            (run-pull password-auth [] {:post (fn [& _] (throw+ {:status status :body ""}))})]
        (is (= 1 exit-code))
        (is (.contains out (str "failed with HTTP " status ". Check the server URL. It normally ends in /api.")))
        (is (not (.contains out "The server answered")))
        (is (not (stack-trace? out))))))

  (testing "-v adds the stack trace"
    (let [{:keys [exit-code ^String out]}
          (run-pull password-auth ["-v"] {:post (fn [& _] (throw+ {:status 401 :body ""}))})]
      (is (= 1 exit-code))
      (is (.contains out "Check the username and password."))
      (is (stack-trace? out)))))

(deftest failed-request-names-the-request
  (testing "An expired token is not blamed on the username and password"
    (let [{:keys [exit-code ^String out]}
          (run-pull ["--token" "expired"] [] {:get (fn [& _] (throw+ {:status 401 :body ""}))})]
      (is (= 1 exit-code))
      (is (re-find #"GET https://test\.invalid/api/\S+ failed with HTTP 401\. The session or token is not valid, or it has expired\." out))
      (is (not (.contains out "username")))
      (is (not (stack-trace? out)))))

  (testing "A server error shows the start of the response on one line"
    (let [{:keys [exit-code ^String out]}
          (run-pull password-auth [] {:get (fn [& _] (throw+ {:status 500 :body (str "  Unable to\n  read  " (apply str (repeat 400 "x")))}))})]
      (is (= 1 exit-code))
      (is (re-find #"GET https://test\.invalid/api/\S+ failed with HTTP 500\.\n" out))
      (is (.contains out (str "The server answered: Unable to read " (apply str (repeat 285 "x")) "...\n")))
      (is (not (stack-trace? out))))))

(deftest stack-traces-wait-for-verbose
  (testing "An exception that is not a failed request shows its class and message"
    (let [{:keys [exit-code ^String out]}
          (run-pull password-auth [] {:post (fn [& _] (throw (java.net.ConnectException. "Connection refused")))})]
      (is (= 1 exit-code))
      (is (.contains out "java.net.ConnectException: Connection refused\nRun again with -v for the stack trace.\n"))
      (is (not (stack-trace? out)))))

  (testing "An exception with no message still says what it was"
    (let [{:keys [exit-code ^String out]}
          (run-pull password-auth [] {:post (fn [& _] (throw (NullPointerException.)))})]
      (is (= 1 exit-code))
      (is (.contains out "java.lang.NullPointerException\n"))
      (is (not (stack-trace? out)))))

  (testing "One of our own errors is shown as its message"
    (let [{:keys [exit-code ^String out]}
          (run-pull password-auth [] {:post (fn [& _] (throw (ex-info "odd" {:status :failed})))})]
      (is (= 1 exit-code))
      (is (.contains out "odd\n"))
      (is (not (.contains out "Run again with -v")))
      (is (not (stack-trace? out)))))

  (testing "-v shows the stack trace"
    (let [{:keys [exit-code ^String out]}
          (run-pull password-auth ["-v"] {:post (fn [& _] (throw (IllegalStateException. "boom")))})]
      (is (= 1 exit-code))
      (is (.contains out "IllegalStateException: boom"))
      (is (stack-trace? out))
      (is (not (.contains out "Run again with -v"))))))

(deftest described-failures-still-carry-the-response
  ;; Callers such as the deploy functions catch a failed request with
  ;; slingshot and read its :body.
  (with-redefs [client/post (fn [& _] (throw+ {:status 500 :body "deploy error text"}))]
    (is (= {:status 500 :body "deploy error text"}
           (try+
            (http/post-xml {:server "https://test.invalid/api"} "/channels/_deploy" "<set/>" {} false)
            (catch Object {:keys [status body]}
              {:status status :body body}))))))

(deftest verbose-output-masks-credentials
  (doseq [flags [["-v"] ["-v" "-v"]]]
    (testing (str "push with " flags)
      (let [out (StringWriter.)
            result (try
                     (binding [log/*out-writer* out
                               log/*err-writer* out]
                       (run-push {"Channels/Default Group/Channel.xml" channel-xml} flags {}))
                     (finally
                       (log/set-verbosity! 0)))
            logged (str out)]
        (is (= 0 (:exit-code result)))
        (is (.contains ^String logged "App config post-api:") "the config is still logged")
        (is (.contains ^String logged ":password \"***\""))
        (is (not (.contains ^String logged ":password \"test\"")))))))

(def ^:private deploy-exception-xml
  "The shape of the server's answer to a failed deployment: a serialized
  Java exception, most of it stack traces and interpreter state."
  (str "<com.mirth.connect.donkey.server.DeployException>\n"
       "  <detailMessage>Failed to deploy channel channel-1.</detailMessage>\n"
       "  <cause class=\"com.mirth.connect.server.MirthJavascriptTransformerException\">\n"
       "    <detailMessage>CHANNEL:\tChannel\nLINE NUMBER:\t99\n"
       "DETAILS:\tError: &quot;boom&quot; &amp; more</detailMessage>\n"
       "    <stackTrace>\n"
       (apply str (repeat 500 "      <trace>org.mozilla.javascript.Interpreter.interpretLoop(Interpreter.java:1233)</trace>\n"))
       "    </stackTrace>\n"
       "  </cause>\n"
       "  <detailMessage>Failed to deploy channel channel-1.</detailMessage>\n"
       "</com.mirth.connect.donkey.server.DeployException>"))

(defn- run-push-logged
  "run-push, with everything that was logged under :out."
  [files flags options]
  (let [out (StringWriter.)]
    (try
      (assoc (log/with-log-writers out out (run-push files flags options))
             :out (.replace (str out) "\r\n" "\n"))
      (finally
        (log/set-verbosity! 0)))))

(deftest failed-deployment-is-reported-briefly
  (doseq [flags [["--deploy"] ["--deploy-all"] ["--deploy-changed"]]]
    (testing (str flags)
      (let [{:keys [^String out]}
            (run-push-logged {"Channels/Default Group/Channel.xml" channel-xml}
                             flags {:fail-at :deployment :fail-body deploy-exception-xml})]
        (is (.contains out "POST https://test.invalid/api/channels/_deploy failed with HTTP 500.\n"))
        (is (.contains out "The server answered: Failed to deploy channel channel-1.\n"))
        (is (.contains out "DETAILS:\tError: \"boom\" & more\n"))
        (is (= 1 (count (re-seq #"Failed to deploy channel channel-1\." out)))
            "a message the server repeats is shown once")
        (is (not (.contains out "<trace>")))
        (is (not (stack-trace? out)))
        (is (< (count (.split out "\n")) 30)))))

  (testing "-v adds the server's whole answer"
    (let [{:keys [^String out]}
          (run-push-logged {"Channels/Default Group/Channel.xml" channel-xml}
                           ["--deploy-all" "-v"] {:fail-at :deployment :fail-body deploy-exception-xml})]
      (is (.contains out "<trace>org.mozilla.javascript.Interpreter")))))

(deftest rejected-save-shows-what-the-server-said
  (let [body (str "<codeTemplateLibrarySaveResult>\n"
                  "  <overrideNeeded>false</overrideNeeded>\n"
                  "  <librariesSuccess>false</librariesSuccess>\n"
                  "  <librariesCause class=\"java.lang.Exception\">\n"
                  "    <detailMessage>Code Template &quot;null&quot; belongs to more than one library.</detailMessage>\n"
                  "    <stackTrace>\n"
                  (apply str (repeat 90 "      <trace>org.glassfish.jersey.server.ServerRuntime$2.run(ServerRuntime.java:326)</trace>\n"))
                  "    </stackTrace>\n"
                  "  </librariesCause>\n"
                  "</codeTemplateLibrarySaveResult>")
        {:keys [exit-code ^String out]}
        (run-push-logged {"CodeTemplates/Library/Template.xml" template-xml
                          "CodeTemplates/Library/index.xml" library-xml}
                         [] {:responses {:code-template-libraries {:status 200 :body body}}})]
    (is (= 1 exit-code))
    (is (.contains out "Body: Code Template \"null\" belongs to more than one library.\n"))
    (is (not (.contains out "<trace>"))))

  (testing "A short answer is shown whole, element names and all"
    (let [body "<codeTemplateLibrarySaveResult><overrideNeeded>true</overrideNeeded><librariesSuccess>false</librariesSuccess></codeTemplateLibrarySaveResult>"
          {:keys [exit-code ^String out]}
          (run-push-logged {"CodeTemplates/Library/Template.xml" template-xml
                            "CodeTemplates/Library/index.xml" library-xml}
                           [] {:responses {:code-template-libraries {:status 200 :body body}}})]
      (is (= 1 exit-code))
      (is (.contains out (str "Body: " body "\n"))))))

(deftest server-answers-are-cut-down
  (let [excerpt http/body-excerpt]
    (testing "A serialized exception is reduced to its messages, each one once"
      (is (= "outer\ninner <a> & \"b\""
             (excerpt (str "<e><detailMessage>outer</detailMessage><cause class=\"x\">"
                           "<detailMessage class=\"string\">inner &lt;a&gt; &amp; &quot;b&quot;</detailMessage>"
                           "<stackTrace><trace>x</trace></stackTrace></cause>"
                           "<detailMessage>outer</detailMessage></e>")))))
    (testing "A very long line and a very long answer are both cut"
      (is (= (str (apply str (repeat 300 "x")) "...")
             (excerpt (str "<detailMessage>" (apply str (repeat 5000 "x")) "</detailMessage>"))))
      (is (= 41 (count (.split ^String (excerpt (str "<detailMessage>" (apply str (repeat 200 "line\n")) "</detailMessage>"))
                               "\n")))))
    (testing "Any other body is one line of text, and an empty one is nothing"
      (is (= "Unable to read" (excerpt "<html>  Unable to\n read </html>")))
      (is (nil? (excerpt "")))
      (is (nil? (excerpt nil))))))

(deftest failed-deploy-fails-the-push
  (let [files {"Channels/Default Group/One.xml" "<channel><id>channel-1</id><name>One</name></channel>"
               "Channels/Default Group/Two.xml" "<channel><id>channel-2</id><name>Two</name></channel>"}]
    (testing "--deploy exits nonzero when a channel does not deploy, after trying the others"
      (let [result (run-push files ["--deploy"] {:fail-at :deployment})]
        (is (= 1 (:exit-code result)))
        (is (= 2 (count (filter #(= {:method :put :api :channels} (select-keys % [:method :api]))
                                (:requests result))))
            "both channels are saved")
        (is (= 2 (count (deploy-requests result))) "and both are sent for deployment")))

    (testing "--deploy exits zero when every channel deploys"
      (let [result (run-push files ["--deploy"] {})]
        (is (= 0 (:exit-code result)))
        (is (= 2 (count (deploy-requests result))))))))


(deftest pushed-channels-follow-their-group-folder
  (let [groups "<list><channelGroup version=\"4.5.2\"><id>lab-id</id><name>Lab</name><revision>1</revision><channels/></channelGroup></list>"
        group-saves (fn [result]
                      (filter #(= "/channelgroups/_bulkUpdate" (:path %)) (:requests result)))
        member-ids (fn [request]
                     (zx/xml-> (xml/to-zip (get (:body request) "channelGroups"))
                               :channelGroup :channels :channel :id zx/text))]
    (testing "Without --update-channel-groups the groups are left alone"
      (let [result (run-push {"Channels/Lab/Channel.xml" channel-xml} [] {:groups groups})]
        (is (= 0 (:exit-code result)))
        (is (empty? (group-saves result)))))

    (testing "A channel pushed from a group folder is put in that group"
      (let [result (run-push {"Channels/Lab/Channel.xml" channel-xml} ["--update-channel-groups"] {:groups groups})]
        (is (= 0 (:exit-code result)))
        (is (= 1 (count (group-saves result))))
        (is (= ["channel-1"] (member-ids (first (group-saves result)))))))

    (testing "-r on the channel alone still puts it in its group"
      (let [result (run-push {"Channels/Lab/Channel.xml" channel-xml}
                             ["--update-channel-groups" "-r" "Channels/Lab/Channel"] {:groups groups})]
        (is (= 0 (:exit-code result)))
        (is (= ["channel-1"] (member-ids (first (group-saves result)))))))

    (testing "The groups are left alone when the channel is already where its folder says"
      (let [result (run-push {"Channels/Default Group/Channel.xml" channel-xml} ["--update-channel-groups"] {:groups groups})]
        (is (= 0 (:exit-code result)))
        (is (empty? (group-saves result)))))

    (testing "The groups disk mode keeps the groups as its files have them"
      (let [result (run-push {"Channels/Lab/Channel.xml" channel-xml} ["--update-channel-groups" "-m" "groups"] {:groups groups})]
        (is (empty? (group-saves result)))))

    (testing "A rejected group save fails the push"
      (let [result (run-push {"Channels/Lab/Channel.xml" channel-xml} ["--update-channel-groups"]
                             {:groups groups :responses {:channel-groups {:status 200 :body "false"}}})]
        (is (= 1 (:exit-code result)))))

    (testing "A failed group request fails the push"
      (let [result (run-push {"Channels/Lab/Channel.xml" channel-xml} ["--update-channel-groups"]
                             {:groups groups :responses {:channel-groups {:status 500 :body "error"}}})]
        (is (= 1 (:exit-code result)))))))
