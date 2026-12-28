package com.msnguard.vpn.adaptive

import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL

/**
 * The adaptive engine's reward function (plan §1.3): "the tunnel is up" is
 * worth nothing if the censored target the user actually needs stays dark.
 *
 * It probes a small set of NEUTRAL endpoints THROUGH the active engine's
 * SOCKS listener and scores what fraction answered, plus a rough throughput
 * sample. Everything the engine learns afterwards is built on this verdict:
 * a tunnel with a healthy handshake but zero reachable targets scores below
 * the "useless" line and is never preserved as a preset.
 *
 * Design rules inherited from the codebase:
 *  - Probes are HEAD/GETs to 204-style and lightweight paths only. No user
 *    traffic is ever mirrored or inspected; nothing leaves the device except
 *    these anonymous requests.
 *  - Every probe has a hard timeout ([TIMEOUT_MS]); the whole battery is
 *    bounded so it can run inside a connect without hurting time-to-connect.
 *  - Deterministic: no RNG, fixed probe order. The verdict must be identical
 *    for the same network state, or the bandit in P1 learns from noise.
 *
 * All methods block (up to ~[PROBE_TARGETS]·2·[TIMEOUT_MS] worst case) and
 * must be called OFF the main thread — same discipline as ExitGeo.
 */
object ReachabilityOracle {

    /**
     * The reward for one tunnel attempt.
     *
     * @property score ∈ [0,1]; the caller thresholds it, see [isUsable].
     * @property reachable count of targets that answered 2xx/3xx/204 through the tunnel.
     * @property probed total targets tried.
     * @property httpMs latency of the first successful probe, for display.
     */
    data class Verdict(
        val score: Double,
        val reachable: Int,
        val probed: Int,
        val httpMs: Long,
        val kbps: Long,
    ) {
        /** Plan §1.3: below this the tunnel is "connected but useless". */
        val isUsable: Boolean get() = score >= 0.5
    }

    /**
     * Neutral, keyless, censorship-relevant targets. The geoblocked list from
     * the remote policy is the honest source of "what this user needs"; these
     * are the static fallback so the oracle works before the policy is
     * fetched. HEAD + generate_204 style endpoints only — cheapest possible
     * probes that still distinguish "DPI lets the target through" from "tunnel
     * decorates a black hole".
     */
    private val FALLBACK_TARGETS = listOf(
        "https://www.youtube.com/generate_204",
        "https://www.google.com/generate_204",
        "https://www.cloudflare.com/cdn-cgi/trace",
    )

    private const val TIMEOUT_MS = 5_000
    private const val THROUGHPUT_URL = "https://speed.cloudflare.com/__down?bytes=131072"
    private const val THROUGHPUT_BUDGET_MS = 6_000L

    /**
     * Measures [socksPort] and returns the verdict. The caller decides which
     * targets: pass the remote policy's geoblocked hosts (normalized to
     * https://host/) when it has them, otherwise [FALLBACK_TARGETS].
     */
    fun measure(
        socksPort: Int,
        targets: List<String> = FALLBACK_TARGETS,
    ): Verdict {
        val probe = targets.ifEmpty { FALLBACK_TARGETS }.take(4)
        var reachable = 0
        var firstOkMs = 0L
        for (url in probe) {
            val started = System.currentTimeMillis()
            val ok = headViaSocks(url, socksPort)
            if (ok) {
                reachable++
                if (firstOkMs == 0L) firstOkMs = System.currentTimeMillis() - started
            }
        }
        // Throughput only when something is reachable — the sample is part of
        // the reward, and measuring a dead tunnel would only waste 6 s.
        val kbps = if (reachable > 0) throughputViaSocks(socksPort) else 0L
        val fraction = if (probe.isEmpty()) 0.0 else reachable.toDouble() / probe.size
        // Plan §1.3 weighting: reachability dominates; a tunnel that reaches
        // nothing cannot buy its way back with a fast handshake.
        val score = 0.85 * fraction + 0.15 * minOf(kbps, 2_000L) / 2_000.0
        return Verdict(score, reachable, probe.size, firstOkMs, kbps)
    }

    /** HEAD through 127.0.0.1:[socksPort]; 2xx/3xx/204 counts as reachable. */
    private fun headViaSocks(url: String, socksPort: Int): Boolean = runCatching {
        val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", socksPort))
        val connection = URL(url).openConnection(proxy) as HttpURLConnection
        try {
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.requestMethod = "HEAD"
            // Some 204 endpoints reject HEAD; a GET with an immediate
            // disconnect is the same cost, so retry once with GET.
            val code = connection.responseCode
            if (code in 200..399) return true
            if (code == 405) {
                connection.requestMethod = "GET"
                return connection.responseCode in 200..399
            }
            false
        } finally {
            connection.disconnect()
        }
    }.getOrDefault(false)

    /**
     * Rough download sample through the tunnel, in kbps. A failed sample is 0,
     * not an exception: the reward tolerates partial answers by design.
     */
    private fun throughputViaSocks(socksPort: Int): Long = runCatching {
        val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", socksPort))
        val connection = URL(THROUGHPUT_URL).openConnection(proxy) as HttpURLConnection
        try {
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = THROUGHPUT_BUDGET_MS.toInt()
            if (connection.responseCode !in 200..399) return 0L
            val started = System.currentTimeMillis()
            var bytes = 0L
            connection.inputStream.use { stream ->
                val buffer = ByteArray(16 * 1024)
                val deadline = started + THROUGHPUT_BUDGET_MS
                while (System.currentTimeMillis() < deadline) {
                    val n = stream.read(buffer)
                    if (n < 0) break
                    bytes += n
                }
            }
            val seconds = (System.currentTimeMillis() - started).coerceAtLeast(1) / 1000.0
            (bytes * 8 / 1000.0 / seconds).toLong()
        } finally {
            connection.disconnect()
        }
    }.getOrDefault(0L)
}
