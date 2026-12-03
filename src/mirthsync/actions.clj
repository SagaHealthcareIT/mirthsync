(ns mirthsync.actions
  (:require [clojure.data.xml :as cdx]
            [mirthsync.logging :as log]
            [clojure.zip :as cz]
            [clojure.string :as str]
            [clojure.java.io :as io]
            [mirthsync.files :as mf]
            [mirthsync.interfaces :as mi]
            [mirthsync.http-client :as mhttp]
            [mirthsync.xml :as mxml])
  (:import java.io.File))

(defn- uploads-code-templates?
  [{:keys [api el-loc]}]
  (or (contains? #{:code-templates :code-template-libraries} api)
      (and (= :server-configuration api)
           ;; Empty template sections also count: restoring them removes templates.
           (some #(contains? #{:codeTemplates :codeTemplateLibraries} (:tag %))
                 (:content (cz/node el-loc))))))

(defn push-failed
  "Marks app-conf as a push that failed in part."
  [app-conf]
  (assoc app-conf :exit-code 1 :exit-msg "Failure(s) were encountered during the push"))

(defn- upload-node
  "Extracts the id from the xmlloc using the find-id predicates. PUTs or
  POSTs the params to the location constructed from the base-url,
  rest-path, and id."
  [{:keys [force api] :as app-conf}]
  (let [params (log/spyf :trace "Push params: %s" (mi/push-params api app-conf))
        query-params (log/spyf :trace "Query params: %s" (mi/query-params api app-conf))
        result (if (mi/post-path api)
                 (mhttp/post-xml app-conf (mi/post-path api) params query-params true)
                 (mhttp/put-xml app-conf query-params))]
    (if (mi/after-push api app-conf result)
      (cond-> app-conf
        (and (:deploy-changed app-conf) (uploads-code-templates? app-conf))
        (assoc :code-templates-pushed true))
      (push-failed app-conf))))

(defn fetch-and-pre-assoc
  "Fetches the children of the current api from the server. Wraps the
  children with the supplied keyword tag, zippers the zml and returns
  a modified app-conf with the zipper assoc'ed using the supplied
  keyword."
  [k ktag app-conf]
  (assoc app-conf k (->> (mhttp/fetch-all app-conf identity)
                         cz/children
                         (apply cdx/element ktag nil)
                         cz/xml-zip)))

(defn expand-filerefs
  "Expands fileref elements found within the passed xml zip and returns the
  expanded modified xml (zip)"
  [main-file el-loc]
  (loop [el-loc el-loc]
    (if (cz/end? el-loc)
      (cz/xml-zip (cz/root el-loc))
      (let [node (cz/node el-loc)
            tag (:tag node)
            next-el-loc (if-let
                            [fileref (when tag (:msync-fileref (:attrs node)))]
                          ;; fileref is the exact name pull wrote, whichever version wrote it, so it
                          ;; is read as-is rather than passed through safe-name again
                          (let [file-text (slurp (str (mf/remove-extension (.toString ^File main-file))
                                                      File/separator
                                                      (mf/assert-file-name fileref)))]
                            (cz/next (cz/edit el-loc (fn [node]
                                                       (assoc (assoc node :content (list file-text)) :attrs (dissoc (:attrs node) :msync-fileref))))))
                          (cz/next el-loc))]

        (recur next-el-loc)))))

(defn- restricted-files
  "The current api's files on disk that --restrict-to-path takes."
  [{:keys [api restrict-to-path target]}]
  (let [files (vec (mi/api-files api (mi/local-path api target)))
        ;; A push decides from the disk, so every api agrees.
        matches? (mf/restrict-matcher
                  target restrict-to-path
                  (mf/restrict-names-item? target restrict-to-path
                                           (map #(.toString ^File %) files)))]
    (log/debugf "restrict-to-path: %s" restrict-to-path)
    (filterv #(if (matches? (.toString ^File %))
                (do (when (seq restrict-to-path)
                      (log/debugf "Found a match: %s" %))
                    true)
                (do (log/debugf "filtering push of '%s' since it is outside the restrict-to-path %s" % restrict-to-path)
                    false))
             files)))

(defn source-file
  "The file an el-loc from file-locs was read from, or nil for any other
  el-loc."
  [el-loc]
  (::source-file (meta el-loc)))

(defn- file-locs
  "Lazy sequence of el-locs read from files for the current api. Each
  el-loc carries the file it was read from (see source-file). Zipper moves
  keep it, since they keep the loc's metadata."
  [{:keys [api] :as app-conf} files]
  (sequence
   (comp (map (fn [^File file]
                (vary-meta (expand-filerefs file
                                            (mxml/to-zip
                                             (do
                                               (log/debugf "\tFile: %s" (.toString file))
                                               (slurp file))))
                           assoc ::source-file file)))
         (filter #(not (mi/should-skip? api % app-conf))))
   files))

(defn- remote-locs
  "Lazy seq of remote el-locs for the current api, each detached from
  the full server response."
  [{:keys [api] :as app-conf}]
  ;; Re-zip each node since it's part of the full server response and the
  ;; callers shouldn't be exposed to that. cz/root would return the whole
  ;; response, and walking with cz/next until cz/end? would go on through
  ;; every element that follows.
  (map #(cz/xml-zip (cz/node %))
       (mhttp/fetch-all app-conf (partial mi/find-elements api))))

(defn-  process-nodes
  "Prints the message and processes the el-locs via the action. Each
  el-loc must be rooted at its own node, as remote-locs and file-locs
  return them."
  [{:keys [api] :as app-conf} msg el-locs action]
  (log/info msg)
  (loop [app-conf app-conf
         el-locs el-locs]
    (if-let [el-loc (first el-locs)]
      (recur
       (->> (assoc app-conf :el-loc el-loc)
            (mi/pre-node-action api)
            action)
       (rest el-locs))
      app-conf)))

(defn- expected-file-paths
  "The file paths the given remote el-locs would be written to."
  [{:keys [api] :as app-conf} el-locs]
  (set (mapcat (fn [el-loc]
                 (let [app-conf-with-el (assoc app-conf :el-loc el-loc)]
                   (map first (mi/deconstruct-node app-conf-with-el (mi/file-path api app-conf-with-el) el-loc))))
               el-locs)))

(defn download
  "Serializes all xml found at the api rest-path to the filesystem using the
  supplied config. Returns a (potentially) updated app-conf with
  details about the fetched apis."
  [{:keys [api target restrict-to-path] :as app-conf}]
  (let [el-locs (vec (remote-locs app-conf))
        ;; Whether -r names an item exactly is judged against what the server
        ;; has (each item's main path; no file is read) and the disk, so a
        ;; pull of a channel not yet on disk is still exact. The disk keeps
        ;; the apis in step: channel-groups and code-template-libraries run
        ;; first and write the group's or library's index.xml, so channels and
        ;; code-templates see `Channels/Lab` as the exact group too.
        exact? (mf/restrict-names-item?
                target restrict-to-path
                (when (seq restrict-to-path)
                  (map #(mi/file-path api (assoc app-conf :el-loc %)) el-locs)))
        matches? (mf/restrict-matcher target restrict-to-path exact?)]
    (-> (process-nodes
         (assoc app-conf :restrict-match? matches?)
         (str "Downloading from " (mhttp/api-url app-conf) " to " (mi/local-path api (:target app-conf)))
         el-locs
         mxml/serialize-node)
        (dissoc :restrict-match?))))

(defn upload
  "Takes the current app-conf with the current api and finds associated
  files within the target directory. The files in the specified path
  directory are each read and handed to upload-node to push to Mirth."
  [{:keys [api] :as app-conf}]
  (let [files (restricted-files app-conf)]
    (cond-> (process-nodes
             app-conf
             (str "Uploading from " (mi/local-path api (:target app-conf)) " to " (mi/rest-path api))
             (file-locs app-conf files)
             upload-node)
      (seq files) (assoc :restrict-found-items? true))))

(defn warn-if-restrict-matched-nothing
  "Warns when a --restrict-to-path was given and no api's push or pull took
  anything under it (see :restrict-found-items?). Such a run does nothing, which
  is easy to miss, most often after item names were encoded differently.
  Returns app-conf."
  [{:keys [action restrict-to-path restrict-found-items?] :as app-conf}]
  (when (and (seq restrict-to-path) (not restrict-found-items?))
    (log/warn (str "--restrict-to-path '" restrict-to-path "' matched no items, so nothing was "
                   (if (= "push" action) "pushed" "pulled") ". "
                   "The path is relative to the target directory, is case sensitive, and uses "
                   "the file and folder names mirthsync writes, where some characters are "
                   "encoded, for example ':' as '%3A'.")))
  app-conf)

(defn get-remote-expected-file-paths
  "Get a set of file paths that would be generated from remote elements."
  [app-conf]
  (expected-file-paths app-conf (remote-locs app-conf)))

(defn- find-orphaned-files-in-list
  "Find files in the provided list that don't have corresponding expected paths.
   Used internally by orphan cleanup functions."
  [files expected-paths target-path]
  (let [target-absolute-path (.getCanonicalPath (io/file target-path))]
    (filter (fn [^File file]
              (let [file-absolute-path (.getCanonicalPath file)
                    ;; Convert absolute path to relative path starting with target
                    file-relative-path (if (.startsWith file-absolute-path target-absolute-path)
                                         (str target-path
                                              (.substring file-absolute-path (.length target-absolute-path)))
                                         file-absolute-path)]
                (not (contains? expected-paths file-relative-path))))
            files)))

(defn confirm-deletion
  "Ask user for confirmation to delete orphaned files in interactive mode."
  [orphaned-files]
  (if (empty? orphaned-files)
    true
    (do
      (log/info "The following orphaned files will be deleted:")
      (doseq [^File file orphaned-files]
        (log/info (str "  " (.getAbsolutePath file))))
      (print "Do you want to delete these orphaned files? (y/N): ")
      (flush)
      (let [response (read-line)]
        (or (= (str/lower-case response) "y")
            (= (str/lower-case response) "yes"))))))

(defn- safe-delete-file?
  "Check if a file can be safely deleted by ensuring it's within the target directory."
  [^File file target-dir]
  (try
    (let [file-canonical (.getCanonicalPath file)
          target-canonical (.getCanonicalPath (io/file target-dir))]
      ;; Allow deletion if the file path is within target directory, even if file no longer exists
      (.startsWith file-canonical target-canonical))
    (catch Exception e
      (log/warn (str "Failed to validate file path for deletion: " (.getAbsolutePath file) " - " (.getMessage e)))
      false)))

(defn delete-orphaned-files
  "Delete orphaned files with proper logging and confirmation."
  [{:keys [interactive api] :as app-conf} orphaned-files]
  (if (empty? orphaned-files)
    (do
      (log/info "No orphaned files found.")
      app-conf)
    (let [should-delete (if interactive
                          (confirm-deletion orphaned-files)
                          true)
          target-dir (:target app-conf)]
      (if should-delete
        (do
          (log/info (str "Deleting " (count orphaned-files) " orphaned files..."))
          (doseq [^File file orphaned-files]
            (log/info (str "Deleting: " (.getAbsolutePath file)))
            (if (safe-delete-file? file target-dir)
              (when (.exists file)  ; Only attempt deletion if file still exists
                (try
                  (.delete file)
                  (catch Exception e
                    (log/error (str "Failed to delete " (.getAbsolutePath file) ": " (.getMessage e))))))
              (log/warn (str "Skipping deletion of file outside target directory: " (.getAbsolutePath file)))))
          (log/info "Orphaned file cleanup completed."))
        (do
          (log/info "Skipping deletion of orphaned files.")
          (log/info "Use --interactive flag to confirm deletions interactively.")))
      app-conf)))

(defn- all-files-seq
  "Get all files (not just XML) in a directory tree."
  [dir]
  (when (.exists (io/file dir))
    (filter #(.isFile ^File %) (file-seq (io/file dir)))))

(defn capture-pre-pull-local-files
  "Capture API-managed local files before pull operation for orphan detection."
  [{:keys [api] :as app-conf}]
  (let [local-path (mi/local-path api (:target app-conf))
        target-path (:target app-conf)
        ;; Normalize paths by removing trailing separators for comparison
        normalized-local (if (.endsWith ^String local-path File/separator)
                           (.substring ^String local-path 0 (dec (.length ^String local-path)))
                           local-path)
        normalized-target (if (.endsWith ^String target-path File/separator)
                            (.substring ^String target-path 0 (dec (.length ^String target-path)))
                            target-path)
        ;; For APIs that use the root target directory (like configuration-map, resources),
        ;; only capture files that match the API's file pattern instead of all files
        api-managed-files (if (= normalized-local normalized-target)
                            ;; For root-level APIs, use mi/api-files to get only managed files
                            (mi/api-files api local-path)
                            ;; For subdirectory APIs, capture all files in their directory
                            (all-files-seq local-path))]
    (update app-conf :pre-pull-local-files (fnil into []) api-managed-files)))

(defn cleanup-orphaned-files-with-pre-pull
  "Clean up orphaned local files using pre-pull captured files."
  [{:keys [delete-orphaned pre-pull-local-files] :as app-conf} apis]
  (log/info "Checking for orphaned files using pre-pull captured files...")
  (let [all-expected-paths (set (mapcat (fn [api]
                                          (let [api-conf (assoc app-conf :api api)]
                                            (get-remote-expected-file-paths api-conf)))
                                        apis))
        orphaned-files (find-orphaned-files-in-list pre-pull-local-files all-expected-paths (:target app-conf))
        ;; Remove duplicate files that may be captured by multiple APIs
        unique-orphaned-files (distinct orphaned-files)]
    (if (empty? unique-orphaned-files)
      (do
        (log/info "No orphaned files found.")
        app-conf)
      (if delete-orphaned
        (delete-orphaned-files app-conf unique-orphaned-files)
        (do
          (log/info "WARNING: Found orphaned files that no longer exist on the remote server:")
          (doseq [^File file unique-orphaned-files]
            (log/info (str "  " (.getAbsolutePath file))))
          (log/info (str "These " (count unique-orphaned-files) " orphaned files were not deleted."))
          (log/info "Use the --delete-orphaned flag to automatically delete orphaned files during pull operations.")
          app-conf)))))
