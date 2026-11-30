(ns mirthsync.control-chars-test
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
       "<name>control char test</name>"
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

(def ^:private restricted-raw #"[\x{0}-\x{8}\x{B}\x{C}\x{E}-\x{1F}]")

(deftest parse-control-character-references
  (testing "XML 1.0 alone rejects the reference"
    (is (thrown? Exception (doall (tree-seq :content :content (cdx/parse-str control-channel))))))
  (testing "The script keeps every control character"
    (is (= control-script (raw-text-of control-channel :preprocessingScript)))
    (is (= "unit \u001F separator" (text-of control-channel :description))))
  (testing "Decimal references, leading zeros and an existing declaration"
    (is (= "a\u0017b\u001Fc\u0001d"
           (text-of "<?xml version=\"1.0\" encoding=\"UTF-8\"?><channel><name>a&#23;b&#031;c&#x0001;d</name></channel>"
                    :name))))
  (testing "Tab, line feed and carriage return references are not touched"
    (is (= "a\u0017\tb" (raw-text-of "<channel><name>a&#x17;&#9;b</name></channel>" :name))))
  (testing "NEL, LINE SEPARATOR and C1 characters keep their value"
    (is (= "a\u0017b\u0085c\u2028d\u0090e"
           (text-of "<channel><name>a&#x17;b\u0085c\u2028d\u0090e</name></channel>" :name))))
  (testing "Escaped text that only looks like a reference is left alone"
    (is (= "&#x17;" (text-of "<channel><name>&amp;#x17;</name></channel>" :name)))
    (is (= "&#x17; \u0017" (raw-text-of "<channel><name><![CDATA[&#x17;]]> &#x17;</name></channel>" :name))))
  (testing "Attribute values"
    (is (= "a\u0017b" (-> (mx/parse-str "<channel note=\"a&#x17;b\"/>") :attrs :note))))
  (testing "A raw control character is still rejected"
    (is (thrown? Exception (doall (tree-seq :content :content (mx/parse-str "<a>\u0017&#x17;</a>")))))))

(deftest nul-is-kept
  ;; The server writes NUL as &#x0; and reads it back.
  (doseq [[xml expected] [["<a>x&#x0;y</a>" "x\u0000y"]
                          ["<a>&#0;&#x00;&#000;</a>" "\u0000\u0000\u0000"]
                          ["<a>&#x0;&#9;&#x09;&#10;&#010;&#x0a;z</a>" "\u0000\t\t\n\n\nz"]]]
    (testing xml
      (is (= expected (apply str (:content (mx/parse-str xml)))))))
  (let [node (cdx/element :a {:n "p\u0000"} "x\u0000y\uE000z")
        written (mx/indent-str node)]
    (is (str/includes? written "x&#x0;y"))
    (is (not (str/includes? written "\u0000")))
    (is (= node (mx/parse-str written)))))

(deftest stand-in-characters-are-refused-next-to-control-characters
  ;; The stand-ins are the noncharacters U+FDD0 to U+FDEF.
  (testing "Reading"
    (doseq [xml ["<a>\uFDE7&#x17;</a>"
                 "<a>&#xFDE7;&#x17;</a>"
                 "<a>&#64976;|&#x0;</a>"
                 "<a>&#x0fdef;&#x17;</a>"
                 "<a n=\"&#xFDD1;\">&#x17;</a>"
                 "<a><![CDATA[\uFDD0]]>&#x17;</a>"]]
      (testing xml
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"noncharacter"
                              (mx/parse-str xml))))))
  (testing "Writing"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"noncharacter"
                          (mx/indent-str (cdx/element :a {} "x\u0017y\uFDE7"))))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"noncharacter"
                          (mx/indent-str (cdx/element :a {:n "\uFDD0"} "x\u0017")))))
  (testing "Private use characters and the neighbouring code points are fine"
    (doseq [[xml expected] [["<a>&#xE000;\uE017&#57375;\uF8FF&#xFDCF;\uFDF0&#64975;&#x17;</a>"
                             "\uE000\uE017\uE01F\uF8FF\uFDCF\uFDF0\uFDCF\u0017"]]]
      (is (= expected (apply str (:content (mx/parse-str xml)))))
      (is (= (mx/parse-str xml) (mx/parse-str (mx/indent-str (mx/parse-str xml)))))))
  (testing "A reference that is only text inside CDATA does not count as a control character"
    (is (= "\uFDE7&#x17;" (apply str (:content (mx/parse-str "<a>\uFDE7<![CDATA[&#x17;]]></a>")))))))

(deftest write-control-characters-as-references
  (let [node (cz/node (mx/to-zip control-channel))
        written (mx/indent-str node)]
    (testing "Written with references the way the server writes them, never raw"
      (is (str/starts-with? written "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"))
      (is (not (re-find restricted-raw written)))
      (is (str/includes? written "&#x17;"))
      (is (str/includes? written "&#x1;"))
      (is (str/includes? written "&#x1f;"))
      (is (not (re-find #"[\x{FDD0}-\x{FDEF}]" written)) "no stand-in is left behind"))
    (testing "Reads back to the same element"
      (is (= node (cz/node (mx/to-zip written))))
      (is (= written (mx/indent-str (cz/node (mx/to-zip written))))))
    (testing "Apart from the reference, the output matches the plain output"
      (is (= (cdx/indent-str (cz/node (mx/to-zip plain-channel)))
             (-> (mx/indent-str (cz/node (mx/to-zip (str/replace plain-channel "'|'" "'&#x17;'"))))
                 (str/replace "&#x17;" "|"))))))
  (testing "Attribute values, NEL, LINE SEPARATOR and private use characters survive a write and read"
    (let [node (cdx/element :channel {:note "n\u0017\uE020"}
                            (cdx/element :name {} "a\u0017b\u0085c\u2028d\uE001e\uF8FFf"))]
      (is (= node (cz/node (mx/to-zip (mx/indent-str node))))))))

(deftest plain-channel-unchanged
  (let [node (cz/node (mx/to-zip plain-channel))]
    (is (= (cdx/parse-str plain-channel) node))
    (is (= (cdx/indent-str node) (mx/indent-str node)))
    (is (str/starts-with? (mx/indent-str node) "<?xml version=\"1.0\"")))
  (testing "Private use characters are untouched when no control character is present"
    (let [xml "<channel><name>x\uE017y\uE020z</name></channel>"
          node (cz/node (mx/to-zip xml))]
      (is (= (cdx/parse-str xml) node))
      (is (= (cdx/indent-str node) (mx/indent-str node))))))

(defn- script-text
  "JavaScript-like text of at least n characters, full of the brackets
  and astral characters that the JDK's XML 1.1 parser corrupts at its
  8192 character buffer boundaries."
  [n seed]
  (let [lines ["var pid = msg['PID']['PID.3']['PID.3.1'].toString();"
               "if (a[i] < b[j] && c[k] > 0) { logger.info(\"x]]y\"); } // \uD83D\uDE00 café"
               "channelMap.put('k', list[0][1]);"]]
    (loop [acc (StringBuilder.) i seed]
      (if (>= (.length acc) n)
        (str acc)
        (recur (.append acc (str (subs "          " 0 (mod i 7)) (nth lines (mod i 3)) "\n"))
               (inc i))))))

(deftest large-documents-keep-every-character
  ;; Documents far larger than the parser's read buffer, with the text
  ;; shifted one character at a time so every alignment is exercised.
  (doseq [shift (range 0 64)]
    (let [script (str (subs "0123456789012345678901234567890123456789012345678901234567890123" 0 shift)
                      (script-text 20000 shift)
                      "\u0017 end")
          node (cdx/element :channel {}
                            (cdx/element :id {} "id")
                            (cdx/element :preprocessingScript {} script)
                            (cdx/element :postprocessingScript {} (script-text 9000 (inc shift))))
          written (mx/indent-str node)
          plain-node (cdx/element :channel {}
                                  (cdx/element :id {} "id")
                                  (cdx/element :preprocessingScript {} (str/replace script "\u0017" "|"))
                                  (cdx/element :postprocessingScript {} (script-text 9000 (inc shift))))]
      (is (= (cdx/indent-str plain-node) (str/replace written "&#x17;" "|"))
          (str "written output matches the plain output, shift " shift))
      (is (= script
             (apply str (:content (first (filter #(= :preprocessingScript (:tag %))
                                                 (:content (mx/parse-str written)))))))
          (str "script reads back unchanged, shift " shift)))))

(deftest reviewer-reported-corruption-case
  ;; This exact input came back as "b]\n bz" from the XML 1.1 parser.
  (let [text (str (apply str (repeat 8211 "a")) "\n b]z\u0017")]
    (is (= text (apply str (:content (mx/parse-str (str "<a>" (apply str (repeat 8211 "a")) "\n b]z&#x17;</a>"))))))))

(deftest pull-and-push-round-trip
  (let [target (.toFile (Files/createTempDirectory "mirthsync-control-chars-test" (make-array FileAttribute 0)))
        main-file (io/file target "control char test.xml")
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
               (slurp (io/file target "control char test" "PreprocessingScript.js")))))
      (testing "The channel file holds references, not raw control characters"
        (let [xml-file (slurp main-file)]
          (is (str/includes? xml-file "&#x1f;"))
          (is (not (re-find #"[\x{1}-\x{8}\x{B}\x{C}\x{E}-\x{1F}]" xml-file)))))
      (testing "push: the reassembled channel is what the server sent"
        (let [pushed (cz/node (actions/expand-filerefs main-file (mx/to-zip (slurp main-file))))
              body (mx/indent-str pushed)]
          (is (= server-node pushed))
          (is (not (re-find #"[\x{1}-\x{8}\x{B}\x{C}\x{E}-\x{1F}]" body)))
          (is (= server-node (cz/node (mx/to-zip body))))))
      (finally
        (doseq [^java.io.File f (reverse (file-seq target))]
          (.delete f))))))
