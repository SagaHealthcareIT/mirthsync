(ns mirthsync.xml
  (:require [clojure.data.xml :as xml]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.zip :as cz]
            [clojure.data.zip.xml :as cdzx]
            [mirthsync.logging :as log]
            [mirthsync.interfaces :as mi])
  (:import java.io.File
           javax.xml.transform.OutputKeys
           (javax.xml.transform.stream StreamResult StreamSource)))

;; XML 1.0 forbids the C0 control characters other than tab, LF and CR,
;; even as character references. XML 1.1 allows them as references, and
;; Mirth serializes a script holding one (for example U+0017) as &#x17;.
;; Such documents are read as XML 1.1 and written to disk as XML 1.1
;; with the characters kept as references. A push sends the same
;; references under an XML 1.0 declaration (see request-str), which is
;; what the server gave us. Every other document goes through the
;; XML 1.0 path unchanged.

(def ^:private restricted-char-ref
  "A character reference to a C0 control character that XML 1.0 forbids."
  #"&#(?:[xX]0*(?:[1-8bBcCeEfF]|1[0-9a-fA-F])|0*(?:[1-8]|1[124-9]|2[0-9]|3[01]));")

(def ^:private restricted-char
  "A raw C0 control character that XML 1.0 forbids."
  #"[\x{1}-\x{8}\x{B}\x{C}\x{E}-\x{1F}]")

(def ^:private xml11-raw-chars
  "Characters that are legal raw in XML 1.0 but that XML 1.1 either
  forbids raw (C1 controls) or turns into a line feed (NEL and LINE
  SEPARATOR). They are turned into references before an XML 1.1 parse
  so they keep their value."
  #"[\x{7F}-\x{9F}\x{2028}]")

(def ^:private xml-declaration #"^\s*<\?xml[^>]*\?>")

(defn- char-ref
  [^String s]
  (format "&#x%X;" (.codePointAt s 0)))

(defn- as-xml11
  "Returns the xml string as an XML 1.1 document that parses to the same
  content, with raw control characters turned into references."
  [^String x]
  (str "<?xml version=\"1.1\" encoding=\"UTF-8\"?>"
       (-> x
           (str/replace-first xml-declaration "")
           (str/replace restricted-char char-ref)
           (str/replace xml11-raw-chars char-ref))))

(defn parse-str
  "Parses a string of xml. A document holding references to control
  characters that XML 1.0 forbids is parsed as XML 1.1."
  [^String x]
  (if (re-find restricted-char-ref x)
    (xml/parse-str (as-xml11 x))
    (xml/parse-str x)))

(defn- has-restricted-char?
  [node]
  (if (string? node)
    (boolean (re-find restricted-char node))
    (boolean (or (some has-restricted-char? (vals (:attrs node)))
                 (some has-restricted-char? (:content node))))))

(defn indent-str
  "Indents the xml element as clojure.data.xml/indent-str does. An
  element holding control characters that XML 1.0 forbids is written as
  XML 1.1 with those characters as character references, which parse-str
  reads back unchanged."
  [e]
  (if-not (has-restricted-char? e)
    (xml/indent-str e)
    (let [sw (java.io.StringWriter.)
          transformer (doto (xml/indenting-transformer)
                        (.setOutputProperty OutputKeys/VERSION "1.1"))]
      (.transform transformer
                  (StreamSource. (java.io.StringReader. ^String (as-xml11 (xml/emit-str e))))
                  (StreamResult. sw))
      (str sw))))

(defn request-str
  "Indents the xml element for a request body. The server's parser
  rejects an XML 1.1 declaration but accepts the character references
  that indent-str writes for XML 1.1, as its own responses hold them
  without a declaration. So the body keeps the references and declares
  1.0, as every other request body does."
  [e]
  (str/replace-first (indent-str e)
                     "<?xml version=\"1.1\" encoding=\"UTF-8\"?>"
                     "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"))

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
