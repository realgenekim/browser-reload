(ns browser-reload.core
  "Browser auto-reload for development
  
  Watches files for changes and automatically refreshes browser.
  Only active in development mode (ENV=dev).
  
  Extracted from podcast-player-rn project for reusability.
  
  Usage:
    1. Wrap app: (reload/wrap-reload-script app)
       (it injects the script AND answers GET /dev/reload-check itself)
    2. On server start: (reload/start-file-watcher! paths extensions)
    3. On server stop: (reload/stop-file-watcher!)

  The middleware automatically injects JavaScript into HTML responses
  that polls /dev/reload-check every second and reloads on changes.
  An app that already routes /dev/reload-check to reload-check-handler
  keeps working; the middleware answers first with the same response."
  (:require
   [clojure.string :as str]
   [hawk.core :as hawk]
   [hiccup2.core :as h]
   [taoensso.timbre :as log])
  (:import
   (java.io File)
   (java.util.concurrent Executors ScheduledFuture TimeUnit)))

;; ========================================
;; State & Configuration
;; ========================================

(def last-reload-time
  "Timestamp of last reload trigger. Browser polls this."
  (atom (System/currentTimeMillis)))

;; Active file watcher instance, or nil if not running
(defonce file-watcher (atom nil))

;; Debounce state — coalesce rapid file events into a single reload
(def ^:private debounce-delay-ms
  "Quiet period before triggering reload. File systems often fire
   multiple events for a single save (write + metadata update)."
  300)

(defonce ^:private debounce-executor
  (Executors/newSingleThreadScheduledExecutor))

(defonce ^:private debounce-future (atom nil))

;; ========================================
;; Public API
;; ========================================

(defn trigger-reload!
  "Trigger browser reload by updating timestamp.

  Call manually from REPL to force a browser refresh:
    (reload/trigger-reload!)

  Returns the new timestamp."
  []
  (reset! last-reload-time (System/currentTimeMillis))
  (log/info :trigger-reload! :triggered
            :timestamp @last-reload-time)
  @last-reload-time)

(defn- schedule-debounced-reload!
  "Schedule a reload after debounce-delay-ms. If called again before
   the delay expires, the previous scheduled reload is cancelled.
   This coalesces rapid file events into a single browser reload."
  []
  (when-let [^ScheduledFuture prev @debounce-future]
    (.cancel prev false))
  (reset! debounce-future
          (.schedule debounce-executor
                     ^Runnable (fn []
                                 (log/info :debounced-reload :firing)
                                 (trigger-reload!))
                     (long debounce-delay-ms)
                     TimeUnit/MILLISECONDS)))

(defn start-file-watcher!
  "Start watching files for changes and trigger reload automatically.
  
  Args:
    watch-paths - Vector of paths to watch (e.g. [\"src\" \"resources/public\"])
    extensions  - Set of file extensions to trigger on (e.g. #{\"clj\" \"css\" \"js\"})
  
  The watcher:
  - Only triggers on :modify events
  - Filters by file extension
  - Automatically calls trigger-reload! on relevant changes
  
  If a watcher is already running, stops it first."
  [watch-paths extensions]
  (when @file-watcher
    (log/info :start-file-watcher! :stopping-existing)
    (println "Stopping existing file watcher...")
    (hawk/stop! @file-watcher))

  (log/info :start-file-watcher! :starting
            :paths watch-paths
            :extensions (sort extensions))
  (println "\n========================================")
  (println "🔍 Starting File Watcher")
  (println "========================================")
  (println "Watching paths:" watch-paths)
  (println "Extensions:    " (str/join ", " (sort extensions)))
  (println "========================================\n")

  (reset! file-watcher
          (hawk/watch!
           [{:paths watch-paths
             :handler (fn [ctx event]
                         ;; Only process :modify events
                        (when (= (:kind event) :modify)
                          (let [^File file (:file event)
                                path (.getPath file)
                                filename (.getName file)
                                ext (when (str/includes? filename ".")
                                      (last (str/split filename #"\.")))]

                             ;; Only trigger reload for relevant file types
                            (when (contains? extensions ext)
                              (log/info :file-watcher :change-detected
                                        :path path)
                              (schedule-debounced-reload!))))
                        ctx)}]))

  (log/info :start-file-watcher! :started)
  (println "✅ File watcher started\n")
  :watching)

(defn stop-file-watcher!
  "Stop the file watcher if running."
  []
  (if-let [watcher @file-watcher]
    (do
      (hawk/stop! watcher)
      (reset! file-watcher nil)
      (log/info :stop-file-watcher! :stopped)
      (println "File watcher stopped."))
    (do
      (log/debug :stop-file-watcher! :already-stopped)
      (println "File watcher not running."))))

;; ========================================
;; Ring Integration
;; ========================================

(defn reload-check-handler
  "HTTP handler for /dev/reload-check endpoint.
  
  Returns current reload timestamp as plain text.
  Includes aggressive no-cache headers to prevent browser caching.
  
  Browser JavaScript polls this endpoint and reloads if value changes."
  [_request]
  {:status 200
   :headers {"Content-Type" "text/plain"
             "Cache-Control" "no-cache, no-store, must-revalidate"
             "Pragma" "no-cache"
             "Expires" "0"}
   :body (str @last-reload-time)})

;; ========================================
;; JavaScript Generation
;; ========================================

(defn- dev-banner-html
  "Generate HTML/CSS for a fixed-position DEV banner in the upper-right corner.
  Uses inline styles so it works without any external CSS dependencies."
  []
  (str
   "<div id=\"br-dev-banner\" style=\""
   "position:absolute;top:8px;right:12px;"
   "background:rgba(38,38,32,0.85);color:#52B788;"
   "padding:4px 10px;border-radius:6px;"
   "font-family:monospace;font-size:10px;font-weight:700;"
   "letter-spacing:1.5px;text-transform:uppercase;"
   "z-index:999;pointer-events:none;"
   "backdrop-filter:blur(4px);"
   "border:1px solid rgba(82,183,136,0.2);"
   "\">DEV</div>"))

(defn- reload-script
  "Generate JavaScript code for browser auto-reload.

  The script:
  - Polls /dev/reload-check every 1000ms
  - Acts only on a 2xx answer whose whole body is a timestamp; a non-2xx
    status, any other body, or a network error never reloads and logs one
    console line once per kind of problem
  - Compares server timestamp to browser timestamp (greater-than check)
  - Gives applications an asynchronous, vetoable prepare lifecycle
  - Reloads only after every registered prepare promise succeeds
  - Handles fetch errors without reloading"
  []
  (str
   "let lastReloadTime = " @last-reload-time ";\n"
   "let brReloadTimerId = null;\n"
   "let brReloadPending = false;\n"
   "let brLastBlockedTime = null;\n"
   "async function brPrepareReload(reloadTime) {\n"
   "  const waits = [];\n"
   "  let vetoReason = null;\n"
   "  const detail = {\n"
   "    reloadTime,\n"
   "    reason: 'file-change-or-server-restart',\n"
   "    waitUntil(promise) { waits.push(Promise.resolve(promise)); },\n"
   "    veto(reason) { vetoReason = reason || 'application veto'; }\n"
   "  };\n"
   "  const event = new CustomEvent('browser-reload:prepare',\n"
   "    { detail, cancelable: true });\n"
   "  window.dispatchEvent(event);\n"
   "  if (event.defaultPrevented && !vetoReason) vetoReason = 'preventDefault';\n"
   "  if (vetoReason) throw new Error(vetoReason);\n"
   "  if (waits.length === 0) return;\n"
   "  const timeoutMs = Number(window.browserReloadGuardTimeoutMs || 10000);\n"
   "  const timeout = new Promise((_, reject) =>\n"
   "    setTimeout(() => reject(new Error('prepare timeout')), timeoutMs));\n"
   "  const results = await Promise.race([Promise.all(waits), timeout]);\n"
   "  if (results.some(result => result === false))\n"
   "    throw new Error('prepare returned false');\n"
   "}\n"
   ;; A reload needs positive evidence: a 2xx answer whose whole body is a
   ;; timestamp. A 404 page, an app's JSON error, an HTML login redirect or a
   ;; network error is NOT a change signal; reloading on it loops forever.
   ;; Each kind of problem logs one console line, once, then stays quiet.
   "const brProblemsLogged = new Set();\n"
   "function brProblemOnce(kind, message) {\n"
   "  if (brProblemsLogged.has(kind)) return;\n"
   "  brProblemsLogged.add(kind);\n"
   "  console.warn('browser-reload: ' + message + ' (reload disabled until it answers with a timestamp; logged once)');\n"
   "}\n"
   "async function brCheckReload() {\n"
   "  if (brReloadPending) return;\n"
   "  try {\n"
   "    const resp = await fetch('/dev/reload-check', { cache: 'no-store' });\n"
   "    if (!resp.ok) {\n"
   "      brProblemOnce('status', '/dev/reload-check answered HTTP ' + resp.status);\n"
   "      return;\n"
   "    }\n"
   "    const newTime = String(await resp.text()).trim();\n"
   "    if (!/^[0-9]{1,16}$/.test(newTime)) {\n"
   "      brProblemOnce('body', '/dev/reload-check answered a body that is not a timestamp');\n"
   "      return;\n"
   "    }\n"
   "    const parsedTime = Number(newTime);\n"
   "    if (parsedTime > lastReloadTime) {\n"
   "      brReloadPending = true;\n"
   "      try {\n"
   "        await brPrepareReload(parsedTime);\n"
   "        lastReloadTime = parsedTime;\n"
   "        console.log('🔄 Reloading after application settlement...');\n"
   "        window.location.reload();\n"
   "      } catch (e) {\n"
   "        if (brLastBlockedTime !== parsedTime) {\n"
   "          brLastBlockedTime = parsedTime;\n"
   "          console.warn('⏸ Reload blocked:', e);\n"
   "          window.dispatchEvent(new CustomEvent('browser-reload:blocked',\n"
   "            { detail: { reloadTime: parsedTime, error: String(e) } }));\n"
   "        }\n"
   "      } finally {\n"
   "        brReloadPending = false;\n"
   "      }\n"
   "    }\n"
   "  } catch (e) {\n"
   "    brProblemOnce('network', 'reload check failed: ' + e);\n"
   "  }\n"
   "}\n"
   "function brStartReloadPolling() {\n"
   "  if (brReloadTimerId !== null) return;\n"
   "  brCheckReload();\n"
   "  brReloadTimerId = setInterval(() => brCheckReload(), 1000);\n"
   "}\n"
   "function brStopReloadPolling() {\n"
   "  if (brReloadTimerId === null) return;\n"
   "  clearInterval(brReloadTimerId);\n"
   "  brReloadTimerId = null;\n"
   "}\n"
   "brStartReloadPolling();"))

(defn- inject-reload-script
  "Inject DEV banner and reload script into HTML body.

  Adds a DEV badge (fixed upper-right corner) and a <script> tag
  at the end of <body> that polls for changes."
  [html-body]
  (if (and html-body (str/includes? html-body "</body>"))
    (str/replace html-body
                 "</body>"
                 (str (dev-banner-html)
                      "<script>\n" (reload-script) "\n</script></body>"))
    html-body))

;; ========================================
;; Middleware
;; ========================================

(def reload-check-path
  "The path the injected script polls. wrap-reload-script answers it."
  "/dev/reload-check")

(defn- reload-check-request?
  [request]
  (and (= :get (:request-method request))
       (= reload-check-path (:uri request))))

(defn wrap-reload-script
  "Middleware that injects browser reload JavaScript into HTML responses.

  Also adds no-cache headers to ALL responses (HTML, CSS, JS, images) to
  prevent the browser from serving stale static resources after file changes.

  Answers GET /dev/reload-check itself (with reload-check-handler), so an
  application cannot forget the route the injected script depends on. An app
  route for that path is never reached, which is harmless: it would have
  returned the same answer.

  Only injects reload script if:
  - Response is HTML (Content-Type contains 'text/html')
  - Response body is a string
  - Body contains </body> tag

  Usage:
    (def app
      (-> handler
          (reload/wrap-reload-script)))

  The injected JavaScript polls /dev/reload-check and reloads on changes.

  Why no-cache headers are needed on ALL responses:
  - HTML: prevents infinite reload loops after server restart
  - CSS/JS: ensures browser fetches fresh files after edits
  - Without this, browser-reload detects the change and triggers a page
    reload, but the browser serves cached CSS/JS — user sees no change"
  [handler]
  (fn [request]
    (let [response (if (reload-check-request? request)
                     (reload-check-handler request)
                     (handler request))]
      (if response
        (let [content-type (str (get-in response [:headers "Content-Type"]))
              is-html? (and (string? (:body response))
                            (or (str/blank? content-type)
                                (str/includes? content-type "text/html")))]
          (cond-> response
            ;; Inject reload script into HTML
            is-html? (update :body inject-reload-script)
            ;; No-cache on ALL responses in dev mode
            true (assoc-in [:headers "Cache-Control"] "no-store, must-revalidate")))
        response))))

;; REPL Development Helpers
;; ========================================

(comment
  ;; Manual trigger from REPL
  (trigger-reload!)

  ;; Start watcher
  (start-file-watcher! ["src" "resources/public"]
                       #{"clj" "css" "js" "html"})

  ;; Stop watcher
  (stop-file-watcher!)

  ;; Check watcher status
  @file-watcher)
