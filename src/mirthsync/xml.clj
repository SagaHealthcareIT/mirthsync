(ns mirthsync.xml
  (:require [clojure.data.xml :as xml]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.zip :as cz]
            [clojure.data.zip.xml :as cdzx]
            [mirthsync.logging :as log]
            [mirthsync.interfaces :as mi])
  (:import java.io.File))

;; XML 1.0 forbids the C0 control characters other than tab, LF and CR,
;; even as character references, but Mirth serializes a script holding
;; one (for example U+0017) as &#x17; and reads the same back. The JDK's
;; XML 1.0 parser rejects such a document. Its XML 1.1 parser accepts it
;; but corrupts text near its read-buffer boundaries, so it is not used.
;;
;; Instead each forbidden character goes through the XML 1.0 parser and
;; writer as a stand-in: U+FDD0 plus its code point. U+FDD0 to U+FDEF
;; are noncharacters, which Unicode reserves for a program's internal
;; use and which should not occur in real text. A document that holds
;; both a forbidden character and one of those noncharacters is refused,
;; because the two could not be told apart afterwards. Documents and
;; elements without forbidden characters never take this path.

(def ^:private restricted-ref-pattern
  "Matches a character reference to a control character that XML 1.0
  forbids. The code point is in group 1 (hex) or group 2 (decimal)."
  "&#(?:x0*([0-8bBcCeEfF]|1[0-9a-fA-F])|0*([0-8]|1[124-9]|2[0-9]|3[01]));")

(def ^:private restricted-char-ref (re-pattern restricted-ref-pattern))

(def ^:private document-token
  "A CDATA section, comment or processing instruction, or a forbidden
  reference outside of them. The first three are matched whole so that
  reference-like text inside them is left alone."
  (re-pattern (str "(?s)(<!\\[CDATA\\[.*?\\]\\]>|<!--.*?-->|<\\?.*?\\?>)|"
                   restricted-ref-pattern)))

(def ^:private restricted-char
  "A raw control character that XML 1.0 forbids."
  #"[\x{0}-\x{8}\x{B}\x{C}\x{E}-\x{1F}]")

(def ^:private stand-in-base 0xFDD0)
(def ^:private stand-in-char #"[\x{FDD0}-\x{FDEF}]")
(def ^:private char-ref #"&#(?:x0*([0-9a-fA-F]{1,8})|0*([0-9]{1,10}));")

(defn- code-point
  [hex decimal]
  (if hex (Long/parseLong hex 16) (Long/parseLong decimal)))

(defn- stand-in
  [code-point]
  (str (char (+ stand-in-base code-point))))

(defn- stand-in-conflict
  []
  (ex-info (str "This XML holds a control character that XML 1.0 forbids together with a"
                " Unicode noncharacter between U+FDD0 and U+FDEF. mirthSync cannot"
                " process the two in one document.")
           {}))

(defn- encode-text
  "Swaps the forbidden characters in parsed text for their stand-ins."
  [^String text]
  (when (re-find stand-in-char text)
    (throw (stand-in-conflict)))
  (str/replace text restricted-char #(stand-in (int (.charAt ^String % 0)))))

(defn- decode-text
  [^String text]
  (str/replace text stand-in-char
               #(str (char (- (int (.charAt ^String % 0)) stand-in-base)))))

(defn- encode-document
  "Returns the xml string with every reference to a forbidden character
  swapped for its stand-in."
  [^String x]
  (str/replace x document-token
               (fn [[token opaque hex decimal]]
                 (if opaque
                   token
                   (stand-in (code-point hex decimal))))))

(defn- holds-stand-in?
  "True when the xml string holds one of the stand-in characters, raw or
  as a reference."
  [^String x]
  (boolean
   (or (re-find stand-in-char x)
       (some (fn [[_ hex decimal]]
               (<= stand-in-base (code-point hex decimal) (+ stand-in-base 0x1F)))
             (re-seq char-ref x)))))

(defn- map-text
  "Applies f to every text node and attribute value of the parsed node,
  keeping the lazy content lazy. Only strings and elements are handled,
  which is all the parser returns and all this project builds."
  [f node]
  (cond
    (string? node) (f node)
    (and (map? node) (contains? node :tag))
    (-> node
        (assoc :attrs (reduce-kv (fn [m k v] (assoc m k (if (string? v) (f v) v)))
                                 (empty (:attrs node))
                                 (:attrs node)))
        (assoc :content (map #(map-text f %) (:content node))))
    :else node))

(defn parse-str
  "Parses a string of xml. A document holding references to control
  characters that XML 1.0 forbids is parsed with those characters swapped
  for stand-ins, which are swapped back in the parsed tree."
  [^String x]
  (let [encoded (if (re-find restricted-char-ref x) (encode-document x) x)]
    (if (= encoded x)
      (xml/parse-str x)
      (do
        (when (holds-stand-in? x)
          (throw (stand-in-conflict)))
        (map-text decode-text (xml/parse-str encoded))))))

(defn- has-restricted-char?
  [node]
  (if (string? node)
    (boolean (re-find restricted-char node))
    (boolean (or (some has-restricted-char? (vals (:attrs node)))
                 (some has-restricted-char? (:content node))))))

(def ^:private astral-char-ref
  "A character reference to a code point above U+FFFF."
  #"&#(?:x([0-9a-fA-F]{5,6})|([0-9]{5,7}));")

(defn- astral-refs->chars
  "The JDK's serializer writes a character above U+FFFF, such as an
  emoji, as a decimal character reference. That is valid XML, but the
  Mirth server keeps only the low 16 bits of such a reference and stores
  a different character. This puts the character itself back, which the
  server stores correctly and which is also what it sends."
  [^String s]
  (str/replace s astral-char-ref
               (fn [[reference hex decimal]]
                 (let [cp (code-point hex decimal)]
                   (if (<= 0x10000 cp 0x10FFFF)
                     (String. (Character/toChars cp))
                     reference)))))

(defn indent-str
  "Indents the xml element as clojure.data.xml/indent-str does, except
  that characters above U+FFFF are written as themselves rather than as
  character references. In an element holding control characters that
  XML 1.0 forbids, those characters are written as character references
  (for example &#x17;), the way the server writes them. parse-str reads
  them back unchanged. The same string serves as a request body."
  [e]
  (astral-refs->chars
   (if-not (has-restricted-char? e)
     (xml/indent-str e)
     (str/replace (xml/indent-str (map-text encode-text e))
                  stand-in-char
                  #(format "&#x%x;" (- (int (.charAt ^String % 0)) stand-in-base))))))

(defn to-zip
  "Takes a string of xml and returns an xml zipper"
  [x]
  (cz/xml-zip (parse-str x)))

(defn add-update-child
  "Adds or updates (by ID) an child element within the supplied root. Assumes that
  the typical mirth xml structure is present with a root collection element
  and an ID element within the child."
  [root-loc child-loc]
  (let [collection-keyword (:tag (cz/node root-loc))
        node-element-keyword (:tag (cz/node child-loc))
        id (cdzx/xml1-> child-loc :id cdzx/text)
        found-id-loc (cdzx/xml1-> root-loc
                                collection-keyword
                                node-element-keyword
                                :id
                                (cdzx/text= id))]
    (if found-id-loc
      (cz/up (cz/replace (cz/up found-id-loc) (cz/node child-loc)))
      (cz/append-child root-loc (cz/node child-loc)))))

(def ^:private unordered-paths
  "Tag paths of elements whose children Mirth holds in a HashSet or HashMap.
  Their serialized order depends on hashing (for enums it changes on every
  server restart), so they are sorted to keep pulls stable. A path matches
  when it equals the tail of an element's tag path, which starts with ::root
  so that a path can be anchored to the root element. Only add paths for
  Set or Map fields. Lists, where order is meaningful (destinationConnectors,
  filter and transformer elements, metaDataColumns, resources, ...), must
  never be added here, unless the server fills the List from a database query
  with no ORDER BY and saves each item by id on restore. An element serialized with an ordered class, such as
  class=\"linked-hash-map\", is never sorted even when its path matches."
  [;; The standalone configuration map and global scripts files
   [::root :map]
   ;; CodeTemplateContextSet (enum set)
   [:contextSet :delegate]
   ;; CodeTemplateLibrary
   [:codeTemplateLibrary :enabledChannelIds]
   [:codeTemplateLibrary :disabledChannelIds]
   ;; ChannelExportData
   [:exportData :dependentIds]
   [:exportData :dependencyIds]
   ;; ChannelTag
   [:channelTag :channelIds]
   ;; ConnectorProperties
   [:sourceConnector :properties :pluginProperties]
   [:connector :properties :pluginProperties]
   ;; AttachmentHandlerProperties
   [:attachmentProperties :properties]
   ;; AlertChannels, AlertConnectors and DefaultTrigger
   [:alertChannels :enabledChannels]
   [:alertChannels :disabledChannels]
   [:alertChannels :partialChannels]
   [:partialChannels :entry :alertConnectors :enabledConnectors]
   [:partialChannels :entry :alertConnectors :disabledConnectors]
   [:trigger :errorEventTypes]
   ;; ServerConfiguration. alerts is a List, but it comes from a query with
   ;; no ORDER BY, so its order follows database insertion order.
   [:serverConfiguration :alerts]
   [:serverConfiguration :channelTags]
   [:serverConfiguration :channelDependencies]
   [:serverConfiguration :globalScripts]
   [:serverConfiguration :configurationMap]
   [:serverConfiguration :pluginProperties]
   [:serverConfiguration :pluginProperties :entry :properties]])

(defn- unordered-path?
  [path]
  (some (fn [suffix]
          (let [offset (- (count path) (count suffix))]
            (and (not (neg? offset))
                 (= suffix (subvec path offset)))))
        unordered-paths))

(def ^:private unordered-classes
  "XStream class attribute values of hash-ordered collections. A missing
  class attribute means the field's default Set or Map implementation."
  #{nil "set" "map"})

(defn- element?
  [node]
  (instance? clojure.data.xml.Element node))

(defn- first-text
  "Returns the first text found in a depth-first walk of the node, which is
  the key of a map entry and the value of a set member."
  [node]
  (or (some #(if (string? %) % (first-text %)) (:content node))
      ""))

(defn- sort-children
  "Sorts integer members numerically. Everything else is sorted by tag,
  attributes and first text, so that map entries sort by key and
  properties by name, with the serialized xml as a final tie-breaker."
  [children]
  (let [texts (map first-text children)]
    (if (and (every? #(every? string? (:content %)) children)
             (every? #(re-matches #"-?\d+" %) texts))
      (map second (sort-by first (map vector (map bigint texts) children)))
      (map peek (sort-by pop (map (fn [child text]
                                     [(name (:tag child))
                                      (pr-str (into (sorted-map) (:attrs child)))
                                      text
                                      (xml/emit-str child)
                                      child])
                                   children
                                   texts))))))

(defn sort-unordered
  "Returns the xml element with the children of every element listed in
  unordered-paths sorted. Children are sorted bottom-up so nested sets are
  already canonical when compared."
  ([node]
   (sort-unordered [::root] node))
  ([ancestors node]
   (if (element? node)
     (let [path (conj ancestors (:tag node))
           content (map (partial sort-unordered path) (:content node))]
       (assoc node :content (if (and (unordered-path? path)
                                     (contains? unordered-classes (get-in node [:attrs :class]))
                                     (every? element? content))
                              (sort-children content)
                              content)))
     node)))

(defn serialize-node
  "Take an xml location and write to the filesystem with a meaningful
  name and path. If the file exists it is not overwritten unless the
  -f option is set. Unordered collections are sorted first unless
  --no-sort-unordered is set. Returns app-conf, with :restrict-found-items?
  set when --restrict-to-path took any of the item's files."
  [{:keys [api el-loc restrict-to-path target disk-mode] :as app-conf}]

  (let [;; download sets :restrict-match? (mirthsync.files/restrict-matcher);
        ;; any other caller gets the plain prefix match.
        matches? (or (:restrict-match? app-conf)
                     (let [prefix (str target File/separator restrict-to-path)]
                       (fn [^String p] (.startsWith p prefix))))]
    (cond
      ;; A disabled item --skip-disabled leaves out still counts as matched,
      ;; as it does on push.
      (mi/should-skip? api el-loc app-conf)
      (cond-> app-conf
        (matches? (mi/file-path api app-conf)) (assoc :restrict-found-items? true))

      ;; groups disk mode writes a channel or code template into its
      ;; group's or library's index.xml, which deconstruct-node reads
      ;; first. When that index is outside the restrict it was never
      ;; written, so skip the item before trying to read it.
      (and (= "groups" disk-mode)
           (#{:channels :code-templates} api)
           (:restrict-match? app-conf)
           (not ((:restrict-match? app-conf) (mi/file-path api app-conf))))
      app-conf

      :else
      (loop [files-data (mi/deconstruct-node app-conf
                                             (mi/file-path api app-conf)
                                             (if (:sort-unordered app-conf)
                                               (cz/xml-zip (sort-unordered (cz/node el-loc)))
                                               el-loc))
             matched? false]
        (if-let [[fpath xml-str] (first files-data)]
          (let [match? (matches? fpath)]
            (if match?
              (do
                (when (seq restrict-to-path)
                  (log/debugf "Found a match: %s" fpath))

                ;; never overwrite unless force is specified or we're updating
                ;; index files in disk mode 1
                (if (and (.exists (io/file fpath))
                         (not (app-conf :force))
                         (not (and (= "groups" disk-mode)
                                   (.endsWith ^String fpath (str File/separator "index.xml")))))
                  (log/warn (str "File at " fpath " already exists and the "
                                 "force (-f) option was not specified. Refusing "
                                 "to overwrite the file."))
                  (do (io/make-parents fpath)
                      (log/debugf "\tFile: %s" fpath)
                      (spit fpath xml-str))))
              (log/debugf "Filtering pull of '%s' since it is outside the restrict-to-path %s" fpath restrict-to-path))
            (recur (rest files-data) (or matched? match?)))
          (cond-> app-conf matched? (assoc :restrict-found-items? true)))))))
