# Changelog

All notable changes to browser-reload will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.0.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Fixed
- The injected script can no longer reload in a loop on a bad answer. It reloads
  only on a 2xx response whose whole body is a newer timestamp; a non-2xx status,
  a non-timestamp body or a network error does nothing and logs one console line
  once per kind of problem. (An app that never routed `/dev/reload-check` got its
  own JSON 404 back and, on older versions, reloaded every second forever.)

### Added
- `wrap-reload-script` answers `GET /dev/reload-check` itself, so the route can
  no longer be forgotten. Existing app routes for it keep working and can be deleted.
- Behavioural tests that run the real injected script in node (node required for
  `clojure -M:test`).
- Vetoable `browser-reload:prepare` lifecycle with asynchronous `waitUntil`
  settlement and a fail-closed timeout before page navigation.
- `browser-reload:blocked` event for visible application feedback.
- Effective `brStartReloadPolling()` and `brStopReloadPolling()` controls.

### Changed
- **BREAKING**: `wrap-reload-script` now automatically includes no-cache headers
  - No need to use separate `wrap-no-cache` middleware anymore
  - Prevents infinite reload loops after server restart by default
  - Simplifies setup: just use `wrap-reload-script` alone

### Removed
- `wrap-no-cache` middleware (functionality now integrated into `wrap-reload-script`)

### Migration Guide

**Before:**
```clojure
(def app-dev
  (-> #'app
      reload/wrap-no-cache           ;; No longer needed
      reload/wrap-reload-script
      (wrap-reload {:dirs ["src" "resources"]})))
```

**After:**
```clojure
(def app-dev
  (-> #'app
      reload/wrap-reload-script      ;; Now includes no-cache automatically
      (wrap-reload {:dirs ["src" "resources"]})))
```

## [0.1.0] - 2024-11-02

### Added
- Initial release: browser-reload library
- Browser auto-reload via file watching + HTTP polling
- Ring middleware (`wrap-reload-script`)
- File watcher integration (`start-file-watcher!`)
- Manual REPL trigger (`trigger-reload!`)
- Zero-config setup for Ring/Reitit apps
- `wrap-no-cache` middleware to prevent reload loops
