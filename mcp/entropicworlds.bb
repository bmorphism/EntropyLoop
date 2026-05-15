#!/usr/bin/env bb
;; entropicworlds.bb — start one EntropyLoop QRNG MCP server per world,
;; with graceful tier-fallback per the canonical degradation chain:
;;
;;   tier 1  ▸  local Pico via USB           (true quantum, phase-diffusion)
;;   tier 2  ▸  Tailscale-paired TRNG host    (a↔z   b↔y   c↔x)
;;   tier 3  ▸  CUDA TRNG on the gb10 node    (any letter)
;;
;; Letter ↔ device association is asserted in ~/.topos/.env:
;;   WORLD_{A,B,C}_USB_DEVICE  WORLD_{A,B,C}_PORT  WORLD_{A,B,C}_URI
;;   WORLD_{Z,Y,X}_TS_HOST    WORLD_{Z,Y,X}_TS_PORT
;;   GB10_TRNG_HOST           GB10_TRNG_PORT
;;
;; usage:
;;   bb entropicworlds.bb a            ; start world://a with auto-degradation
;;   bb entropicworlds.bb b
;;   bb entropicworlds.bb c
;;   bb entropicworlds.bb status       ; show tier health for the fleet
;;   bb entropicworlds.bb fleet        ; alias for status

(ns entropicworlds
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str])
  (:import (java.net Socket InetSocketAddress)))

(def env-path
  ;; ENV file lookup order:
  ;;   1. $ENTROPICWORLDS_ENV (explicit override)
  ;;   2. ./entropicworlds.env  (alongside the script)
  ;;   3. ~/.topos/.env         (bmorphism-style default)
  (or (System/getenv "ENTROPICWORLDS_ENV")
      (let [local (str (-> *file* fs/parent str) "/entropicworlds.env")]
        (when (fs/exists? local) local))
      (str (System/getProperty "user.home") "/.topos/.env")))
(def script-dir (-> *file* fs/parent str))
(def py-server  (str script-dir "/qrng_mcp_server.py"))
(def venv-py    (str script-dir "/.venv/bin/python3"))

(def degrade-pair {"A" "Z", "B" "Y", "C" "X"})

;; ── env-file parsing ──────────────────────────────────────────────────
(defn parse-env-file [path]
  (->> (slurp path)
       str/split-lines
       (keep #(when-let [m (re-matches #"^\s*export\s+([A-Za-z_][A-Za-z0-9_]*)=\"?([^\"\n]*)\"?\s*$" %)]
                [(nth m 1) (nth m 2)]))
       (into {})))

;; ── probes ────────────────────────────────────────────────────────────
(defn device-present? [path]
  (boolean (and path (fs/exists? path))))

(defn tcp-reachable? [host port]
  (try
    (with-open [s (Socket.)]
      (.connect s (InetSocketAddress. ^String host ^int port) 1500)
      true)
    (catch Exception _ false)))

(defn tailscale-reachable? [host]
  (try
    (let [{:keys [exit]} (p/sh {:out :string :err :string :timeout 3000}
                                "tailscale" "ping" "--c" "1" "--timeout" "2s" host)]
      (zero? exit))
    (catch Exception _ false)))

(defn port-listening? [port]
  (when port
    (try
      (let [{:keys [exit]} (p/sh {:out :string :err :string}
                                  "bash" "-c"
                                  (format "lsof -nP -iTCP:%d -sTCP:LISTEN >/dev/null 2>&1" port))]
        (zero? exit))
      (catch Exception _ false))))

;; ── binding lookup ────────────────────────────────────────────────────
(defn primary-binding [env letter]
  (let [U (str/upper-case (name letter))]
    {:letter (str/lower-case U)
     :uri    (get env (str "WORLD_" U "_URI"))
     :dev    (get env (str "WORLD_" U "_USB_DEVICE"))
     :port   (some-> (get env (str "WORLD_" U "_PORT")) parse-long)}))

(defn tailscale-binding [env letter]
  (let [peer (degrade-pair (str/upper-case (name letter)))]
    {:peer peer
     :host (get env (str "WORLD_" peer "_TS_HOST"))
     :port (some-> (get env (str "WORLD_" peer "_TS_PORT")) parse-long)
     :uri  (str "world://" (str/lower-case peer))}))

(defn gb10-binding [env]
  {:host (get env "GB10_TRNG_HOST")
   :port (some-> (get env "GB10_TRNG_PORT") parse-long)})

;; ── tier strategies ───────────────────────────────────────────────────
(defn tier1-pico [env letter]
  (let [{:keys [dev port uri]} (primary-binding env letter)]
    {:tier :pico
     :ok?  (device-present? dev)
     :detail (format "%s ← USB %s :%s" uri (or dev "—") (or port "—"))
     :exec (fn []
             (when-not (fs/exists? venv-py)
               (binding [*out* *err*]
                 (println (format "missing venv at %s — run setup_mcp.sh first" venv-py)))
               (System/exit 4))
             (println (format "%s  ▸  tier 1 (Pico)  USB=%s  HOST=127.0.0.1:%d" uri dev port))
             (let [proc (p/process {:env (merge (into {} (System/getenv))
                                                 {"USB_DEVICE" dev
                                                  "USB_BAUD"   "115200"
                                                  "HOST"       "127.0.0.1"
                                                  "PORT"       (str port)})
                                     :dir script-dir
                                     :inherit true}
                                    venv-py py-server)]
               (System/exit (:exit @proc))))}))

(defn tier2-tailscale [env letter]
  (let [{:keys [host port uri peer]} (tailscale-binding env letter)
        local-port (:port (primary-binding env letter))]
    {:tier :tailscale
     :ok?  (and host port (tailscale-reachable? host))
     :detail (format "%s ← tailscale %s:%s" uri (or host "—") (or port "—"))
     :exec (fn []
             (binding [*out* *err*]
               (println (format "tier 2 stub: would forward world://%s ← tailscale://%s:%d → :%d"
                                (str/lower-case (name letter)) host port (or local-port 0)))
               (println "  no proxy yet — drop in mcp-proxy or entropic-forwarder.bb to enable"))
             (System/exit 5))}))

(defn tier3-gb10 [env letter]
  (let [{:keys [host port]} (gb10-binding env)
        local-port (:port (primary-binding env letter))]
    {:tier :gb10-cuda
     :ok?  (and host port (tcp-reachable? host port))
     :detail (format "world://%s ← gb10 %s:%s" (str/lower-case (name letter)) (or host "—") (or port "—"))
     :exec (fn []
             (binding [*out* *err*]
               (println (format "tier 3 stub: would forward world://%s ← cuda-trng://%s:%d → :%d"
                                (str/lower-case (name letter)) host port (or local-port 0)))
               (println "  no proxy yet — drop in mcp-proxy or entropic-forwarder.bb to enable"))
             (System/exit 6))}))

(defn strategies-for [env letter]
  [(tier1-pico       env letter)
   (tier2-tailscale  env letter)
   (tier3-gb10       env letter)])

;; ── commands ──────────────────────────────────────────────────────────
(defn cmd-status [env]
  (println "── EntropyLoop fleet status ──")
  (doseq [letter [:a :b :c]]
    (let [{:keys [uri port]} (primary-binding env letter)
          live? (port-listening? port)]
      (println (format "  %s  (server :%s %s)"
                       uri (or port "—") (if live? "LIVE" "down")))
      (doseq [{:keys [tier ok? detail]} (strategies-for env letter)]
        (println (format "    %-12s  %s  %s"
                         (name tier) (if ok? "✓" "✗") detail))))))

(defn cmd-start [env letter]
  (let [strats (strategies-for env letter)
        winner (some #(when (:ok? %) %) strats)]
    (if winner
      ((:exec winner))
      (do (binding [*out* *err*]
            (println (format "no tier available for world://%s — all probes failed"
                             (str/lower-case (name letter))))
            (doseq [{:keys [tier detail]} strats]
              (println (format "  ✗ %-12s  %s" (name tier) detail))))
          (System/exit 7)))))

(defn -main [& args]
  (when-not (fs/exists? env-path)
    (binding [*out* *err*] (println (format "no env file at %s" env-path)))
    (System/exit 2))
  (let [env (parse-env-file env-path)
        [cmd] args]
    (case cmd
      ("a" "A")              (cmd-start env :a)
      ("b" "B")              (cmd-start env :b)
      ("c" "C")              (cmd-start env :c)
      ("status" "fleet" nil) (cmd-status env)
      (do (binding [*out* *err*]
            (println "usage: bb entropicworlds.bb <a|b|c|status>"))
          (System/exit 64)))))

(apply -main *command-line-args*)
