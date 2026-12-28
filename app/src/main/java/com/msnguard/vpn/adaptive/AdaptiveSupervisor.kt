package com.msnguard.vpn.adaptive

import android.content.Context

/**
 * The P0 supervisor: connects the adaptive components to the app WITHOUT
 * touching the connect flow yet (plan §6: P0 is observe-and-persist only).
 *
 * What runs today:
 *  - [onConnectAttempt]: fingerprint the network (cheap, cached, passive).
 *  - [onTunnelVerified]: run the ReachabilityOracle through the engine's
 *    SOCKS listener, feed the verdict to the bandit, persist it per network,
 *    and record a connection log line the next P1 step will act on.
 *
 * What deliberately does NOT run today: selecting and applying presets. That
 * is P1, behind a setting, after a log-only release has proven the loop's
 * measurements. The supervisor's API already has the shape P1 needs, so the
 * later change is a call site, not a redesign.
 *
 * All entry points are blocking (oracle: up to ~4 probes × 5 s + throughput)
 * and MUST be called from a background thread. They never throw.
 */
object AdaptiveSupervisor {

    private const val TAG = "Adaptive"

    /**
     * Called when a connect attempt starts, before the engine is raised.
     * Builds (or loads the cached) network fingerprint. [logTail] is the
     * recent engine log the fingerprint's passive axes are derived from.
     */
    fun onConnectAttempt(context: Context, logTail: List<String>): NetKey.Net {
        val net = runCatching { NetKey.current(context) }.getOrNull()
            ?: NetKey.Net("unknown", "unknown", 0L)
        runCatching {
            NetworkFingerprinter.fingerprint(context, net, logTail)
        }
        return net
    }

    /**
     * Called once the tunnel is verified up by the existing machinery. Runs
     * the oracle through [socksPort], updates the bandit and the per-network
     * document, and writes one log line the P1 decision mode will key on.
     *
     * @param armId the preset in effect for this attempt (P0: the transport
     *   the user picked, as an arm id from [ArmCatalog] when it matches).
     */
    fun onTunnelVerified(context: Context, net: NetKey.Net, socksPort: Int, armId: String?) {
        runCatching {
            val verdict = ReachabilityOracle.measure(socksPort)
            val engine = loadEngine(context, net)
            if (armId != null) engine.observe(armId, verdict)
            AdaptiveStore.update(context, net) { doc ->
                doc.put("engine", engine.toJson())
                doc.put("lastVerdict", org.json.JSONObject()
                    .put("armId", armId ?: "")
                    .put("score", verdict.score)
                    .put("reachable", verdict.reachable)
                    .put("probed", verdict.probed)
                    .put("kbps", verdict.kbps)
                    .put("ts", System.currentTimeMillis()))
                doc
            }
            val champion = engine.champion()
            com.msnguard.vpn.ConnectionLog.record(
                "$TAG verdict: score=%.2f reachable=%d/%d %dkbps arm=%s%s".format(
                    verdict.score, verdict.reachable, verdict.probed, verdict.kbps,
                    armId ?: "-",
                    champion?.let { " champion=${it.first}(%.2f)".format(it.second) } ?: "",
                )
            )
        }.onFailure {
            com.msnguard.vpn.ConnectionLog.record("$TAG failed: ${it.message}")
        }
    }

    /**
     * P1 hook, already implemented so the later switch is one call site:
     * returns the arm the engine would try next on this network, or the saved
     * preset when it is confident. P0 never calls it from the connect flow.
     */
    fun suggestNext(context: Context, net: NetKey.Net): EvolutionEngine.Arm? {
        return runCatching {
            val doc = AdaptiveStore.read(context, net)
            val engine = loadEngine(context, net)
            // A confident champion beats exploration.
            val (champId, mean) = engine.champion() ?: return null
            if (mean < CHAMPION_MIN) return null
            if (doc?.optJSONObject("preset")?.optString("armId") == champId) return ArmCatalog.byId(champId)
            ArmCatalog.byId(champId)
        }.getOrNull()
    }

    private fun loadEngine(context: Context, net: NetKey.Net): EvolutionEngine {
        val engine = EvolutionEngine()
        AdaptiveStore.read(context, net)?.optJSONObject("engine")?.let { engine.fromJson(it) }
        return engine
    }

    private const val CHAMPION_MIN = 0.6
}
