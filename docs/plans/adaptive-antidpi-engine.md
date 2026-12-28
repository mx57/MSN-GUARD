# Anti-DPI Adaptive Engine ("Chameleon") — Implementation Plan

> Target repo: MSN-GUARD (branch `feature/phase1-3.4.5`, base upstream v3.4.5).
> Author of plan: coding agent. Status: DESIGN, ready to implement.
> Scope: Kotlin layer only. **No Rust core changes** (`libaether.so` is CI-built;
> on-device builds use prebuilt natives — see `-PusePrebuiltNative`).

---

## 0. Executive summary

Build a closed learning loop that replaces manual transport tweaking:

```
connect attempt (arm = preset)
        │
        ▼
ProbeCollector ──► NetworkFingerprinter ──► context vector
        │                                       │
        ▼                                       ▼
ReachabilityOracle (reward: real target reachable?)   EvolutionEngine
        │                                       ▲   (contextual bandit,
        └────────── reward ─────────────────────┘    Thompson Sampling)
                                                │
                                                ▼
                                        PresetStore (per SSID/ASN profile)
                                                │
                                                ▼
                                next connect starts from winning preset
```

**Deliberately NOT in scope (rejected by design review):**
- On-device LLM (llama.cpp) in the decision loop — wrong tool: no access to
  DPI internals (client only sees outcomes), seconds of latency, 0.3–0.8 GB
  RAM in a persistent VPN service, non-deterministic verdicts break tunnel
  rotation. LLM may later be used OFFLINE to analyse aggregated failure
  reports — never online.
- Full combinatorial sweep of chains — active scanning raises provider
  suspicion (field-documented: providers sharpen filtering after probe
  storms). Exploration is budgeted per session (§5).
- Genetic algorithms — search space is small (tens of axes) and each fitness
  evaluation costs real network time and risk. Contextual bandits /
  Bayesian optimisation are the modern fit for expensive evaluations.

---

## 1. Architecture components (all new files under `com/msnguard/vpn/adaptive/`)

### 1.1 `ProbeCollector.kt`
Collects raw per-attempt observations (no interpretation):
- `connectOutcome`: OK / TIMEOUT / RST / SLOW_HANDSHAKE / TLS_FAIL / QUIC_FAIL
- timings: DNS resolve, TCP connect, TLS/QUIC handshake, first byte, TTFB of
  target probe, measured throughput (use existing `SpeedtestManager` probe,
  3–5 s budget), MTU discovery result (existing `MtuProbe`)
- which stage failed (maps 1:1 onto existing engine log lines — subscribe to
  `ConnectionLog`/`onEngineLog` rather than new JNI)
- ambient context: SSID, `ConnectivityManager` network caps, cell ASN
  (reuse `CoreConfig.NetworkSurvey`), time-of-day bucket, recent outage flags

### 1.2 `NetworkFingerprinter.kt` (deterministic, ~pure Kotlin)
Reduces observations to a small **context vector** (~16 dims), e.g.:
- udp443Alive, quicHandshakeOk, tcp443Ok, altPortsOk[500/4500/1701/8095/2408],
  sniBlocked(www.cloudflare.com), tlsFragmentHelped, echOk, h2Ok, h3Ok,
  resetBurstDetected, postHandshakeThrottle (bps ratio vs. first 2 s),
  avgRttMs, ipv6Ok
Computed from a **single cheap passive pass** (the existing connect attempt
itself) plus at most 2–3 micro-probes. No ML needed to build the vector;
vector IS the "DPI profile". Persisted per (SSID|ASN) with TTL.

### 1.3 `ReachabilityOracle.kt` — the reward function
The single most important design decision: **"connected" is not the goal;
"the censored target works" is.**
- Probe set (config in `RemotePolicy`, fallback local): fetch HEAD/GET of
  geoblocked/sanctioned hosts already in `policy.json` (`geoblocked` list) +
  a couple of canonical hard targets (e.g. `www.youtube.com/generate_204`
  analogues). Probe **through the tunnel** (socks port) with 5 s budget each.
- Reward ∈ [0,1]: `0.6·targetsReachableFraction + 0.3·throughputScore +
  0.1·(1/handshakeLatency normalized)`. Zero targets reachable ⇒ reward ≤ 0.2
  even if tunnel is up (this kills "connected but useless" false positives).
- **Privacy**: probes go to neutral endpoints (204-style), no user traffic
  touched, results stored locally only.

### 1.4 `EvolutionEngine.kt` — contextual bandit (Thompson Sampling)
- **Arms**: preset = combination of
  `transport ∈ {masque, wireguard, gool, mim, psiphon, tor, shard, lantern}`
  × `outerPort` × `sni ∈ {default, rotated fronting}` × `frag {on/off}` ×
  `ech {auto,off}` × `tunEngine {hev,zeptun,badvpn}`.
  Prune to a curated set of ~24–40 arms (combinatorially sane; whitelist, not
  free product) — see `ArmCatalog.kt`.
- **Model per network context**: each (SSID|ASN) keeps its own Beta/Normal
  posterior per arm. Cold start: uniform priors + global backoff to a
  device-wide model (transfer between networks).
- **Selection**: Thompson sample per arm → argmax. Exploitation with bounded
  exploration; `p_draw` = probability of drawing a non-greedy arm, decaying
  with confidence.
- **Safety rails**: never draw an arm twice in one session if it already
  hard-failed; max 3 exploratory connects per session (anti-suspicion
  budget); after a working arm is found, stop exploring (working tunnel beats
  perfect one — house rule, matches existing chase semantics).
- Implementation notes: pure Kotlin, ~200 lines; no external ML deps
  (rejection sampling from Beta is trivial). Unit-testable determinism with
  seeded RNG.

### 1.5 `PresetStore.kt`
- Key: `profile_<hash(SSID|ASN|carrierClass)>` in `profiled()` prefs
  (multi-profile aware — reuse `Profiles`).
- Value: winning arm JSON + confidence + timestamp + last reward vector.
- On connect: if a preset exists → apply it **first** (skip ladder);
  if it fails hard (reward < 0.2 twice in a row) → demote to exploration for
  this session, keep the preset marked `suspect` (soft delete, not wipe).
- Export/import via existing `SettingsBackup` mechanics.

### 1.6 `AdaptiveSupervisor.kt` (service-side, ~150 lines)
Owns the loop lifecycle; hooks into `MsnGuardVpnService.startTunnel` as an
**optional pre-step** (feature-flagged, default ON only for `auto` transport
mode). Watchdog: if the loop adds >2 s to time-to-connect, bypass it.

---

## 2. Integration points (existing code — minimal-touch)

| New component | Reuses | Touches |
|---|---|---|
| ProbeCollector | `ConnectionLog`, engine log lines, `SpeedtestManager`, `MtuProbe` | none |
| Fingerprinter | `CoreConfig.NetworkSurvey`, existing env-var plumbing | reads only |
| Oracle | socks port of active engine, `policy.json` geoblocked list | `RemotePolicy` (add `probe_targets` field, backward-compatible parse) |
| EvolutionEngine | — | new only |
| PresetStore | `profiled()`, `SettingsBackup` | new only |
| Supervisor | `startTunnel` entry, `AUTO_SCAN_LADDER` semantics | one guarded block (~40 lines) at the top of `startTunnel` |

Environment application stays 100% through the **existing** `CoreConfig.env()`
map: presets are translated to prefs (`warp_scanner_mode`, `AETHER_MASQUE_SNI`
setter, `tun_engine`, transport `default_protocol`, etc.) before the normal
config build. No Rust/env changes needed.

---

## 3. Data model (JSON, local-only)

```json
{
  "schema": 1,
  "net": {"key": "ssid_or_asn_hash", "class": "wifi|cell", "asn": 12345},
  "fingerprint": {"v": [0,1,0,1,...], "ts": 1733...},
  "arms": [
    {"id": "masque.h2.frag.port443.sniWWW.hev",
     "n": 12, "successes": 9, "rewardSum": 7.4, "lastUsed": 1733...}
  ],
  "preset": {"armId": "...", "confidence": 0.91},
  "sessionBudget": {"explorationsLeft": 3}
}
```

---

## 4. Testing plan
1. Unit: `NetworkFingerprinter` (fixture logs → vector), `EvolutionEngine`
   (seeded RNG: exploit convergence, budget enforcement, cold start),
   `ReachabilityOracle` (mock sockets), `PresetStore` (roundtrip, demotion).
2. Integration (device, debug build): scripted fake engine logs → assert
   arm selection sequence; fake socks listener → oracle reward.
3. Field: log-only mode for 1 release (`AdaptiveLog` tag), measure
   time-to-connect and first-connect success rate before/after; enable
   decision mode behind a setting toggle.

---

## 5. Anti-suspicion budget (critical safety property)
- ≤ 3 exploratory connects per user-initiated session; ≤ 12 per 24 h per
  network key (hard cap, persisted).
- Probes use neutral endpoints, human-like intervals (jitter 0.5–2 s), no
  port-knocking sweeps. Never re-probe a port that answered RST twice.
- If the network answers *everything* fine (no censorship detected: context
  vector ~ all-green), the engine stands down entirely — no probing at all.

---

## 6. Phased delivery
- **P0 (this repo, Kotlin-only, buildable locally):** ProbeCollector,
  Fingerprinter, Oracle, PresetStore + manual preset picker UI. No learning.
- **P1:** EvolutionEngine (Thompson) + Supervisor + log-only mode. Measure.
- **P2:** enable decision mode (default: auto transport only), session
  budget, demotion logic. Ship behind setting.
- **P3 (optional, requires CI Rust build):** traffic-shape padding in the
  core; feed its effectiveness as one more arm axis.
- **P4 (optional, offline):** aggregate anonymised failure reports;
  author-side analysis (optionally LLM-assisted, server-side, never
  on-device).

## 7. Non-goals / guardrails
- No on-device LLM in the loop (latency/RAM/determinism — see §0).
- No widening of MASQUE candidate CIDRs beyond the engine's own pools
  (upstream field rule; a Ptech-style override already proved harmful).
- No fabricated geo-IP seeds; presets reference only engine-reachable
  parameters.
- No probing that touches user traffic or personal data.
