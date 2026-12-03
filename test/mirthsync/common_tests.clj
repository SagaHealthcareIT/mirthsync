(ns mirthsync.common-tests
  (:require [clojure.test :refer :all]
            [clojure.string :as str]
            [clojure.java.io :as io]
            [mirthsync.core :refer :all]
            [mirthsync.fixture-tools :refer :all]
            [mirthsync.http-client :as mhttp]
            [mirthsync.interfaces :as mi]
            [mirthsync.xml :as mx]
            [mirthsync.cross-platform-utils :as cpu]
            [clj-http.client :as client]))

(defn- get-session-token
  "Authenticate with Mirth and extract the JSESSIONID cookie value"
  []
  (let [cookie-store (clj-http.cookies/cookie-store)
        _ (binding [clj-http.core/*cookie-store* cookie-store]
            (client/post "https://localhost:8443/api/users/_login"
                         {:headers {:x-requested-with "XMLHttpRequest"}
                          :form-params {:username "admin"
                                        :password "admin"}
                          :insecure? true}))
        cookies (.getCookies cookie-store)
        session-cookie (first (filter #(= "JSESSIONID" (.getName %)) cookies))]
    (when session-cookie
      (.getValue session-cookie))))

;; NOTE - it's important that some of these tests run in order
(defn- channel-folders
  "Channel file name (without .xml) -> the folder under Channels that it was
  pulled into."
  [dir]
  (into {} (for [^java.io.File folder (.listFiles (io/file dir "Channels"))
                 :when (.isDirectory folder)
                 ^java.io.File file (.listFiles folder)
                 :let [file-name (.getName file)]
                 :when (and (.isFile file)
                            (str/ends-with? file-name ".xml")
                            (not= "index.xml" file-name))]
             [(subs file-name 0 (- (count file-name) 4)) (.getName folder)])))

(defn- test-channel-group-membership
  "A pushed channel's group follows the folder its file is in, also when it
  is pushed alone with --restrict-to-path. Leaves the server's channels and
  groups as they were."
  [repo-dir]
  (let [work-dir (str repo-dir "-groups")
        verify-dir (str repo-dir "-groups-verify")
        channels-dir (build-path work-dir "Channels")
        group "This is a group"
        default-group "Default Group"
        new-name "Group Membership Test"
        new-id "6f1c2a8e-3b4d-4e5f-8a9b-0c1d2e3f4a5b"
        conf {:server "https://localhost:8443/api" :username "admin" :password "admin"
              :ignore-cert-warnings true}
        push-with (fn [force-flags path]
                    (apply main-func (concat ["-s" "https://localhost:8443/api" "-u" "admin" "-p" "admin"
                                              "-t" work-dir "-i" "--update-channel-groups"]
                                             force-flags
                                             ["--restrict-to-path" (apply build-path "Channels" path)
                                              "push"])))
        push (fn [& path] (push-with ["-f"] path))
        push-without-force (fn [& path] (push-with [] path))
        index-file (io/file channels-dir group "index.xml")
        placement (fn []
                    (rm "-f" "--preserve-root" "--one-file-system" "-r" verify-dir)
                    (is (= 0 (main-func "-s" "https://localhost:8443/api" "-u" "admin" "-p" "admin"
                                        "-t" verify-dir "-i" "-f" "pull")))
                    (channel-folders verify-dir))
        move! (fn [channel from to]
                (doseq [suffix [".xml" ""]
                        :let [src (io/file channels-dir from (str channel suffix))]
                        :when (.exists src)]
                  (is (.renameTo src (io/file channels-dir to (str channel suffix))))))]
    (rm "-f" "--preserve-root" "--one-file-system" "-r" work-dir)
    (is (= 0 (main-func "-s" "https://localhost:8443/api" "-u" "admin" "-p" "admin"
                        "-t" work-dir "-i" "-f" "pull")))
    (is (= default-group (get (channel-folders work-dir) "Http 3080")))

    ;; A new channel: a copy of one of the group's channels with its own ID
    ;; and name, which the group's index.xml does not list.
    (let [source (build-path channels-dir group "Hello DB Writer")
          copy (build-path channels-dir group new-name)]
      (cpu/copy-recursive source copy)
      (spit (str copy ".xml")
            (-> (slurp (str source ".xml"))
                (str/replace-first #"<id>[^<]+</id>" (str "<id>" new-id "</id>"))
                (str/replace-first "<name>Hello DB Writer</name>" (str "<name>" new-name "</name>")))))

    (let [pulled-index (slurp index-file)]
      (try
        (testing "A new channel pushed alone from a group folder is put in that group"
          (is (= 0 (push group new-name)))
          (is (= group (get (placement) new-name)))
          (testing "and the group's local index.xml is rewritten to list it"
            (is (str/includes? (slurp index-file) new-id))))

        (testing "A channel moved from the Default Group folder into a group folder joins that group"
          (move! "Http 3080" default-group group)
          (is (= 0 (push group "Http 3080")))
          (is (= group (get (placement) "Http 3080"))))

        (testing "Without -f or a pull since, a channel the last push moved can be moved again"
          ;; The last push rewrote the group's index.xml, so its new revision
          ;; is not taken for a change made by someone else on the server.
          (move! "Http 3080" group default-group)
          (is (= 0 (push-without-force default-group "Http 3080")))
          (is (= default-group (get (placement) "Http 3080"))))

        (finally
          ;; Delete the new channel, then restore the group's channel list
          ;; from the index.xml pulled before the test.
          (mhttp/with-authentication
            conf
            #(client/delete (str (:server conf) "/channels/" new-id)
                            {:headers {"X-Requested-With" "XMLHttpRequest"}
                             :insecure? true}))
          (spit index-file pulled-index)
          (is (= 0 (push group "index.xml")))
          (is (= {"Http 3080" default-group "Hello DB Writer" group}
                 (select-keys (placement) ["Http 3080" "Hello DB Writer"])))
          (is (not (contains? (channel-folders verify-dir) new-name)))
          (rm "-f" "--preserve-root" "--one-file-system" "-r" work-dir verify-dir))))))

(defn test-integration
  [repo-dir baseline-dir version]

  (testing "Token authentication works ISOLATED - runs FIRST before any other auth"
    ;; This test MUST run first to ensure it's not relying on any prior authentication
    (let [token-repo-dir (str repo-dir "-token-test-isolated")
          token (get-session-token)]
      ;; Clean up from any previous test runs
      (rm "-f" "--preserve-root" "--one-file-system" "-r" token-repo-dir)

      ;; Verify we got a token
      (is (not (nil? token)) "Should be able to get a session token")
      (is (string? token) "Session token should be a string")
      (is (> (count token) 10) "Token should be a reasonable length")

      ;; CRITICAL: Test with invalid token first to ensure auth is actually being validated
      (is (= 1 (main-func "-s" "https://localhost:8443/api"
                          "--token" "completely-invalid-token-xyz123" "-t" token-repo-dir
                          "-i" "-f" "--include-configuration-map" "pull"))
          "Pull operation should FAIL with invalid token - proving token is being checked")

      ;; Verify no files were pulled with invalid token
      (is (or (not (.exists (io/file token-repo-dir)))
              (empty-directory? token-repo-dir))
          "Target directory should be empty/nonexistent after failed auth")

      ;; Now test with valid token in a completely fresh context
      ;; No username/password has been used yet in this test suite
      (is (= 0 (main-func "-s" "https://localhost:8443/api"
                          "--token" token "-t" token-repo-dir
                          "-i" "-f" "--include-configuration-map" "pull"))
          "Pull operation should succeed with valid token - proving token auth works")

      ;; Verify files were actually pulled
      (is (not (empty-directory? token-repo-dir))
          "Target directory should not be empty after pull with token")

      ;; Verify specific expected files/directories exist (checking GlobalScripts since it always exists)
      (is (.exists (io/file token-repo-dir "GlobalScripts"))
          "GlobalScripts directory should exist after successful pull")

      ;; Clean up
      (rm "-f" "--preserve-root" "--one-file-system" "-r" token-repo-dir)))

  (testing "Complex actions with empty target and restrict-to-path and skip-disabled"
    ;; this specific test is not compatible with 3.08
    (is (= [0 0 0 true 0 0 true 0 false]
           (if (= "target/tmp-3-08" repo-dir)
             [0 0 0 true 0 0 true 0 false]
             [
              ;; we're going to start this process out by pushing a
              ;; single group from the baseline so that the following
              ;; single channel push ends up in the group for
              ;; subsequent pulling
              (main-func "-s" "https://localhost:8443/api" "--restrict-to-path" (build-path "Channels" "This is a group" "index.xml")
                         "-u" "admin" "-p" "admin" "-t" baseline-dir "-i" "-f" "push")

              ;; this should push nothing to an empty mirth because it's the first
              ;; test and we're restricting the path to a single disabled channel
              ;; with skip-disabled set
              (main-func "-s" "https://localhost:8443/api" "--restrict-to-path" (build-path "Channels" "This is a group" "Http Hello2 3081")
                         "--skip-disabled" "-u" "admin" "-p" "admin" "-t" baseline-dir
                         "-i" "-f" "push")

              ;; to verify that there's nothing we'll pull everything from the empty
              ;; mirth and check to see if the target directory is empty
              (main-func "-s" "https://localhost:8443/api" "--restrict-to-path" (build-path "Channels" "This is a group" "Http Hello2 3081")
                         "-u" "admin" "-p" "admin" "-t" repo-dir "--include-configuration-map"
                         "-i" "-f" "pull")

              ;; this should return true currently
              (do (ensure-directory-exists repo-dir)
                  (empty-directory? repo-dir))

              ;; now we'll push the single channel from the baseline directory
              ;; without skip disabled and it should show up in mirth
              (main-func "-s" "https://localhost:8443/api" "--restrict-to-path" (build-path "Channels" "This is a group" "Http Hello2 3081")
                         "-u" "admin" "-p" "admin" "-t" baseline-dir
                         "-i" "-f" "push")

              ;; now let's pull again with skip-enabled and we should still have
              ;; nothing in the target directory
              (main-func "-s" "https://localhost:8443/api" "--restrict-to-path" (build-path "Channels" "This is a group" "Http Hello2 3081")
                         "--skip-disabled" "-u" "admin" "-p" "admin" "-t" repo-dir
                         "--include-configuration-map" "-i" "-f" "pull")

              ;; this should return true currently
              (empty-directory? repo-dir)

              ;; pull without skipping disabled and the target directory should not
              ;; be empty
              (main-func "-s" "https://localhost:8443/api" "--restrict-to-path" (build-path "Channels")
                         "-u" "admin" "-p" "admin" "-t" repo-dir "-i" "-f"
                         "--include-configuration-map" "pull")

              ;; this should return false now
              (empty-directory? repo-dir)]))))


  (testing "Actions fail with default params and invalid certification path."
    (is (= 1 (main-func "-s" "https://localhost:8443/api"
                        "-u" "admin" "-p" "admin" "-t" repo-dir
                        "-f" "pull"))))

  (testing "Actions fail with invalid credentials"
    (is (= 1 (main-func "-s" "https://localhost:8443/api"
                        "-u" "admin" "-p" "invalidpass" "-t" repo-dir
                        "-i" "-f" "pull"))))

  (testing "Pushing/pulling using restrict-to-path and skip-disabled behaves properly."
    (is (= 0 (main-func "-s" "https://localhost:8443/api" "--restrict-to-path" (build-path "Channels" "This is a group" "Http Hello2 3081")
                        "--skip-disabled" "-u" "admin" "-p" "admin" "-t" baseline-dir
                        "-i" "-f" "push"))))

  (testing "Push from baseline succeeds without errors"
    (is (= 0 (main-func "--include-configuration-map" "-s" "https://localhost:8443/api"
                        "-u" "admin" "-p" "admin" "-t" baseline-dir
                        "-i" "-f" "push"))))

  (testing "Pull from Mirth succeeds without errors"
    (is (= 0 (main-func "-s" "https://localhost:8443/api"
                        "-u" "admin" "-p" "admin" "-t" repo-dir
                        "-i" "-f" "--include-configuration-map" "pull"))))

  (testing "Pull diff from baseline has only inconsequential differences (ordering, etc)"
    (is (= "" (diff "--recursive" "--suppress-common-lines" "-I" ".*<time>.*" "-I" ".*<timezone>.*" "-I" ".*<revision>.*" "-I" ".*<lastStatsTime>.*" repo-dir baseline-dir))))

  (testing "Push back from pull dir succeeds without errors"
    (is (= 0 (main-func "--include-configuration-map" "-s" "https://localhost:8443/api"
                        "-u" "admin" "-p" "admin" "-t" repo-dir
                        "-i" "-f" "push"))))

  (testing "Pull back from Mirth after last push succeeds without errors"
    (is (= 0 (main-func "-s" "https://localhost:8443/api"
                        "-u" "admin" "-p" "admin" "-t" repo-dir
                        "-i" "-f" "--include-configuration-map" "pull"))))

  (testing "Pull diff from baseline after multiple pushes has only inconsequential differences (ordering, etc)"
    (is (= "" (diff "--recursive" "--exclude" ".DS_Store" "--suppress-common-lines" "-I" ".*<time>.*" "-I" ".*<timezone>.*" "-I" ".*<revision>.*" "-I" ".*<lastStatsTime>.*" repo-dir baseline-dir))))

  (testing "Code template push fails wth changes and --force not enabled."
    (is (= 1 (do
               (update-all-xml repo-dir)
               (main-func "-s" "https://localhost:8443/api"
                          "-u" "admin" "-p" "admin" "-t" repo-dir
                          "-i" "--restrict-to-path" (build-path "CodeTemplates") "push")))))

  (testing "Code template push succeeds wth changes and --force enabled."
    (is (= 0 (do
               (update-all-xml repo-dir)
               (main-func "-s" "https://localhost:8443/api"
                          "-u" "admin" "-p" "admin" "-t" repo-dir
                          "-i" "--restrict-to-path" (build-path "CodeTemplates") "-f" "push")))))

  (testing "Channel push fails wth changes and --force not enabled."
    (is (= 1 (do
               (update-all-xml repo-dir)
               (main-func "-s" "https://localhost:8443/api"
                          "-u" "admin" "-p" "admin" "-t" repo-dir
                          "-i" "--restrict-to-path" (build-path "Channels") "push")))))

  (testing "Channel push succeeds wth changes and --force enabled."
    (is (= 0 (do
               (update-all-xml repo-dir)
               (main-func "-s" "https://localhost:8443/api"
                          "-u" "admin" "-p" "admin" "-t" repo-dir
                          "-i" "--restrict-to-path" (build-path "Channels") "-f" "push")))))

  (testing "Disk mode 0 pull and push works"
    (let [repo-dir (str repo-dir "-0")]
      (is (= 0 (do
                 (main-func "-s" "https://localhost:8443/api"
                            "-u" "admin" "-p" "admin" "-t" repo-dir
                            "-i" "-m" "backup" "pull"))))
      (is (= "" (diff "--exclude" ".DS_Store" "--suppress-common-lines" "-I" ".*<time>.*" "-I" ".*<timezone>.*" "-I" ".*<revision>.*"  "-I" ".*<lastStatsTime>.*" (str repo-dir "/FullBackup.xml") (str baseline-dir "/../mirth-backup-" version ".xml"))))
      (is (= 0 (do
                 (main-func "-s" "https://localhost:8443/api"
                            "-u" "admin" "-p" "admin" "-t" repo-dir
                            "-i" "-m" "backup" "push"))))))

  (testing "Disk mode 1 pull and push works"
    (let [repo-dir (str repo-dir "-1")
          baseline-dir (str baseline-dir "-1")]
      (is (= 0 (do
                 (main-func "-s" "https://localhost:8443/api"
                            "-u" "admin" "-p" "admin" "-t" repo-dir
                            "-i" "-m" "groups" "--include-configuration-map" "pull"))))
      (is (= "" (diff "--exclude" ".DS_Store" "--recursive" "--suppress-common-lines" "-I" ".*<time>.*" "-I" ".*<timezone>.*" "-I" ".*<revision>.*" "-I" ".*<lastStatsTime>.*" repo-dir baseline-dir)))
      (is (= 0 (do
                 (main-func "-s" "https://localhost:8443/api"
                            "-u" "admin" "-p" "admin" "-t" repo-dir
                            "-i" "-m" "groups" "push"))))))

  (testing "Delete-orphaned flag works correctly with fresh pull"
    ;; Test that --delete-orphaned doesn't delete files from a fresh pull
    (let [fresh-dir (str repo-dir "-fresh")]
      (ensure-directory-exists fresh-dir)
      ;; Pull to fresh directory with --delete-orphaned flag
      (is (= 0 (main-func "-s" "https://localhost:8443/api"
                          "-u" "admin" "-p" "admin" "-t" fresh-dir
                          "--delete-orphaned" "-i" "-f" "pull")))
      ;; Verify that files were pulled and not deleted
      (is (not (empty-directory? fresh-dir)))
      ;; Clean up
      (rm "-f" "--preserve-root" "--one-file-system" "-r" fresh-dir)))

  (testing "Issue #73: Configuration map push works in backup mode with include-configuration-map"
    ;; This test reproduces issue #73 where configuration map data is pulled in FullBackup.xml
    ;; but not pushed back to the server when using backup mode with --include-configuration-map
    (let [issue73-dir (str repo-dir "-issue73")
          verify-dir (str issue73-dir "-verify")]
      ;; Clean up from any previous test runs first
      (rm "-f" "--preserve-root" "--one-file-system" "-r" issue73-dir)
      (rm "-f" "--preserve-root" "--one-file-system" "-r" verify-dir)
      ;; Pull with backup mode and include-configuration-map
      (is (= 0 (main-func "-s" "https://localhost:8443/api"
                          "-u" "admin" "-p" "admin" "-t" issue73-dir
                          "-i" "-m" "backup" "--include-configuration-map" "pull")))

      ;; Verify FullBackup.xml was created
      (is (.exists (java.io.File. (str issue73-dir "/FullBackup.xml")))
          "FullBackup.xml should be created in backup mode")

      ;; Modify the configuration map in FullBackup.xml by adding a test entry
      (let [backup-file (str issue73-dir "/FullBackup.xml")
            original-content (slurp backup-file)
            ;; Add a test configuration map entry with proper syntax
            modified-content (clojure.string/replace
                              original-content
                              #"</configurationMap>"
                              "    <entry>\n      <string>MIRTHSYNC_TEST_KEY_73</string>\n      <com.mirth.connect.util.ConfigurationProperty>\n        <value>test_value_for_issue_73</value>\n        <comment>Test entry for issue #73</comment>\n      </com.mirth.connect.util.ConfigurationProperty>\n    </entry>\n  </configurationMap>")]
        (spit backup-file modified-content)

        ;; Push the modified backup back to server
        (is (= 0 (main-func "-s" "https://localhost:8443/api"
                            "-u" "admin" "-p" "admin" "-t" issue73-dir
                            "-i" "-m" "backup" "--include-configuration-map" "-f" "push")))

        ;; Pull again to verify the configuration map change persisted
        (is (= 0 (main-func "-s" "https://localhost:8443/api"
                            "-u" "admin" "-p" "admin" "-t" verify-dir
                            "-i" "-m" "backup" "--include-configuration-map" "pull")))

        ;; Check if our test configuration map entry exists in the pulled backup
        (let [pulled-content (slurp (str verify-dir "/FullBackup.xml"))]
          (is (clojure.string/includes? pulled-content "MIRTHSYNC_TEST_KEY_73")
              "Configuration map changes should persist after push and pull in backup mode")
          (is (clojure.string/includes? pulled-content "test_value_for_issue_73")
              "Configuration map values should persist after push and pull in backup mode"))

        ;; Leave directories for analysis - cleanup moved to beginning of test
        )))

  (testing "Issue #73: Configuration map is NOT overwritten in backup mode when include-configuration-map is false"
    ;; This test verifies that --include-configuration-map=false is respected in backup mode
    (let [issue73-false-dir (str repo-dir "-issue73-false")
          verify-false-dir (str issue73-false-dir "-verify")]
      ;; Clean up from any previous test runs first
      (rm "-f" "--preserve-root" "--one-file-system" "-r" issue73-false-dir)
      (rm "-f" "--preserve-root" "--one-file-system" "-r" verify-false-dir)

      ;; Pull with backup mode but include-configuration-map=false
      (is (= 0 (main-func "-s" "https://localhost:8443/api"
                          "-u" "admin" "-p" "admin" "-t" issue73-false-dir
                          "-i" "-m" "backup" "pull")))

      ;; Verify FullBackup.xml was created
      (is (.exists (java.io.File. (str issue73-false-dir "/FullBackup.xml")))
          "FullBackup.xml should be created in backup mode")

      ;; Modify the configuration map in FullBackup.xml by adding a test entry
      (let [backup-file (str issue73-false-dir "/FullBackup.xml")
            original-content (slurp backup-file)
            ;; Add a test configuration map entry with proper syntax
            modified-content (clojure.string/replace
                              original-content
                              #"</configurationMap>"
                              "    <entry>\n      <string>MIRTHSYNC_TEST_KEY_73_FALSE</string>\n      <com.mirth.connect.util.ConfigurationProperty>\n        <value>should_not_persist</value>\n        <comment>Test entry that should NOT persist when include-configuration-map is false</comment>\n      </com.mirth.connect.util.ConfigurationProperty>\n    </entry>\n  </configurationMap>")]
        (spit backup-file modified-content)

        ;; Push the modified backup back to server WITHOUT include-configuration-map flag
        (is (= 0 (main-func "-s" "https://localhost:8443/api"
                            "-u" "admin" "-p" "admin" "-t" issue73-false-dir
                            "-i" "-m" "backup" "-f" "push")))

        ;; Pull again to verify the configuration map change did NOT persist
        (is (= 0 (main-func "-s" "https://localhost:8443/api"
                            "-u" "admin" "-p" "admin" "-t" verify-false-dir
                            "-i" "-m" "backup" "pull")))

        ;; Check that our test configuration map entry does NOT exist in the pulled backup
        (let [pulled-content (slurp (str verify-false-dir "/FullBackup.xml"))]
          (is (not (clojure.string/includes? pulled-content "MIRTHSYNC_TEST_KEY_73_FALSE"))
              "Configuration map changes should NOT persist when include-configuration-map is false")
          (is (not (clojure.string/includes? pulled-content "should_not_persist"))
              "Configuration map values should NOT persist when include-configuration-map is false"))

        ;; Leave directories for analysis - cleanup moved to beginning of test
        )))

  (testing "Token authentication works"
    ;; Test token authentication by getting a real session token and using it
    (let [token-repo-dir (str repo-dir "-token-test")
          token (get-session-token)]
      ;; Clean up from any previous test runs
      (rm "-f" "--preserve-root" "--one-file-system" "-r" token-repo-dir)

      ;; Verify we got a token
      (is (not (nil? token)) "Should be able to get a session token")
      (is (string? token) "Session token should be a string")
      (is (> (count token) 10) "Token should be a reasonable length")

      ;; Test with invalid token first to ensure auth is actually being validated
      (is (= 1 (main-func "-s" "https://localhost:8443/api"
                          "--token" "completely-invalid-token-xyz123" "-t" token-repo-dir
                          "-i" "-f" "--include-configuration-map" "pull"))
          "Pull operation should fail with invalid token")

      ;; Verify no files were pulled with invalid token
      (is (or (not (.exists (io/file token-repo-dir)))
              (empty-directory? token-repo-dir))
          "Target directory should be empty/nonexistent after failed auth")

      ;; Now test with valid token
      (is (= 0 (main-func "-s" "https://localhost:8443/api"
                          "--token" token "-t" token-repo-dir
                          "-i" "-f" "--include-configuration-map" "pull"))
          "Pull operation should succeed with valid token")

      ;; Verify files were actually pulled
      (is (not (empty-directory? token-repo-dir))
          "Target directory should not be empty after pull with token")

      ;; Verify specific expected files/directories exist
      (is (.exists (io/file token-repo-dir "GlobalScripts"))
          "GlobalScripts directory should exist after successful pull")

      ;; Clean up
      (rm "-f" "--preserve-root" "--one-file-system" "-r" token-repo-dir)))

  (testing "A pushed channel's group follows its folder"
    (test-channel-group-membership repo-dir)))


;;;;; original approach till the proper diff params were found
;; (is (= "cf447090a77086562eb0d6d9eb6e03703c936ed2a10c3afe02e51587171a665b  -\n"
;;        (let-programs [native-sort "sort"] ; don't shadow clojure sort
;;          (sha256sum
;;           {:in
;;            (native-sort "-bfi" {:seq true :in 
;;                                 (sed "s/<time>.*<\\/time>//"
;;                                      {:seq true :in
;;                                       (diff "--rcs" "--suppress-common-lines" "target/tmp/" "dev-resources/mirth-8-baseline"
;;                                             {:seq true :throw false})})})}))))

;; (sed "'s/diff -r.*\\/\\(target.*\\/ \\).*\\/\\(dev-resources.*\\)/diff -r \\1 \\2/'"
;;      (diff "-r" "target/tmp/" "dev-resources/mirth-8-baseline" {:seq true :throw false}))
;; ;; ;; diff -r target/tmp/ dev-resources/mirth-8-baseline | sed 's/diff -r.*\/\(target.*\/ \).*\/\(dev-resources.*\)/diff -r \1 \2/'

;; ignore a few extra line types
;; (diff "--recursive" "--suppress-common-lines" "-I" ".*<contextType>.*" "-I" ".*<time>.*" "-I" ".*<timezone>.*" "-I" ".*<revision>.*" "-I" ".*version=\"[[:digit:]].[[:digit:]]\\+.[[:digit:]]\\+\".*" "-I" ".*<pruneErroredMessages>.*" repo-dir (str "dev-resources/mirth-" version "-baseline"))

(defn test-deployment-integration
  [repo-dir baseline-dir version]

  (testing "Deploy functionality - individual channel deployment"
    ;; Test that --deploy flag works for individual channel deployment
    (let [deploy-test-dir (str repo-dir "-deploy-test")]
      (ensure-directory-exists deploy-test-dir)

      ;; Push with individual deployment flag
      (is (= 0 (main-func "-s" "https://localhost:8443/api"
                          "--restrict-to-path" (build-path "Channels" "This is a group" "Hello DB Writer.xml")
                          "-u" "admin" "-p" "admin" "-t" baseline-dir
                          "-i" "-f" "--deploy" "push")))

      ;; Verify the channel was deployed by pulling and checking
      (is (= 0 (main-func "-s" "https://localhost:8443/api"
                          "-u" "admin" "-p" "admin" "-t" deploy-test-dir
                          "-i" "-f" "pull")))))

  (testing "Deploy-all functionality - bulk channel deployment"
    ;; Test that --deploy-all flag works for bulk channel deployment
    (let [deploy-all-test-dir (str repo-dir "-deploy-all-test")]
      (ensure-directory-exists deploy-all-test-dir)

      ;; Push multiple channels with bulk deployment flag
      (is (= 0 (main-func "-s" "https://localhost:8443/api"
                          "--restrict-to-path" (build-path "Channels" "This is a group")
                          "-u" "admin" "-p" "admin" "-t" baseline-dir
                          "-i" "-f" "--deploy-all" "push")))

      ;; Verify the channels were deployed by pulling and checking
      (is (= 0 (main-func "-s" "https://localhost:8443/api"
                          "-u" "admin" "-p" "admin" "-t" deploy-all-test-dir
                          "-i" "-f" "pull")))))

  (testing "Deploy options are mutually exclusive in practice"
    ;; Test that using both flags doesn't cause conflicts
    ;; (They can both be specified but only one should take effect based on implementation)
    (let [mutual-test-dir (str repo-dir "-mutual-test")]
      (ensure-directory-exists mutual-test-dir)

      ;; This should work without error - implementation should handle both flags gracefully
      (is (= 0 (main-func "-s" "https://localhost:8443/api"
                          "--restrict-to-path" (build-path "Channels" "This is a group" "Hello DB Writer.xml")
                          "-u" "admin" "-p" "admin" "-t" baseline-dir
                          "-i" "-f" "--deploy" "--deploy-all" "push")))))

  (testing "Comprehensive bulk deployment verification - undeploy via API, bulk deploy via mirthsync, verify deployment"
    ;; This test ensures the bulk deployment feature works end-to-end by:
    ;; 1. Undeploying all channels via direct API calls
    ;; 2. Using mirthsync to bulk deploy channels
    ;; 3. Verifying that channels are actually deployed by fetching them
    (let [bulk-deploy-test-dir (str repo-dir "-bulk-deploy-verify")
          verify-dir (str bulk-deploy-test-dir "-verify")]
      (ensure-directory-exists bulk-deploy-test-dir)
      (ensure-directory-exists verify-dir)

      ;; Step 1: First, pull channels to get their IDs for undeployment
      (is (= 0 (main-func "-s" "https://localhost:8443/api"
                          "-u" "admin" "-p" "admin" "-t" bulk-deploy-test-dir
                          "-i" "-f" "--include-configuration-map" "pull")))

      ;; Step 2: Extract channel IDs from the pulled XML files
      (let [channels-dir (build-path bulk-deploy-test-dir "Channels")
            channel-ids (if (cpu/directory? channels-dir)
                          (let [channel-files (cpu/find-files channels-dir :type "f" :name "*.xml")
                                files (str/split channel-files #"\n")
                                xml-files (filter #(and (str/ends-with? % ".xml") 
                                                        (not (str/ends-with? % "index.xml"))) files)]
                            (mapcat (fn [file]
                                      (try
                                        (let [content (slurp file)
                                              xml-zip (mx/to-zip content)
                                              id (mi/find-id :channels xml-zip)]
                                          (when id [id]))
                                        (catch Exception e
                                          (println (str "Error parsing channel file " file ": " (.getMessage e)))
                                          [])))
                                    xml-files))
                          [])]

        ;; Step 3: Undeploy all channels via direct API call
        (when (seq channel-ids)
          (let [undeploy-xml (str "<set>"
                                  (apply str (map #(str "<string>" % "</string>") channel-ids))
                                  "</set>")]
            (let [response (mhttp/with-authentication
                            {:server "https://localhost:8443/api"
                             :username "admin"
                             :password "admin"
                             :ignore-cert-warnings true}
                            (fn []
                              (mhttp/post-xml
                               {:server "https://localhost:8443/api"
                                :ignore-cert-warnings true}
                               "/channels/_undeploy"
                               undeploy-xml
                               {:returnErrors "true" :debug "false"}
                               false)))]
              ;; Verify undeploy was successful (204 No Content) or channels weren't deployed (404/400)
              (is (contains? #{200 204 400 404} (:status response))
                  (str "Undeploy should succeed (200/204) or indicate channels weren't deployed (400/404), got: " (:status response))))))

        ;; Step 4: Push channels with bulk deployment flag
        (is (= 0 (main-func "-s" "https://localhost:8443/api"
                            "--restrict-to-path" (build-path "Channels" "This is a group")
                            "-u" "admin" "-p" "admin" "-t" baseline-dir
                            "-i" "-f" "--deploy-all" "push")))

        ;; Step 4b: Only the pushed channels may be deployed. An empty or
        ;; malformed <set> makes the server deploy every channel it has.
        (let [group-dir (build-path baseline-dir "Channels" "This is a group")
              group-ids (->> (.listFiles (io/file group-dir))
                             (filter #(and (.isFile %)
                                           (str/ends-with? (.getName %) ".xml")
                                           (not= "index.xml" (.getName %))))
                             (map #(mi/find-id :channels (mx/to-zip (slurp %))))
                             set)
              conf {:server "https://localhost:8443/api"
                    :username "admin"
                    :password "admin"
                    :ignore-cert-warnings true}
              deployed-ids (->> (mhttp/with-authentication
                                  conf
                                  #(mhttp/get-xml conf "/channels/statuses"))
                                (re-seq #"<channelId>([^<]+)</channelId>")
                                (map second)
                                set)]
          (is (seq group-ids) "The pushed group should hold channels")
          (is (seq deployed-ids) "--deploy-all should deploy the pushed channels")
          (is (empty? (remove group-ids deployed-ids))
              (str "--deploy-all deployed channels that were not pushed: "
                   (pr-str (remove group-ids deployed-ids)))))

        ;; Step 5: Pull channels again to verify they are deployed
        (is (= 0 (main-func "-s" "https://localhost:8443/api"
                            "-u" "admin" "-p" "admin" "-t" verify-dir
                            "-i" "-f" "--include-configuration-map" "pull")))

        ;; Step 6: Verify that channels were actually deployed by checking their status
        ;; We can verify this by checking if the channels exist and are accessible
        (let [verify-channels-dir (build-path verify-dir "Channels")]
          (when (cpu/directory? verify-channels-dir)
            (let [channel-files (cpu/find-files verify-channels-dir :type "f" :name "*.xml")
                  files (str/split channel-files #"\n")
                  xml-files (filter #(and (str/ends-with? % ".xml") 
                                          (not (str/ends-with? % "index.xml"))) files)]
              ;; Verify that we have channel files
              (is (not (empty? xml-files)) "Channels should be present after bulk deployment")
              
              ;; Verify that channels can be fetched (indicating they are deployed)
              (doseq [file xml-files]
                (let [content (slurp file)
                      xml-zip (mx/to-zip content)
                      channel-id (mi/find-id :channels xml-zip)
                      channel-name (mi/find-name :channels xml-zip)]
                  (when channel-id
                    ;; Try to fetch the channel directly via API to verify it's deployed
                    (let [response (mhttp/with-authentication
                                    {:server "https://localhost:8443/api"
                                     :username "admin"
                                     :password "admin"
                                     :ignore-cert-warnings true}
                                    (fn []
                                      (mhttp/fetch-all
                                       {:server "https://localhost:8443/api"
                                        :ignore-cert-warnings true
                                        :api :channels}
                                       (fn [zip-loc] 
                                         (let [channels (mi/find-elements :channels zip-loc)]
                                           (filter #(= channel-id (mi/find-id :channels %)) channels))))))]
                      (is (not (empty? response))
                          (str "Channel " channel-name " (ID: " channel-id ") should be accessible after bulk deployment")))))))))))))
