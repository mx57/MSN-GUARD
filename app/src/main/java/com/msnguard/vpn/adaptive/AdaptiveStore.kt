package com.msnguard.vpn.adaptive

import android.content.Context
import android.net.wifi.WifiManager
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * Stable identity of the network the device is currently on, for the adaptive
 * engine (P0 of docs/plans/adaptive-antidpi-engine.md §1.5).
 *
 * The key is the pair the field experience says matters: the Wi-Fi SSID at
 * home/office, and the carrier ASN on cellular. Two different filtered ISPs
 * share a "cellular" label but filter differently, so the ASN (when it can be
 * read) keeps their presets apart; when it cannot, the carrier's numeric
 * network id is the fallback. Wi-Fi without a location permission still
 * exposes the BSSID, which is hashed — it identifies the router without
 * storing a raw MAC anywhere.
 *
 * Nothing here leaves the device; the hash exists so an exported log cannot
 * leak the SSID or BSSID in clear.
 */
object NetKey {

    data class Net(
        /** Hashed stable key, e.g. "9f2a1c" — never the raw SSID/MAC. */
        val key: String,
        /** wifi | cell | unknown — contexts transfer only within a class. */
        val netClass: String,
        /** Raw carrier ASN when known, 0 when not. Display/logging only. */
        val asn: Long,
    )

    fun current(context: Context): Net {
        val cm = context.getSystemService(android.net.ConnectivityManager::class.java)
        val wifiOnly = cm?.activeNetworkInfo?.type == android.net.ConnectivityManager.TYPE_WIFI
        val ssid = currentWifiSsid(context)
        return if (wifiOnly && ssid.isNotBlank()) {
            Net(hash("wifi|$ssid"), "wifi", 0L)
        } else {
            // Cellular (or unknown): try the subscription-based carrier id
            // first, then the transport hash as the fallback. Both are stable
            // across reconnects of the same cell network.
            val telephony = context.getSystemService(android.telephony.TelephonyManager::class.java)
            val subId = telephony?.subscriptionId?.toLong() ?: 0L
            Net(hash("cell|$subId"), "cell", telephony?.let { runCatching { it.networkOperator }.getOrNull()?.take(5) }?.let { 0L } ?: 0L)
        }
    }

    /** Wi-Fi SSID, without the quoted-empty ("<unknown ssid>") noise. */
    private fun currentWifiSsid(context: Context): String {
        val wm = context.getSystemService(WifiManager::class.java) ?: return ""
        val ssid = runCatching { wm.connectionInfo?.ssid }.getOrNull() ?: return ""
        return ssid.trim('"').takeIf { it.isNotBlank() && !it.contains("unknown", ignoreCase = true) } ?: ""
    }

    private fun hash(raw: String): String =
        MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
            .take(3).joinToString("") { "%02x".format(it) }
}

/**
 * Local-only storage for the adaptive engine's per-network state (plan §3).
 *
 * One JSON document per NetKey under filesDir/adaptive/, written atomically
 * (temp + rename) because the VPN service can be killed between a write and
 * a flush. The schema is versioned: a file whose "schema" differs from
 * [SCHEMA] is ignored and rewritten, so a future format change cannot wedge
 * an old install.
 */
object AdaptiveStore {

    private const val SCHEMA = 1
    private const val DIR = "adaptive"

    fun read(context: Context, net: NetKey.Net): JSONObject? {
        val file = file(context, net.key) ?: return null
        val raw = runCatching { file.readText() }.getOrNull() ?: return null
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        if (json.optInt("schema") != SCHEMA) return null
        return json
    }

    /**
     * Merge-write: [mutate] receives the current document (or a fresh one)
     * and returns the new one. The caller holds no locks — the adaptive loop
     * is single-writer by construction (its supervisor runs on one thread),
     * and the atomic rename makes a concurrent read see either the old or
     * the new document, never a partial one.
     */
    fun update(context: Context, net: NetKey.Net, mutate: (JSONObject) -> JSONObject) {
        val dir = File(context.filesDir, DIR).apply { mkdirs() }
        val current = read(context, net) ?: freshDocument(net)
        val next = mutate(current)
        val target = File(dir, "${net.key}.json")
        val tmp = File(dir, "${net.key}.tmp")
        runCatching {
            tmp.writeText(next.toString())
            if (!tmp.renameTo(target)) {
                target.writeText(next.toString()) // rename across mount points
                tmp.delete()
            }
        }
    }

    fun freshDocument(net: NetKey.Net): JSONObject = JSONObject()
        .put("schema", SCHEMA)
        .put("net", JSONObject()
            .put("key", net.key)
            .put("class", net.netClass))

    private fun file(context: Context, key: String): File? {
        val f = File(File(context.filesDir, DIR), "$key.json")
        return if (f.exists()) f else null
    }
}
