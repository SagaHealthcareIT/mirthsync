(ns mirthsync.xml11-control-chars-test
  "Issue #76: a script holding a control character that XML 1.0 forbids,
  which the server sends as a character reference such as &#x17;."
  (:require [clojure.data.xml :as cdx]
            [clojure.data.zip.xml :as cdzx]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.zip :as cz]
            [mirthsync.actions :as actions]
            [mirthsync.apis]
            [mirthsync.interfaces :as mi]
            [mirthsync.xml :as mx])
  (:import java.nio.file.Files
           java.nio.file.attribute.FileAttribute))

(defn- channel
  "A minimal channel as the server returns it, with the preprocessing
  script and the description given as already escaped xml text."
  [script description]
  (str "<channel version=\"26.9.0\">"
       "<id>11111111-2222-3333-4444-555555555555</id>"
       "<name>xml11 test</name>"
       "<description>" description "</description>"
       "<preprocessingScript>" script "</preprocessingScript>"
       "<postprocessingScript>return;</postprocessingScript>"
       "</channel>"))

(def control-channel
  (channel "var sep = '&#x17;';\nvar soh = '&#1;'; var us = '&#x1F;'; // café"
           "unit &#x1f; separator"))

(def plain-channel
  (channel "var sep = '|';&#xd;\n// café &amp; &lt;b&gt;" "plain"))

(def control-script
  "var sep = '\u0017';\nvar soh = '\u0001'; var us = '\u001F'; // café")

(defn- text-of [xml-str tag]
  (cdzx/xml1-> (mx/to-zip xml-str) tag cdzx/text))

(defn- raw-text-of
  "The text of tag with no whitespace handling, as loc-text reads it."
  [xml-str tag]
  (apply str (cz/node (cdzx/xml1-> (mx/to-zip xml-str) tag cz/down))))

(deftest parse-control-character-references
  (testing "XML 1.0 alone rejects the reference"
    (is (thrown? Exception (doall (tree-seq :content :content (cdx/parse-str control-channel))))))
  (testing "The script keeps every control character"
    (is (= control-script (raw-text-of control-channel :preprocessingScript)))
    (is (= "unit \u001F separator" (text-of control-channel :description))))
  (testing "Decimal references and an existing declaration"
    (is (= "a\u0017b\u001Fc"
           (text-of "<?xml version=\"1.0\" encoding=\"UTF-8\"?><channel><name>a&#23;b&#31;c</name></channel>"
                    :name))))
  (testing "NEL, LINE SEPARATOR and C1 characters are not turned into line feeds"
    (is (= "a\u0017b\u0085c\u2028d\u0090e"
           (text-of "<channel><name>a&#x17;b\u0085c\u2028d\u0090e</name></channel>" :name))))
  (testing "Escaped text that only looks like a reference is left alone"
    (is (= "&#x17;" (text-of "<channel><name>&amp;#x17;</name></channel>" :name)))))

(deftest write-control-characters-as-references
  (let [node (cz/node (mx/to-zip control-channel))
        written (mx/indent-str node)]
    (testing "Written as XML 1.1 with references, never raw control characters"
      (is (str/starts-with? written "<?xml version=\"1.1\" encoding=\"UTF-8\"?>"))
      (is (not (re-find #"[\x{1}-\x{8}\x{B}\x{C}\x{E}-\x{1F}]" written)))
      (is (str/includes? written "&#23;"))
      (is (str/includes? written "&#1;"))
      (is (str/includes? written "&#31;")))
    (testing "Reads back to the same element"
      (is (= node (cz/node (mx/to-zip written))))
      (is (= written (mx/indent-str (cz/node (mx/to-zip written))))))
    (testing "Apart from the declaration and the reference, the output matches XML 1.0"
      (is (= (cdx/indent-str (cz/node (mx/to-zip plain-channel)))
             (-> (mx/indent-str (cz/node (mx/to-zip (str/replace plain-channel "'|'" "'&#x17;'"))))
                 (str/replace "&#23;" "|")
                 (str/replace-first "version=\"1.1\"" "version=\"1.0\""))))))
  (testing "NEL and LINE SEPARATOR survive a write and read"
    (let [node (cdx/element :channel {} (cdx/element :name {} "a\u0017b\u0085c\u2028d"))]
      (is (= node (cz/node (mx/to-zip (mx/indent-str node))))))))

(deftest plain-channel-unchanged
  (let [node (cz/node (mx/to-zip plain-channel))]
    (is (= (cdx/parse-str plain-channel) node))
    (is (= (cdx/indent-str node) (mx/indent-str node)))
    (is (str/starts-with? (mx/indent-str node) "<?xml version=\"1.0\""))
    (is (= (cdx/indent-str node) (mx/request-str node)))))

(deftest request-body-declares-xml-1-0
  ;; The server rejects an XML 1.1 declaration but reads the references.
  (let [node (cz/node (mx/to-zip control-channel))
        body (mx/request-str node)]
    (is (str/starts-with? body "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"))
    (is (= (subs (mx/indent-str node) (count "<?xml version=\"1.1\" encoding=\"UTF-8\"?>"))
           (subs body (count "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"))))
    (is (= node (cz/node (mx/to-zip body))))))

(deftest pull-and-push-round-trip
  (let [target (.toFile (Files/createTempDirectory "mirthsync-xml11-test" (make-array FileAttribute 0)))
        main-file (io/file target "xml11 test.xml")
        server-node (cz/node (mx/to-zip control-channel))]
    (try
      ;; pull: split the channel into its xml file and script files
      (doseq [[path content] (mi/deconstruct-node {:api :channels :disk-mode "code"}
                                                  (str main-file)
                                                  (mx/to-zip control-channel))]
        (io/make-parents path)
        (spit path content))
      (testing "The script file holds the script text unchanged"
        (is (= control-script
               (slurp (io/file target "xml11 test" "PreprocessingScript.js")))))
      (testing "The channel file holds references, not raw control characters"
        (let [xml-file (slurp main-file)]
          (is (str/includes? xml-file "&#31;"))
          (is (not (re-find #"[\x{1}-\x{8}\x{B}\x{C}\x{E}-\x{1F}]" xml-file)))))
      (testing "push: the reassembled channel is what the server sent"
        (let [pushed (cz/node (actions/expand-filerefs main-file (mx/to-zip (slurp main-file))))
              body (mx/request-str pushed)]
          (is (= server-node pushed))
          (is (not (re-find #"[\x{1}-\x{8}\x{B}\x{C}\x{E}-\x{1F}]" body)))
          (is (= server-node (cz/node (mx/to-zip body))))))
      (finally
        (doseq [^java.io.File f (reverse (file-seq target))]
          (.delete f))))))
