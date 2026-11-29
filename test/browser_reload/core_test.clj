(ns browser-reload.core-test
  (:require [browser-reload.core :as reload]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- json-str
  "Tiny JSON writer for the harness scenarios (keeps the library dependency-free)."
  [x]
  (cond
    (map? x) (str "{" (str/join "," (map (fn [[k v]] (str (json-str (name k)) ":" (json-str v))) x)) "}")
    (sequential? x) (str "[" (str/join "," (map json-str x)) "]")
    (string? x) (str "\"" (-> x (str/replace "\\" "\\\\") (str/replace "\"" "\\\"")) "\"")
    :else (str x)))

(defn- read-json
  "Reads the harness report's two counts."
  [s]
  {:reloads (some-> (re-find #"\"reloads\":(\d+)" s) second parse-long)
   :consoleLines (some-> (re-find #"\"consoleLines\":(\d+)" s) second parse-long)
   :lines s})

(def ^:private reload-script #'reload/reload-script)
(def ^:private inject-reload-script #'reload/inject-reload-script)

(deftest reload-is-guarded-by-an-async-vetoable-lifecycle
  (let [script (reload-script)]
    (testing "applications can settle durable state before navigation"
      (is (str/includes? script "browser-reload:prepare"))
      (is (str/includes? script "waitUntil(promise)"))
      (is (str/includes? script "await brPrepareReload(parsedTime)")))
    (testing "failure is fail-closed and visible"
      (is (str/includes? script "browser-reload:blocked"))
      (is (str/includes? script "prepare timeout"))
      (is (< (.indexOf script "await brPrepareReload(parsedTime)")
             (.indexOf script "window.location.reload()"))))))

(deftest polling-has-an-effective-stop-operation
  (let [script (reload-script)]
    (is (str/includes? script "function brStopReloadPolling()"))
    (is (str/includes? script "clearInterval(brReloadTimerId)"))
    (is (str/includes? script "setInterval(() => brCheckReload(), 1000)"))
    (is (not (str/includes? script "setInterval(brCheckReload, 1000)"))
        "the interval must not retain an unreplaceable callback reference")))

(deftest injection-preserves-the-guarded-runtime
  (let [html (inject-reload-script "<html><body><main>Hi</main></body></html>")]
    (is (str/includes? html "browser-reload:prepare"))
    (is (str/includes? html "brStopReloadPolling"))
    (is (str/includes? html "<main>Hi</main>"))))

;; ----------------------------------------------------------------------------
;; The reload loop that cannot happen (2026-11-28). An app that never added the
;; /dev/reload-check route answered the poll with its own JSON 404; the script
;; read that as "changed" and reloaded the page every second, forever. Two
;; guards, tested independently: the script needs positive evidence to reload,
;; and the middleware answers the route itself.

(defn- run-script
  "Run the real injected script in node against a scenario; return its report."
  [scenario]
  (let [script-file (doto (java.io.File/createTempFile "browser-reload" ".js") (.deleteOnExit))
        _ (spit script-file (reload-script))
        {:keys [exit out err]} (shell/sh "node" "test/browser_reload/reload_script_harness.mjs"
                                         (.getPath script-file) (json-str scenario))]
    (is (zero? exit) (str "node harness failed (node is required for these tests): " err))
    (read-json out)))

(def ^:private later "A timestamp far after any page's own." "99999999999999")

(deftest script-reloads-only-on-a-2xx-timestamp
  (testing "a newer timestamp in a 200 reloads, once"
    (is (= 1 (:reloads (run-script {:answers [{:status 200 :body later}] :checks 1})))))
  (testing "the same timestamp never reloads and logs nothing"
    (let [r (run-script {:answers [{:status 200 :body (str @reload/last-reload-time)}] :checks 5})]
      (is (= 0 (:reloads r)))
      (is (= 0 (:consoleLines r)))))
  (doseq [[label answer] [["the app's JSON 404 (the 2026-11-28 loop)" {:status 404 :body "{\"error\":\"not found\"}"}]
                          ["a 404 whose body is a bigger number" {:status 404 :body later}]
                          ["a 500 whose body is a bigger number" {:status 500 :body later}]
                          ["a 200 HTML page (a login redirect)" {:status 200 :body "<html><body>Sign in</body></html>"}]
                          ["a 200 body that only starts with digits" {:status 200 :body (str later " not a timestamp")}]
                          ["an empty 200 body" {:status 200 :body ""}]
                          ["a network error" {:reject "Failed to fetch"}]]]
    (testing (str label ": no reload, one console line across ten polls")
      (let [r (run-script {:answers [answer] :checks 10})]
        (is (= 0 (:reloads r)) label)
        (is (= 1 (:consoleLines r)) (str label " " (:lines r)))))))

(deftest a-bad-answer-does-not-disable-reload-for-good
  (testing "after a 404, a later real timestamp still reloads"
    (is (= 1 (:reloads (run-script {:answers [{:status 404 :body "nope"}
                                              {:status 200 :body later}]
                                    :checks 2}))))))

(deftest middleware-answers-the-reload-check-route-itself
  (let [app-404 (fn [_] {:status 404 :headers {"Content-Type" "application/json"}
                         :body "{\"error\":\"not found\"}"})
        app (reload/wrap-reload-script app-404)]
    (testing "an app that forgot the route still gets the timestamp"
      (let [resp (app {:request-method :get :uri "/dev/reload-check"})]
        (is (= 200 (:status resp)))
        (is (= (str @reload/last-reload-time) (:body resp)))
        (is (re-matches #"[0-9]+" (:body resp)))))
    (testing "other paths and methods still reach the app"
      (is (= 404 (:status (app {:request-method :get :uri "/other"}))))
      (is (= 404 (:status (app {:request-method :post :uri "/dev/reload-check"})))))
    (testing "an app that already routes it keeps working with the same answer"
      (let [routed (reload/wrap-reload-script
                    (fn [req] (if (= "/dev/reload-check" (:uri req))
                                (reload/reload-check-handler req)
                                {:status 200 :headers {"Content-Type" "text/html"} :body "<html><body></body></html>"})))]
        (is (= (str @reload/last-reload-time)
               (:body (routed {:request-method :get :uri "/dev/reload-check"}))))
        (is (str/includes? (:body (routed {:request-method :get :uri "/"})) "brCheckReload"))))))
