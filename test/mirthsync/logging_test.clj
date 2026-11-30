(ns mirthsync.logging-test
  (:require [clojure.test :refer :all]
            [mirthsync.logging :as log]))

(deftest redact-secrets-masks-credentials
  (testing "The password and the token are masked, everything else is kept"
    (is (= {:server "https://localhost:8443/api" :username "admin" :password "***"}
           (log/redact-secrets {:server "https://localhost:8443/api" :username "admin" :password "example-secret"})))
    (is (= {:token "***" :target "dir"}
           (log/redact-secrets {:token "example-token" :target "dir"}))))
  (testing "An absent or nil credential is left as it is"
    (is (= {:username "admin" :password nil}
           (log/redact-secrets {:username "admin" :password nil})))
    (is (= {:target "dir"} (log/redact-secrets {:target "dir"}))))
  (testing "A value that is not a map is returned unchanged"
    (is (nil? (log/redact-secrets nil)))
    (is (= "text" (log/redact-secrets "text")))))
