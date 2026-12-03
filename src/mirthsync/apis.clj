(ns mirthsync.apis
  (:require [clojure.data.xml :as cdx]
            [clojure.data.zip :as cdz]
            [clojure.data.zip.xml :as cdzx]
            [mirthsync.logging :as log]
            [clojure.zip :as cz]
            [mirthsync.actions :as ma]
            [mirthsync.files :as mf]
            [mirthsync.interfaces :as mi]
            [mirthsync.xml :as mx]
            [clojure.string :as cs]
            [clojure.set :as cset]
            [mirthsync.http-client :as mhttp])
  (:use [slingshot.slingshot :only [try+]])
  (:import java.io.File))

(defn- api-element-id
  "Return element ID text"
  [api-loc]
  (cdzx/xml1-> api-loc :id cdzx/text))

(defn- api-element-name
  "Return element name tag text"
  [api-loc]
  (cdzx/xml1-> api-loc :name cdzx/text))

(defn- local-path-str
  "Prepends the target directory to the supplied path."
  [path target]
  (str target (when (not= path File/separator) File/separator) path))

(defn- override-params
  "Override if force is specified"
  [force]
  {"override" (if force "true" "false")})

(defn- file-path
  "Returns a string file path for the current api with path appended."
  [path {:keys [api el-loc] :as app-conf}]
  (log/debugf "Received file-path: %s" path)
  (log/spyf :debug "Constructed file path: %s"
            (let [local-path (mi/local-path api (:target app-conf))]
              (str local-path
                   (when-not (.endsWith ^String local-path File/separator) File/separator)
                   (mf/safe-name (mi/find-name api el-loc))
                   path))))

(defn preprocess-api
  [{:as app-conf {:as api} :api}]
  (mi/preprocess api app-conf))

(def ^:private default-group-folder
  "The folder of the channels and code templates that are in no group or
  library."
  "Default Group")

(defn nested-file-path
  "Returns the nested xml file path for the provided api. 'Nested' means
  that the api xml may be part of a library or group and the path
  should take that into account. In the case of disk-mode 'groups' the file
  path may point to an existing xml file representing the group or
  library."
  [group-xml-zip selectors {:keys [target el-loc api disk-mode]}]
  (let [id (mi/find-id api el-loc)
        lib-name (mf/safe-name
                  (apply cdzx/xml1->
                         group-xml-zip
                         (flatten [selectors
                                   :id id
                                   (repeat (count selectors) cz/up)
                                   :name cdzx/text])))]
    (str (mi/local-path api target) File/separator
         (if lib-name
           (str lib-name File/separator)
           (str default-group-folder File/separator))
         (if (and lib-name (= "groups" disk-mode)) ; point to group/lib index xml if mode groups
           "index"
           (mf/safe-name (mi/find-name api el-loc)))
         ".xml")))

(defn- alert-file-path
  "Returns the alert xml path."
  [{:keys [api el-loc] :as app-conf}]
  (str (mi/local-path api (:target app-conf))
       File/separator
       (mf/safe-name (mi/find-name api el-loc))
       ".xml"))

(defn- unexpected-response
  "Warns about a response that is not what a successful save looks
  like. A short body is shown as it is, since its element names say
  what was refused. A long one holds a serialized Java exception, so
  only what that says is shown. check-results logs the whole response
  at debug level."
  [{:keys [status reason-phrase body]}]
  (log/warn "An unexpected response was received from the server...")
  (log/warnf "Status: %s, Phrase: %s, Body: %s" status reason-phrase
             (if (and (string? body) (> (count body) 500))
               (mhttp/body-excerpt body)
               body)))

(defn- check-results
  "Ensures the result satisfies the predicates. If not, a warning is logged."
  [result & preds]
  (log/trace result)
  (log/debugf "status: %s, phrase: %s, body: %s"
              (:status result)
              (:reason-phrase result)
              (:body result))

  (if ((apply every-pred preds) result)
    true
    (do (unexpected-response result)
        false)))

(defn- null-204
  "Result needs a 204 status and a nil body"
  [result]
  (check-results result #(= 204 (:status %)) #(nil? (:body %))))

(defn- true-200
  "Result needs a 200 status and a 'truthy' body"
  [result]
  (check-results result
   #(= 200 (:status %))
   ;; Handle xml, json, or plain cdzx/text to
   ;; accommodate different mirth
   ;; versions. Version 9, for instance,
   ;; returns json by default.
   (fn [{body :body}]
     (or (= body "<boolean>true</boolean>")
         (= body "{\"boolean\":true}")
         (= body "true")))))

(defn- revision-success
  "Parses the result body to determine success and whether an override (version
  issue) is needed"
  [result]
  (check-results result
   (fn [{body :body}]
     (let [loc (-> body
                   cdx/parse-str
                   cz/xml-zip)
           override (cdzx/xml1-> loc :overrideNeeded cz/node)
           success  (cdzx/xml1-> loc :librariesSuccess cz/node)]
       (and
        (= "false" (first (:content override)))
        (= "true" (first (:content success))))))))

(defn pre-node-action [keyword app-conf]
  (assoc app-conf
         keyword
         (mx/add-update-child (keyword app-conf) (:el-loc app-conf))))

(defn- post-path
  "Takes an api and builds a _bulkUpdate from the rest-path"
  [api]
  (str (mi/rest-path api) "/_bulkUpdate"))

(defn iterate-apis
  "Iterates through the apis calling action on app-conf. If an api
  updates app-conf the apis processed afterward use the updated
  app-conf."
  [app-conf apis action]
  (if-let [api (first apis)]
    (let [app-conf (action (assoc app-conf :api api))]
      (log/debugf "App config post-api: %s" (log/redact-secrets app-conf))
      (recur app-conf (rest apis) action))
    app-conf))

(defn apis [{:keys [disk-mode include-configuration-map] :as app-conf}]
  (filter #(cond
             (and (= :server-configuration %) (not= "backup" disk-mode)) false  ; exclude server-configuration when NOT in backup mode
             (and (not= :server-configuration %) (= "backup" disk-mode)) false  ; exclude everything EXCEPT server-configuration when in backup mode
             (and (= :configuration-map %) (not include-configuration-map)) false  ; exclude configuration-map when include-configuration-map is false
             :else true)

          [:server-configuration
           :configuration-map
           :global-scripts
           :resources
           :code-template-libraries
           :code-templates
           :channel-groups
           :channels
           :alerts]))

(defmethod mi/find-name :default [_ api-loc] (api-element-name api-loc))
(defmethod mi/find-name :configuration-map [_ _] nil)
(defmethod mi/find-name :global-scripts [_ _] nil)
(defmethod mi/find-name :resources [_ _] nil)
(defmethod mi/find-name :server-configuration [_ _] nil)

(defmethod mi/query-params :default [_ _] nil)
(defmethod mi/query-params :code-template-libraries [_ app-conf] (override-params (app-conf :force)))
(defmethod mi/query-params :code-templates [_ app-conf] (override-params (app-conf :force)))
(defmethod mi/query-params :channel-groups [_ app-conf] (override-params (app-conf :force)))
(defmethod mi/query-params :channels [_ app-conf] (override-params (app-conf :force)))
(defmethod mi/query-params :server-configuration [_ app-conf]
  (when (:include-configuration-map app-conf)
    {"overwriteConfigMap" "true"}))

(defmethod mi/push-params :default [_ _] nil)
(defmethod mi/push-params :code-template-libraries [_ app-conf]
    {"libraries" (mx/indent-str (cz/node (:server-codelibs app-conf)))
     "removedLibraryIds" "<set/>"
     "updatedCodeTemplates" "<list/>"
     "removedCodeTemplateIds" "<set/>"})

(defmethod mi/push-params :channel-groups [_ app-conf]
  {"channelGroups" (mx/indent-str (cz/node (:server-groups app-conf)))
   "removedChannelGroupsIds" "<set/>"})

(defmethod mi/preprocess :default [_ app-conf] app-conf)
(defmethod mi/preprocess :code-template-libraries [_ app-conf]
  (ma/fetch-and-pre-assoc :server-codelibs :list app-conf))
(defmethod mi/preprocess :channel-groups [_ app-conf]
  (ma/fetch-and-pre-assoc :server-groups :set app-conf))

(defn- deploy-failure
  "What to log for a deployment that failed, from slingshot's throw
  context: the failed request in words, which hold what the server said
  about it. The server's whole answer, a serialized Java exception, is
  logged at debug level, which -v shows."
  [what {:keys [message object]}]
  (when (string? (:body object))
    (log/debug (str "The server's whole answer:\n" (:body object))))
  (str what "\n" message))

(defn- channel-set-xml
  "The <set> of channel IDs that /channels/_deploy takes."
  [channel-ids]
  (cdx/emit-str
   (apply cdx/element :set nil
          (map #(cdx/element :string nil %) channel-ids))))

;; (defmethod mi/after-push :default [_ app-conf result] (true-200 result))
(defmethod mi/after-push :configuration-map [_ app-conf result] (null-204 result))
(defmethod mi/after-push :global-scripts [_ app-conf result] (null-204 result))
(defmethod mi/after-push :resources [_ app-conf result] (null-204 result))
(defmethod mi/after-push :code-template-libraries [_ app-conf result] (revision-success result))
(defmethod mi/after-push :code-templates [_ app-conf result] (true-200 result))
(defmethod mi/after-push :channel-groups [_ app-conf result] (true-200 result))
;; TODO - If the body of the result is false but it's a 200 http code it means
;; that there's a chance that it wasn't updated because the override parameter
;; needs to be set. The current error message is just a warning about an
;; unexpected result. This warning should be enhanced to include a sensible
;; message about what happened and possible solutions (Override param). This
;; applies to channels and some other entities as well.
(defn- deploy-channel
  "Deploys the channel that was just saved. Returns false, after logging
  what the server said, when it could not be deployed."
  [api app-conf]
  (try+
   (mhttp/post-xml
    app-conf
    "/channels/_deploy"
    (channel-set-xml [(mi/find-id api (:el-loc app-conf))])
    {:returnErrors "true" :debug "false"}
    false)
   true
   (catch Object _
     (log/error (deploy-failure "There was an error deploying the channel." &throw-context))
     false)))

(defn- channel-group-folder
  "The name of the folder under Channels that the pushed channel's file
  sits in (Channels/<folder>/<channel>.xml), or nil when the channel was
  not read from a file directly inside such a folder."
  [{:keys [el-loc target]}]
  (when-let [^File file (ma/source-file el-loc)]
    ;; The folder comes from the path as listed and only its parent is
    ;; resolved, so a group folder that is a symbolic link keeps its own name.
    (let [folder (.getParentFile (.getAbsoluteFile file))]
      (when (= (some-> folder .getParentFile .getCanonicalFile)
               (.getCanonicalFile (File. ^String (mi/local-path :channels target))))
        (.getName folder)))))

(defn- track-channel-folder
  "Records the group folder of a saved channel for sync-channel-groups,
  when the push tracks them."
  [api {:keys [el-loc pushed-channel-folders] :as app-conf}]
  (when pushed-channel-folders
    (when-let [folder (channel-group-folder app-conf)]
      (swap! pushed-channel-folders assoc (mi/find-id api el-loc)
             {:name (mi/find-name api el-loc) :folder folder}))))

(defmethod mi/after-push :channels [api app-conf result]
  (if (true-200 result)
    ;; A channel that is saved but fails to deploy counts as a failed
    ;; push of that channel, so the command ends with a nonzero exit code.
    (let [_ (track-channel-folder api app-conf)
          deployed? (cond
                      (:deploy app-conf)
                      (deploy-channel api app-conf)

                      (:deploy-all app-conf)
                      (let [channel-id (mi/find-id api (:el-loc app-conf))]
                        (log/infof "Collecting channel ID for bulk deployment: %s" channel-id)
                        (swap! (:bulk-deploy-channels app-conf) conj channel-id)
                        true)

                      :else true)]
      ;; Track pushed channel IDs for --deploy-new
      (when (:pushed-channel-ids app-conf)
        (let [channel-id (mi/find-id api (:el-loc app-conf))]
          (swap! (:pushed-channel-ids app-conf) conj channel-id)))
      deployed?)
    (do (log/error (str "Unable to save the channel."
                        (when-not (app-conf :force) " There may be remote changes or the remote version does not match the local version. If you want to push the local changes anyway you can use the \"-f\" flag to force an overwrite.")))
        false)))


(defmethod mi/after-push :alerts [_ app-conf result] (null-204 result))
(defmethod mi/after-push :server-configuration [_ app-conf result] (null-204 result))

(defn deploy-all-channels
  "Deploy all collected channels in one API call."
  [app-conf]
  (when-let [channel-ids @(:bulk-deploy-channels app-conf)]
    (when (seq channel-ids)
      (log/infof "Deploying %d channels in bulk: %s" (count channel-ids) (pr-str channel-ids))
      (try+
       (let [channel-set (channel-set-xml channel-ids)]
         (mhttp/post-xml
          app-conf
          "/channels/_deploy"
          channel-set
          {:returnErrors "true" :debug "false"}
          false)
         (log/info "Bulk channel deployment completed successfully"))
       (catch Object _
         (log/error (deploy-failure "Error during bulk channel deployment:" &throw-context))
         false)))))

(defn deploy-changed-channels
  "Query the server for channel deployment statuses and deploy only channels
  that have a non-zero deployedRevisionDelta or, when code templates were
  pushed, where codeTemplatesChanged is true. When --deploy-new is active,
  also deploy any pushed channels not found in the dashboard statuses."
  [{:keys [code-templates-pushed pushed-channel-ids] :as app-conf}]
  (log/info "Checking for channels with pending deployment changes...")
  (try+
   (let [body (mhttp/get-xml app-conf "/channels/statuses")
         statuses-zip (mx/to-zip body)
         dashboard-statuses (cdzx/xml-> statuses-zip :dashboardStatus)
         deployed-ids (set (map #(cdzx/xml1-> % :channelId cdzx/text) dashboard-statuses))
         ;; Find changed channels from dashboard statuses
         changed-channels
         (reduce
          (fn [acc status-loc]
            (let [channel-id (cdzx/xml1-> status-loc :channelId cdzx/text)
                  channel-name (cdzx/xml1-> status-loc :name cdzx/text)
                  delta-text (cdzx/xml1-> status-loc :deployedRevisionDelta cdzx/text)
                  delta (when delta-text
                          (try (Integer/parseInt delta-text)
                               (catch NumberFormatException _ nil)))
                  code-templates-changed (= "true" (cdzx/xml1-> status-loc :codeTemplatesChanged cdzx/text))
                  revision-changed (and delta (not= 0 delta))
                  needs-deploy (or revision-changed
                                   (and code-templates-pushed code-templates-changed))]
              (log/debugf "Channel '%s' (%s): revisionDelta=%s, codeTemplatesChanged=%s"
                          channel-name channel-id (or delta-text "nil") code-templates-changed)
              (when needs-deploy
                (log/infof "Collecting channel for deployment: %s (%s)" channel-name channel-id))
              (if needs-deploy
                (conj acc channel-id)
                acc)))
          []
          dashboard-statuses)
         ;; Find undeployed channels (pushed but not in dashboard)
         new-channels (when pushed-channel-ids
                        (let [pushed-ids @pushed-channel-ids
                              undeployed (remove deployed-ids pushed-ids)]
                          (when (seq undeployed)
                            (doseq [id undeployed]
                              (log/infof "Collecting undeployed channel for deployment: %s" id))
                            undeployed)))
         all-channels (distinct (concat changed-channels new-channels))]
     (if (seq all-channels)
       (do (log/infof "Deploying %d channel(s): %s" (count all-channels) (pr-str all-channels))
           (let [channel-set (channel-set-xml all-channels)]
             (mhttp/post-xml app-conf "/channels/_deploy" channel-set
                             {:returnErrors "true" :debug "false"} false)
             (log/info "Deploy-changed completed successfully")))
       (log/info "No channels have pending deployment changes")))
   (catch Object _
     (log/error (deploy-failure "Error during deploy-changed:" &throw-context))
     false)))

(defn- child-element
  "The first child element of node with the given tag."
  [node tag]
  (some #(when (= tag (:tag %)) %) (:content node)))

(defn- child-text
  [node tag]
  (first (:content (child-element node tag))))

(defn- group-channel-ids
  "The IDs of the channels a channelGroup element holds."
  [group]
  (->> (:content (child-element group :channels))
       (filter #(= :channel (:tag %)))
       (map #(child-text % :id))))

(defn- update-group-channels
  "Applies f to the content of the group's <channels> element, adding the
  element when the group has none."
  [group f]
  (if (child-element group :channels)
    (update group :content
            (partial map #(if (= :channels (:tag %)) (update % :content f) %)))
    (update group :content concat [(apply cdx/element :channels nil (f nil))])))

(defn- channel-ref
  "A group's reference to a channel, with the group's XStream version."
  [group id]
  (let [version (get-in group [:attrs :version])]
    (cdx/element :channel (when version {:version version})
                 (cdx/element :id nil id)
                 (cdx/element :revision nil "0"))))

(defn- apply-moves
  "The group with each move applied: a moved channel is added to the group
  it moves to and taken out of every other group. Nothing else changes."
  [group moves]
  (let [group-id (child-text group :id)
        ;; channel ID -> ID of the group it moves to, nil for no group
        targets (into {} (map (juxt :id :to-id)) moves)
        present (set (group-channel-ids group))
        belongs-elsewhere? #(and (= :channel (:tag %))
                                 (let [id (child-text % :id)]
                                   (and (contains? targets id)
                                        (not= group-id (targets id)))))
        added (for [{:keys [id to-id]} moves
                    :when (and (= group-id to-id) (not (present id)))]
                (channel-ref group id))]
    (update-group-channels group #(concat (remove belongs-elsewhere? %) added))))

(defn- read-local-index
  "{:file :group} for a group's index.xml, or nil when the file holds no
  channelGroup or cannot be read, which is logged. A group whose index.xml
  cannot be read counts as changed on the server, and the push leaves the
  file alone."
  [^File file]
  (try
    (let [group (cz/node (mx/to-zip (slurp file)))]
      (when (= :channelGroup (:tag group))
        ;; The parse is lazy: read it all here, so that an error surfaces now.
        (dorun (tree-seq map? :content group))
        {:file file :group group}))
    (catch Exception e
      (log/warnf "Unable to read %s, so its group counts as changed on the server: %s"
                 (.getPath file) (.getMessage e))
      nil)))

(defn- local-indexes
  "The local index.xml files under Channels (see read-local-index)."
  [{:keys [target]}]
  (doall (keep read-local-index
               (mi/api-files :channel-groups (mi/local-path :channel-groups target)))))

(defn- local-groups
  "The groups as the local index.xml files have them, that is as of the last
  pull or the user's own edits: a map of group ID to {:revision
  :channel-ids}."
  [indexes]
  (into {} (map (fn [{:keys [group]}]
                  [(child-text group :id)
                   {:revision (child-text group :revision)
                    :channel-ids (set (group-channel-ids group))}]))
        indexes))

(defn- regroup-channels
  "Puts each channel of channel-folders, a map of channel ID to {:name
  :folder}, in the group whose folder is named :folder, and takes it out of
  every other group. A channel in the Default Group folder is taken out of
  all groups.

  A channel is left as it is when its folder matches no group, or more than
  one: two groups whose names give the same folder, or a group whose folder
  is the Default Group folder. Unless force? is set, it is also left as it
  is when its groups on the server are not the ones local-groups lists it
  in, and a group that makes the difference changed on the server since its
  local index.xml was written: the channel was moved there since the last
  pull. A channel the server has in no group is still moved when the local
  index.xml files put it where its folder does: it is new on the server, as
  when it is promoted from the server the files were pulled from.

  local-groups is a map as local-groups returns it, or a delay of one. It is
  only read when a move needs that check.

  Returns {:groups the updated channelGroup elements, :moves the channels
  whose groups change (:put-back? marks one placed although its group
  changed on the server), :changed-group-ids the IDs of the groups those
  moves change, :skipped the channels left as they are, each with a
  :reason of :unknown, :ambiguous or :changed-on-server}."
  [groups local-groups channel-folders force?]
  (let [local (fn [] (clojure.core/force local-groups))
        groups-by-folder (group-by #(mf/safe-name (child-text % :name)) groups)
        group-by-id (into {} (map (juxt #(child-text % :id) identity)) groups)
        names (fn [group-ids]
                (if (seq group-ids)
                  (cs/join ", " (sort (map #(child-text (group-by-id %) :name) group-ids)))
                  default-group-folder))
        server-group-ids (fn [id]
                           (set (keep #(when (some #{id} (group-channel-ids %)) (child-text % :id))
                                      groups)))
        local-group-ids (fn [id]
                          (set (keep (fn [[group-id {:keys [channel-ids]}]]
                                       (when (contains? channel-ids id) group-id))
                                     (local))))
        ;; A group with no local index.xml, or that the server no longer
        ;; has, counts as changed.
        changed-on-server? (fn [group-id]
                             (not= (:revision (get (local) group-id))
                                   (some-> (group-by-id group-id) (child-text :revision))))
        decide (fn [[id {:keys [folder] :as info}]]
                 (let [matches (groups-by-folder folder)
                       default? (= default-group-folder folder)
                       channel (assoc info :id id)]
                   (cond
                     (or (next matches) (and default? (seq matches)))
                     (assoc channel :reason :ambiguous
                            :candidates (cond->> (map #(str "'" (child-text % :name) "'") matches)
                                          default? (cons "no group")))

                     (and (empty? matches) (not default?))
                     (assoc channel :reason :unknown)

                     :else
                     (let [to-id (some-> (first matches) (child-text :id))
                           target (if to-id #{to-id} #{})
                           from (server-group-ids id)
                           move (assoc channel :to-id to-id :from-ids from
                                       :from (names from) :to (names target))]
                       ;; The local index.xml files are read only past the
                       ;; first two clauses.
                       (cond
                         (= from target) nil
                         force? move
                         :else
                         (let [pulled (local-group-ids id)
                               differing (into (cset/difference from pulled)
                                               (cset/difference pulled from))]
                           (cond
                             (not-any? changed-on-server? differing) move
                             ;; The server has the channel in no group and the
                             ;; local index.xml files put it where its folder
                             ;; does: a new or promoted channel, or one taken
                             ;; out of its group on the server, which
                             ;; :put-back? makes sync-channel-groups warn about.
                             (and (empty? from) (= target pulled)) (assoc move :put-back? true)
                             :else (assoc move :reason :changed-on-server))))))))
        decisions (keep decide (sort-by (comp :name val) channel-folders))
        moves (remove :reason decisions)]
    {:groups (map #(apply-moves % moves) groups)
     :moves moves
     :changed-group-ids (into (set (keep :to-id moves)) (mapcat :from-ids moves))
     :skipped (filter :reason decisions)}))

(defn- skipped-channel-message
  [{:keys [name folder reason candidates from to]}]
  (case reason
    :unknown
    (format (str "Channel '%s' is in the folder '%s', which matches no channel group on the "
                 "server, so its group was left as it is. Push the group's index.xml to "
                 "create the group.")
            name folder)

    :ambiguous
    (format (str "Channel '%s' is in the folder '%s', which matches more than one group on "
                 "the server (%s), so its group was left as it is.")
            name folder (cs/join ", " candidates))

    :changed-on-server
    (format (str "Channel '%s' was not moved from group '%s' to '%s': its groups changed on "
                 "the server since the last pull. Pull first, or push with -f to move it anyway.")
            name from to)))

(defn- set-revision
  [group revision]
  (update group :content
          (partial map #(if (= :revision (:tag %)) (assoc % :content [revision]) %))))

(defn- update-local-indexes
  "Applies the push's moves to the local index.xml of each group they
  changed, so that the next push compares against the groups as this push
  left them. Only the moved channels' entries change, so other local edits
  are kept. The revision becomes the server's new one only when the local
  file had the revision the server had before the save. Otherwise someone
  else changed the group since the pull, and the old revision keeps that
  visible to the next push. A group with no readable local index.xml, or
  more than one, is left alone. The file is written as a pull writes it."
  [app-conf indexes moves changed-group-ids groups-before]
  (let [group-conf (assoc app-conf :api :channel-groups)
        revisions-after (into {} (map (juxt #(child-text % :id) #(child-text % :revision)))
                              (filter #(= :channelGroup (:tag %))
                                      (cz/children (mhttp/fetch-all group-conf identity))))
        before (into {} (map (juxt #(child-text % :id) identity)) groups-before)
        by-id (group-by #(child-text (:group %) :id) indexes)]
    (doseq [group-id (sort changed-group-ids)
            :let [[index & more] (by-id group-id)
                  group-name (some-> (before group-id) (child-text :name))]]
      (cond
        (nil? index)
        (log/warnf "Group '%s' has no readable local index.xml, so none was updated. Pull to get it."
                   group-name)

        more
        (log/warnf "More than one local index.xml holds group '%s' (%s), so none was updated."
                   group-name (cs/join ", " (map #(.getPath ^File (:file %)) (by-id group-id))))

        :else
        (let [{:keys [^File file group]} index
              current? (= (child-text group :revision)
                          (some-> (before group-id) (child-text :revision)))
              revision-after (revisions-after group-id)
              updated (cond-> (apply-moves group moves)
                        (and current? revision-after) (set-revision revision-after))]
          (spit file (mx/indent-str (cond-> updated (:sort-unordered app-conf) mx/sort-unordered)))
          (if current?
            (log/infof "Updated %s" (.getPath file))
            (log/infof (str "Updated %s, keeping its revision, since group '%s' also changed "
                            "on the server since the last pull")
                       (.getPath file) group-name)))))))

(defn- put-back-message
  [{:keys [name to]}]
  (format (str "Channel '%s' was put in group '%s', as its folder and the local index.xml say, "
               "although the server had it in no group and '%s' changed there since the last "
               "pull. If someone took the channel out of '%s' on purpose, pull and move its "
               "files to Channels/Default Group.")
          name to to to))

(defn sync-channel-groups
  "Puts each channel the push saved in the group named by the folder its
  file sits in (see track-channel-folder). Mirth keeps group membership in
  the groups, not in the channels, so a channel added to or moved into a
  group folder would otherwise stay where it was, or land in the Default
  Group, unless the group's index.xml listed it and was pushed too. Saves
  the groups only when a channel changes group, then applies the moves to
  the local index.xml of the groups it changed (see update-local-indexes).
  Without -f, a channel that was moved on the server since the last pull
  stays where it is (see regroup-channels). Returns app-conf, marked failed
  when the groups could not be saved."
  [{:keys [pushed-channel-folders force] :as app-conf}]
  (let [channel-folders (some-> pushed-channel-folders deref)]
    (if (empty? channel-folders)
      app-conf
      (try+
       (let [group-conf (assoc app-conf :api :channel-groups)
             server-groups (filter #(= :channelGroup (:tag %))
                                   (cz/children (mhttp/fetch-all group-conf identity)))
             ;; Read at most once, and only when needed.
             indexes (delay (local-indexes app-conf))
             {:keys [groups moves changed-group-ids skipped]}
             (regroup-channels server-groups
                               (delay (local-groups @indexes))
                               channel-folders
                               force)]
         (doseq [channel skipped]
           (log/warn (skipped-channel-message channel)))
         (cond
           (empty? moves)
           app-conf

           (true-200 (mhttp/post-xml group-conf
                                     (mi/post-path :channel-groups)
                                     {"channelGroups" (mx/indent-str (apply cdx/element :set nil groups))
                                      "removedChannelGroupsIds" "<set/>"}
                                     (mi/query-params :channel-groups app-conf)
                                     true))
           (do
             ;; Moves are logged only once the server has them.
             (doseq [{:keys [name from to]} moves]
               (log/infof "Moved channel '%s' from group '%s' to '%s'" name from to))
             (doseq [channel (filter :put-back? moves)]
               (log/warn (put-back-message channel)))
             (try+
              (update-local-indexes app-conf @indexes moves changed-group-ids server-groups)
              (catch Object _
                (log/warn (deploy-failure (str "The channel groups were saved, but their local "
                                               "index.xml files could not be updated. Pull to "
                                               "update them.")
                                          &throw-context))))
             app-conf)

           :else
           (do (log/errorf "Unable to save the channel groups, so these channels were not moved: %s"
                           (cs/join ", " (map #(format "'%s' (from '%s' to '%s')" (:name %) (:from %) (:to %))
                                              moves)))
               (ma/push-failed app-conf))))
       (catch Object _
         (log/error (deploy-failure "Unable to update the channel groups." &throw-context))
         (ma/push-failed app-conf))))))

(defmethod mi/pre-node-action :default [_ app-conf] app-conf)
(defmethod mi/pre-node-action :code-template-libraries [_ app-conf]
  (pre-node-action :server-codelibs app-conf))
(defmethod mi/pre-node-action :channel-groups [_ app-conf]
  (pre-node-action :server-groups app-conf))

(defmethod mi/post-path :default [_] nil)
(defmethod mi/post-path :code-template-libraries [api] (post-path api))
(defmethod mi/post-path :channel-groups [api] (post-path api))

(defmethod mi/api-files :default [_  directory]
  (mf/xml-file-seq 1 directory))
(defmethod mi/api-files :configuration-map [_  directory]
  (mf/only-named-xml-files-seq 1 "ConfigurationMap" directory))
(defmethod mi/api-files :resources [_  directory]
  (mf/only-named-xml-files-seq 1 "Resources" directory))
(defmethod mi/api-files :code-template-libraries [_  directory]
  (mf/only-named-xml-files-seq 2 "index" directory))
(defmethod mi/api-files :code-templates     [_  directory]
  (mf/without-named-xml-files-seq 2 "index" directory))
(defmethod mi/api-files :channel-groups [_  directory]
  (mf/only-named-xml-files-seq 2 "index" directory))
(defmethod mi/api-files :channels [_  directory]
  (mf/without-named-xml-files-seq 2 "index" directory))
(defmethod mi/api-files :server-configuration [_  directory]
  (mf/only-named-xml-files-seq 1 "FullBackup" directory))

(defmethod mi/enabled? :default [_ _]
  true)
(defmethod mi/enabled? :channels [_ el-loc]
  (not= (cdzx/xml1-> el-loc :exportData :metadata :enabled cdzx/text) "false"))

(defmethod mi/find-id :default [_  el-loc]
  (api-element-id el-loc))
(defmethod mi/find-id :configuration-map [_ _] nil)
(defmethod mi/find-id :global-scripts [_ _] nil)
(defmethod mi/find-id :resources [_ _] nil)

(defmethod mi/find-elements :configuration-map [_ el-loc] (cdzx/xml-> el-loc :map))
(defmethod mi/find-elements :global-scripts [_ el-loc] (cdzx/xml-> el-loc :map))
(defmethod mi/find-elements :resources [_ el-loc] (cdzx/xml-> el-loc :list))
(defmethod mi/find-elements :code-template-libraries [_ el-loc]
  (or (cdzx/xml-> el-loc :list :codeTemplateLibrary) ; from server
      (cdzx/xml-> el-loc :codeTemplate))) ; from filesystem
(defmethod mi/find-elements :code-templates [_ el-loc] (cdzx/xml-> el-loc :list :codeTemplate))
(defmethod mi/find-elements :channel-groups [_ el-loc]
  (or (cdzx/xml-> el-loc :list :channelGroup) ; from server
      (cdzx/xml-> el-loc :channelGroup))) ; from filesystem
(defmethod mi/find-elements :channels [_ el-loc] (cdzx/xml-> el-loc :list :channel))
(defmethod mi/find-elements :alerts [_ el-loc] (cdzx/xml-> el-loc :list :alertModel))
(defmethod mi/find-elements :server-configuration [_ el-loc] (cdzx/xml-> el-loc :serverConfiguration))

(defmethod mi/file-path :configuration-map [_ app-conf]
  (file-path "ConfigurationMap.xml" app-conf))
(defmethod mi/file-path :global-scripts [_ app-conf]
  (file-path "globalScripts.xml" app-conf))
(defmethod mi/file-path :resources [_ app-conf]
  (file-path "Resources.xml" app-conf))
(defmethod mi/file-path :code-template-libraries [_ app-conf]
  (file-path (str File/separator "index.xml") app-conf))
(defmethod mi/file-path :code-templates [_ app-conf]
  (nested-file-path (:server-codelibs app-conf)
                    [:codeTemplateLibrary :codeTemplates :codeTemplate]
                    app-conf))
(defmethod mi/file-path :channel-groups [_ app-conf]
  (file-path (str File/separator "index.xml") app-conf))
(defmethod mi/file-path :channels [_ app-conf]
  (nested-file-path (:server-groups app-conf)
                    [:channelGroup :channels :channel]
                    app-conf))
(defmethod mi/file-path :alerts [_ app-conf]
  (alert-file-path app-conf))
(defmethod mi/file-path :server-configuration [_ app-conf]
  (file-path "FullBackup.xml" app-conf))

(defmethod mi/local-path :configuration-map [_ target]
  (local-path-str File/separator target))
(defmethod mi/local-path :global-scripts [_ target]
  (local-path-str "GlobalScripts" target))
(defmethod mi/local-path :resources [_ target]
  (local-path-str File/separator target))
(defmethod mi/local-path :code-template-libraries [_ target]
  (local-path-str "CodeTemplates" target))
(defmethod mi/local-path :code-templates [_ target]
  (local-path-str "CodeTemplates" target))
(defmethod mi/local-path :channel-groups [_ target]
  (local-path-str "Channels" target))
(defmethod mi/local-path :channels [_ target]
  (local-path-str "Channels" target))
(defmethod mi/local-path :alerts [_ target]
  (local-path-str "Alerts" target))
(defmethod mi/local-path :server-configuration [_ target]
  (local-path-str File/separator target))

(defmethod mi/rest-path :configuration-map [_] "/server/configurationMap")
(defmethod mi/rest-path :global-scripts [_] "/server/globalScripts")
(defmethod mi/rest-path :resources [_] "/server/resources")
(defmethod mi/rest-path :code-template-libraries [_] "/codeTemplateLibraries")
(defmethod mi/rest-path :code-templates [_] "/codeTemplates")
(defmethod mi/rest-path :channel-groups [_] "/channelgroups")
(defmethod mi/rest-path :channels [_] "/channels")
(defmethod mi/rest-path :alerts [_] "/alerts")
(defmethod mi/rest-path :server-configuration [_] "/server/configuration")

(defn- script-node->fileref
  [script script-name]
  (cz/edit script (fn [node]
                    (assoc
                     (assoc-in node [:attrs :msync-fileref] script-name)
                     :content
                     (lazy-seq)))))

(defn- loc-text
  "Clojure.data.zip.xml/text replaces various whitespace characters. This
  retrieves the contents of text nodes unaltered."
  [el-loc]
  (apply str (cdzx/xml-> el-loc cdz/descendants cz/node string?)))

(defn deconstruct-node
  "Takes an xml node representing one of our major api elements and returns one or
  more deconstructed parts with filenames and a zip loc for the content."
  [file-path el-loc find-name-val]
  (let [base-path (str (mf/remove-extension file-path) File/separator)]
    (loop [el-loc el-loc
           deconstruction []]
      ;; (log/info (str "tag: " (:tag (cz/node el-loc))))
      (if (cz/end? el-loc)
        (conj deconstruction [file-path (mx/indent-str (cz/root el-loc))])
        (let [[script-name script] (find-name-val el-loc)
              [next-el-loc deconstruction] (if script
                                             (let [script-name (str (mf/safe-name script-name) ".js")]
                                               [(cz/next (script-node->fileref script script-name))
                                                (conj deconstruction [(str base-path script-name) (loc-text script)])])
                                             [(cz/next el-loc) deconstruction])]

          (recur next-el-loc deconstruction))))))


(defn name-script-sequence
  "Take a script loc to find and build the script name."
  [prefix loc]
  (str prefix
       (cdzx/xml1-> loc cz/up :sequenceNumber cdzx/text)
       (cdzx/xml1-> loc cz/up :name cdzx/text (fn [x]
                                                (if (= x "")
                                                  nil
                                                  (str "-" x))))))

(defn this-tag=
  "Returns a query predicate that matches if the current exact node is a tag named
  tagname."
  [tagname]
  (fn [loc]
    (when (= tagname (:tag (cz/node loc)))
      loc)))

(defn- database-script=
  "Returns a query predicate that matches if the current exact node is a tag named
  tagname directly under the properties of the connector tagged connector-tag
  and those properties have useScript set to true. A Database Reader or Writer
  only holds JavaScript in its select, update and query tags when useScript is
  true. Otherwise they hold SQL, which stays in the XML."
  [tagname connector-tag]
  (fn [loc]
    (when (= tagname (:tag (cz/node loc)))
      (when-let [props (cz/up loc)]
        (when (and (= :properties (:tag (cz/node props)))
                   (some-> (cz/up props) cz/node :tag (= connector-tag))
                   (= "true" (cdzx/xml1-> props :useScript cdzx/text)))
          loc)))))

(defn- connector-script-name
  "Builds the script name prefix for the connector holding the script loc, the
  same way as for the JavaScript Reader and Writer scripts. Source connectors
  start with sourceConnector and destination connectors with destinationConnector."
  [prefix loc]
  (let [name (cdzx/xml1-> loc cz/up cz/up :name cdzx/text)]
    (str prefix (when-not (cs/blank? name)
                  (str "-" name)))))

(def channel-deconstructors
  [[(fn [_] "PreprocessingScript")
    #(cdzx/xml1-> % (this-tag= :preprocessingScript))]

   [(fn [_] "PostprocessingScript")
    #(cdzx/xml1-> % (this-tag= :postprocessingScript))]

   [(fn [_] "DeployScript")
    #(cdzx/xml1-> % (this-tag= :deployScript))]

   [(fn [_] "UndeployScript")
    #(cdzx/xml1-> % (this-tag= :undeployScript))]

   [(partial connector-script-name "destinationConnector")
    #(cdzx/xml1-> % (this-tag= :script) [cz/up :properties cz/up :connector])]

   [(partial connector-script-name "sourceConnector")
    #(cdzx/xml1-> % (this-tag= :script) [cz/up :properties cz/up :sourceConnector])]

   [(fn [loc] (str (connector-script-name "sourceConnector" loc) "-select"))
    #(cdzx/xml1-> % (database-script= :select :sourceConnector))]

   [(fn [loc] (str (connector-script-name "sourceConnector" loc) "-update"))
    #(cdzx/xml1-> % (database-script= :update :sourceConnector))]

   [(fn [loc] (connector-script-name "destinationConnector" loc))
    #(cdzx/xml1-> % (database-script= :query :connector))]

   [(partial name-script-sequence "sourceConnector-filter-step-")
    #(cdzx/xml1-> %
                  (this-tag= :com.mirth.connect.plugins.javascriptrule.JavaScriptRule)
                  :script
                  [cz/up cz/up cz/up :filter cz/up :sourceConnector])]

   [(partial name-script-sequence "sourceConnector-transformer-step-")
    #(cdzx/xml1-> %
                  (this-tag= :com.mirth.connect.plugins.javascriptstep.JavaScriptStep)
                  :script
                  [cz/up cz/up cz/up :transformer cz/up :sourceConnector])]

   [(fn [loc] (let [destname (apply cdzx/xml1-> loc (flatten [(repeat 4 cz/up) :name cdzx/text]))]
                (str "destinationConnector" (when-not (cs/blank? destname)
                                              (str "-" destname))
                     "-" (name-script-sequence "filter-step-" loc))))
    #(cdzx/xml1-> %
                  (this-tag= :com.mirth.connect.plugins.javascriptrule.JavaScriptRule)
                  :script
                  [cz/up cz/up cz/up :filter cz/up :connector cz/up :destinationConnectors])]

   [(fn [loc] (let [destname (apply cdzx/xml1-> loc (flatten [(repeat 4 cz/up) :name cdzx/text]))]
                (str "destinationConnector" (when-not (cs/blank? destname)
                                              (str "-" destname))
                     "-" (name-script-sequence "transformer-step-" loc))))
    #(cdzx/xml1-> %
                  (this-tag= :com.mirth.connect.plugins.javascriptstep.JavaScriptStep)
                  :script
                  [cz/up cz/up cz/up :transformer cz/up :connector cz/up :destinationConnectors])]

   [(fn [loc] (let [destname (apply cdzx/xml1-> loc (flatten [(repeat 4 cz/up) :name cdzx/text]))]
                (str "destinationConnector" (when-not (cs/blank? destname)
                                              (str "-" destname))
                     "-" (name-script-sequence "responseTransformer-step-" loc))))
    #(cdzx/xml1-> %
                  (this-tag= :com.mirth.connect.plugins.javascriptstep.JavaScriptStep)
                  :script
                  [cz/up cz/up cz/up :responseTransformer cz/up :connector cz/up :destinationConnectors])]])


;; ************** TODO - deal with the duplication/ugliness
(defmethod mi/deconstruct-node :channels [{:keys [disk-mode] :as app-conf} ^String file-path el-loc]
  ;; handle default-group channels
  (let [effective-disk-mode (if (and (= "groups" disk-mode)
                                     (not (.endsWith file-path (str File/separator "index.xml"))))
                              "items"
                              disk-mode)]
    (case effective-disk-mode
      "groups" (let [index-loc (mx/to-zip (slurp file-path))]
                 [[file-path (mx/indent-str (cz/root (mx/add-update-child (cdzx/xml1-> index-loc :channels) el-loc)))]])
      "items" [[file-path (mx/indent-str (cz/node el-loc))]]
      (deconstruct-node
       file-path
       el-loc
       (fn [el-loc]
         (some (fn [[name script]]
                 (when-let [script-loc (script el-loc)]
                   [(name script-loc) script-loc]))
               channel-deconstructors))))))

(defmethod mi/deconstruct-node :code-templates [{:keys [disk-mode] :as app-conf} file-path el-loc]
  (case disk-mode
    "groups" (let [index-loc (mx/to-zip (slurp file-path))]
               [[file-path (mx/indent-str (cz/root (mx/add-update-child (cdzx/xml1-> index-loc :codeTemplates) el-loc)))]])
    "items" [[file-path (mx/indent-str (cz/node el-loc))]]
    (deconstruct-node
     file-path
     el-loc
     (fn [el-loc]
       (when-let [script-loc (cdzx/xml1-> el-loc :properties :code)]
         [(cdzx/xml1-> el-loc :name cdzx/text) script-loc])))))

(defmethod mi/deconstruct-node :global-scripts [{:keys [disk-mode] :as app-conf} file-path el-loc]
  (if-not (= disk-mode "code")
    [[file-path (mx/indent-str (cz/node el-loc))]]
    (deconstruct-node
     file-path
     el-loc
     (fn [el-loc]
       (when-let [name-loc (cdzx/xml1-> el-loc :entry :string)]
         [(cdzx/text name-loc) (cz/right name-loc)])))))

(defmethod mi/deconstruct-node :default [_ file-path el-loc]
  [[file-path (mx/indent-str (cz/node el-loc))]]) ;; just return whole node

(comment

  ;; pull
  (mirthsync.core/main-func "-s" "https://localhost:8443/api"
                            "-u" "admin" "-p" "admin" "-t" "target/tmp"
                            "-i" "-f" "pull")

  ;; load a channel for repl work
  (def el-loc2 (cz/xml-zip (cdx/parse-str (slurp "target/tmp/Channels/This is a group/Hello DB Writer.xml"))))

  ;; select first transformer elements
  (cdzx/xml1-> el-loc2 :sourceConnector :transformer :elements cz/node)

  (def first-transformer-jscript-step
    (cdzx/xml1-> el-loc2
                 :sourceConnector
                 :transformer
                 :elements
                 :com.mirth.connect.plugins.javascriptstep.JavaScriptStep
                 :script
                 [cz/up cz/up cz/up :transformer cz/up :sourceConnector])))

