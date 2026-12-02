(ns mirthsync.http-client
  (:require [clj-http.client :as client]
            [clojure.string :as cs]
            [mirthsync.logging :as log]
            [clojure.zip :as zip]
            [mirthsync.interfaces :as mi]
            [mirthsync.xml :as mxml])
  (:import [org.apache.http.impl.cookie BasicClientCookie]))

(defn- build-headers
  "Build headers map"
  []
  {:x-requested-with "XMLHttpRequest"})

(defn- unescape
  "Resolves the basic XML entities."
  [text]
  (cs/replace text #"&(quot|apos|lt|gt|amp);"
              (comp {"quot" "\"" "apos" "'" "lt" "<" "gt" ">" "amp" "&"} second)))

(defn- cut
  "The start of text, with ... when some of it was left out."
  [text limit]
  (if (> (count text) limit)
    (str (subs text 0 limit) "...")
    text))

(defn- exception-messages
  "The messages of a Java exception that the server serialized as XML,
  or nil when the body is not one. Such a body runs to hundreds of
  kilobytes of stack traces and internal state. The parts written for a
  person are its detailMessage elements (what failed, then each cause),
  so only those are kept, each one once."
  [body]
  (when-let [messages (->> (re-seq #"(?s)<detailMessage(?:\s[^>]*)?>(.*?)</detailMessage>" body)
                           (map (comp cs/trim unescape second))
                           (remove cs/blank?)
                           distinct
                           seq)]
    (let [lines (map #(cut % 300) (cs/split-lines (cs/join "\n" messages)))]
      (cs/join "\n" (if (> (count lines) 40)
                      (concat (take 40 lines) ["..."])
                      lines)))))

(defn body-excerpt
  "What a response body says, short enough to print, or nil when there
  is nothing readable to show. A serialized Java exception is reduced
  to its messages. Anything else is XML or an HTML error page, so its
  tags are dropped and the start of it kept as one line."
  [body]
  (when (string? body)
    (or (exception-messages body)
        (let [text (-> body
                       (cs/replace #"<[^>]*>" " ")
                       unescape
                       (cs/replace #"\s+" " ")
                       cs/trim)]
          (when-not (cs/blank? text)
            (cut text 300))))))

(defn- describing-failure
  "Calls f, which makes one request. A response with a failure status is
  rethrown with a message that says what was being done, built by
  (describe status). The response map stays the ex-data, so callers that
  catch it still see :status and :body."
  [describe f]
  (try
    (f)
    (catch clojure.lang.ExceptionInfo e
      (let [{:keys [status body] :as response} (ex-data e)]
        (if (integer? status)
          (throw (ex-info (str (describe status)
                               (when-let [excerpt (body-excerpt body)]
                                 (str "\nThe server answered: " excerpt)))
                          response
                          e))
          (throw e))))))

(defn- request-failure
  "Describes a failed request made after authentication."
  [method url]
  (fn [status]
    (str method " " url " failed with HTTP " status "."
         (case (long status)
           401 " The session or token is not valid, or it has expired."
           403 " The user lacks permission for this operation."
           nil))))

(defn- login-failure
  "Describes a failed login. Here a 401 can only be the credentials, and
  a missing login endpoint can only be the server URL."
  [url]
  (fn [status]
    (str "Login at " url " failed with HTTP " status "."
         (case (long status)
           401 " Check the username and password."
           (404 405) " Check the server URL. It normally ends in /api."
           nil))))

(defn put-xml
  "HTTP PUTs the current api and el-loc to the server."
  [{:keys [server el-loc ignore-cert-warnings api]}
   params]
  (log/logf :debug "putting xml to: %s" (mi/rest-path api))
  (let [url (str server (mi/rest-path api) "/" (mi/find-id api el-loc))]
    (describing-failure
     (request-failure "PUT" url)
     #(client/put url
                  {:headers (build-headers)
                   :insecure? ignore-cert-warnings
                   :body (mxml/indent-str (zip/node el-loc))
                   :query-params params
                   :content-type "application/xml"}))))

(defn post-xml
  "HTTP multipart posts the params of the api to the server. Multiple
  params are supported and should be passed as one or more [name
  value] vectors. Name should be a string and value should be an xml
  string."
  [{:keys [server ignore-cert-warnings]} path params query-params multipart?]
  (log/logf :debug "posting xml to: %s" path)
  (let [base-params {:headers (build-headers)
                     :insecure? ignore-cert-warnings
                     :query-params query-params}]
    (describing-failure
     (request-failure "POST" (str server path))
     #(client/post (str server path)
                   (if multipart?
                     (assoc base-params :multipart (map (fn
                                                          [[k v]]
                                                          {:name k
                                                           :content v
                                                           :mime-type "application/xml"
                                                           :encoding "UTF-8"})
                                                        params))
                     (assoc base-params
                            :body params
                            :content-type "application/xml"
                            :accept "application/xml"))))))

(defn- add-cookie-to-store
  "Add a JSESSIONID cookie to the cookie store. Creates a cookie matching
  what Mirth Connect sets: Path from server URL (e.g. /api), Secure flag for HTTPS,
  and Domain matching the server host."
  [cookie-store server token]
  (let [uri (java.net.URI. server)
        cookie (doto (BasicClientCookie. "JSESSIONID" token)
                 (.setDomain (.getHost uri))
                 (.setPath (let [path (.getPath uri)]
                             (if (and path (not= path ""))
                               path
                               "/")))
                 (.setSecure (= "https" (.getScheme uri))))]
    (.addCookie cookie-store cookie)))

(defn with-authentication
  "Binds a cookie store to keep auth cookies, authenticates using the
  supplied url/credentials or token, and returns the results of executing the
  supplied parameterless function for side effects"
  [{:as app-conf :keys [server username password token ignore-cert-warnings]} func]
  (binding [clj-http.core/*cookie-store* (clj-http.cookies/cookie-store)]
    (if token
      ;; If token provided, add it to cookie store
      (add-cookie-to-store clj-http.core/*cookie-store* server token)
      ;; Otherwise perform login with username/password
      (describing-failure
       (login-failure (str server "/users/_login"))
       #(client/post
         (str server "/users/_login")
         {:headers {:x-requested-with "XMLHttpRequest"}
          :form-params
          {:username username
           :password password}
          :insecure? ignore-cert-warnings})))
    (func)))

(defn api-url
  "Returns the constructed api url."
  [{:keys [server api]}]
  (str server (mi/rest-path api)))

(defn fetch-all
  "Fetch everything at url from remote server and return a sequence of
  locs based on the supplied function. In other words - grab the xml
  from the url via a GET request, extract the :body of the result,
  parse the XML, create a 'zipper', and return the result of the
  function on the xml zipper."
  [{:as app-conf :keys [ignore-cert-warnings]}
   find-elements]
  (let [url (api-url app-conf)]
    (-> (describing-failure
         (request-failure "GET" url)
         #(client/get url {:headers (build-headers)
                           :insecure? ignore-cert-warnings}))
        :body
        mxml/to-zip
        find-elements)))

(defn get-xml
  "Authenticated GET to the given path, returns the response body string."
  [{:keys [server ignore-cert-warnings]} path]
  (let [url (str server path)]
    (-> (describing-failure
         (request-failure "GET" url)
         #(client/get url {:headers (build-headers)
                           :insecure? ignore-cert-warnings}))
        :body)))
