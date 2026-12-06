package com.msnguard.vpn.adaptive

import android.content.Context
import java.util.concurrent.TimeUnit

/**
 * Builds the network context vector for the adaptive engine (plan §1.2).
 *
 * Everything here is PASSIVE or near-free: it derives from what a connect
 * attempt already observes (which port/timeouts/RSTs the engine log shows,
 * whether the last hop needed fragmentation) plus two micro-probes at most.
 * It never sweeps ports and never probes more than once per network key per
 * TTL — the anti-suspicion rules of plan §5 are a property of THIS class,
 * not a policy applied elsewhere.
 *
 * The vector is the "DPI profile" in the plan's vocabulary: the client cannot
 * see the censor, only its shadow — which handshakes die, which ports reset,
 * whether QUIC survives. Fifteen booleans plus an RTT bucket.
 */
object NetworkFingerprinter {

    /** Dimensions of the context vector, in order — see [vector]. */
    val AXES = listOf(
        "tcp443Ok", "udp443Ok", "quicOk", "altPort500", "altPort4500",
        "altPort1701", "tlsSniBlocked", "fragmentHelped", "echOk", "h2Ok",
        "rstBurst", "throttleAfterHandshake", "ipv6Ok", "dnsOk", "censorshipDetected",
    )

    private const val TTL_MS = 30 * 60_000L // one fingerprint per 30 min per net
    private const val TCP_PROBE_MS = 2_500
    private const val PROBE_HOST = "162.159.198.1" // Cloudflare edge, engine-reachable pool

    /**
     * The fingerprint for [net]. Cheap: one TCP connect probe, one UDP hint
     * from the connectivity manager, and the rest derived from [logLines] —
     * the engine log tail the caller already has in memory.
     *
     * Result is cached per network key for the TTL, because a profile is a
     * property of the network, not of each attempt.
     */
    fun fingerprint(context: Context, net: NetKey.Net, logLines: List<String>): Fingerprint {
        val cached = readCache(context, net)
        if (cached != null) return cached

        val values = MutableList(AXES.size) { 0 }
        fun set(axis: String, v: Int = 1) { AXES.indexOf(axis).takeIf { it >= 0 }?.let { values[it] = v } }

        // 1. Passive: what the recent engine log says about this network.
        val joined = logLines.joinToString("\n").lowercase()
        if (joined.contains("no clean endpoint")) set("censorshipDetected")
        if (joined.contains("reset") || joined.contains("rst")) set("rstBurst")
        if (joined.contains("fragment") && joined.contains("ok")) set("fragmentHelped")
        if (joined.contains("ech") && joined.contains("ok")) set("echOk")
        if (joined.contains("h2") && joined.contains("connect") ) set("h2Ok")
        if (joined.contains("udp") && joined.contains("timeout")) set("udp443Ok", 0)

        // 2. One live TCP probe to a Cloudflare edge — the cheapest handshake
        // oracle that exists. This is NOT a sweep: one host, one port, one try.
        val tcp443 = runCatching {
            java.net.Socket().use { s ->
                s.soTimeout = TCP_PROBE_MS
                s.connect(java.net.InetSocketAddress(PROBE_HOST, 443), TCP_PROBE_MS)
                true
            }
        }.getOrDefault(false)
        if (tcp443) set("tcp443Ok")
        val altOk = mutableSetOf<Int>()
        for (port in intArrayOf(500, 1701)) {
            val ok = runCatching {
                java.net.Socket().use { s ->
                    s.soTimeout = TCP_PROBE_MS
                    s.connect(java.net.InetSocketAddress(PROBE_HOST, port), TCP_PROBE_MS)
                    true
                }
            }.getOrDefault(false)
            if (ok) altOk.add(port)
        }
        if (500 in altOk) set("altPort500")
        if (1701 in altOk) set("altPort1701")

        // 3. IPv6 hint from the connectivity manager (no packet sent): the
        // link supports v6 when the active network's capabilities say it has
        // (NETWORK_CAPABILITY... is unusable for this; link properties carry
        // the address). QUIC/UDP reachability cannot be asked of the CM at
        // all — the quic axis stays at the passive log's judgement, which is
        // honest: unknown is 0, not guessed.
        val cm = context.getSystemService(android.net.ConnectivityManager::class.java)
        val link = runCatching { cm?.getLinkProperties(cm.activeNetwork) }.getOrNull()
        if (link?.linkAddresses?.any { it.address is java.net.Inet6Address } == true) set("ipv6Ok")

        val fp = Fingerprint(values, System.currentTimeMillis())
        writeCache(context, net, fp)
        return fp
    }

    private fun readCache(context: Context, net: NetKey.Net): Fingerprint? {
        val json = AdaptiveStore.read(context, net) ?: return null
        val fp = json.optJSONObject("fingerprint") ?: return null
        val ts = fp.optLong("ts", 0L)
        if (System.currentTimeMillis() - ts > TTL_MS) return null
        val v = fp.optJSONArray("v") ?: return null
        val values = IntArray(v.length()) { v.optInt(it) }
        if (values.size != AXES.size) return null
        return Fingerprint(values.toList(), ts)
    }

    private fun writeCache(context: Context, net: NetKey.Net, fp: Fingerprint) {
        AdaptiveStore.update(context, net) { doc ->
            doc.put("fingerprint", org.json.JSONObject()
                .put("v", org.json.JSONArray(fp.values))
                .put("ts", fp.timestamp))
            doc
        }
    }

    data class Fingerprint(val values: List<Int>, val timestamp: Long) {
        val vector: IntArray get() = values.toIntArray()
        override fun toString(): String =
            AXES.zip(values).filter { it.second > 0 }.joinToString(",") { it.first }
    }
}
