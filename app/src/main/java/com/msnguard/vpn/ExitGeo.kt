package com.msnguard.vpn

import java.net.HttpURLConnection
import java.net.URL

/**
 * Geolocates a tunnel exit address, outside the UI.
 *
 * Extracted from MainActivity's private `fetchCountryFor` for one reason: the
 * service now needs the same answer. When the user asks for a preferred exit
 * country, the service — not the activity — decides whether the exit it just
 * measured matches, because the rotation must fire even when no activity is
 * alive (tile connects, screen off). The tile case is not hypothetical: the
 * service is the only thing running in it.
 *
 * The URLs, and the property they share, are unchanged from the activity's:
 * both are HTTPS, keyless and Cloudflare-fronted (so reachable from Iran), and
 * both were verified from an uncensored host returning IR for the real WARP
 * exits 104.28.214.161/167. The question is a property of the ADDRESS, not of
 * the route the query takes — that is the whole reason the service can ask it
 * over its carrier-excluded link while the browser it describes rides the TUN.
 *
 * Never called on the main thread: each request is up to
 * [TIMEOUT_MS] and the service asks two hosts in the worst case.
 */
object ExitGeo {

    /**
     * What a geolocation endpoint knows about an exit address.
     *
     * Every field is independently optional — different free endpoints fill
     * different subsets, and a private/unknown address may return none. Only
     * [country] is relied on by the exit-country rotation; the rest are display
     * only, so a partial answer still renders. [city], [isp] and [asn] populate
     * the exit card's detail lines.
     */
    data class ExitInfo(
        val country: String? = null,
        val city: String? = null,
        val isp: String? = null,
        val asn: String? = null,
    ) {
        /** True when the endpoint knew nothing usable at all. */
        val isEmpty: Boolean get() = country == null && city == null && isp == null && asn == null
    }

    /** `%s` is the address to geolocate. */
    private val LOOKUP_URLS = arrayOf(
        "https://get.geojs.io/v1/ip/country/%s.json",
        "https://ipwho.is/%s?fields=country_code",
    )

    /**
     * Richer endpoints for the detail card — one round trip yields city, ISP and
     * ASN as well as the country. Both are Cloudflare-fronted and keyless, like
     * [LOOKUP_URLS], so reachable from a filtered network.
     *
     * ipwho.is leads because a live probe showed it fills EVERY field (city,
     * country_code, connection.isp, connection.asn) from one call, while geojs
     * `/v1/ip/geo` carries asn + organization but NO country — verified against
     * both from a clean host. geojs is kept second as a fallback and for asn/org
     * when ipwho answers partially. [infoOf] merges across them and still falls
     * back to [countryOf] so the country — the field the rotation trusts — is
     * never lost to the geo-only endpoint.
     */
    private val INFO_URLS = arrayOf(
        "https://ipwho.is/%s",
        "https://get.geojs.io/v1/ip/geo/%s.json",
    )

    /** Matches `"country":"IR"` and `"country_code":"IR"` alike. */
    private val CODE_JSON = Regex("\"country(?:_code)?\"\\s*:\\s*\"([A-Za-z]{2})\"")
    private val CITY_JSON = Regex("\"city\"\\s*:\\s*\"([^\"]+)\"")
    /** geojs uses `organization`, ipwho.is uses `isp` / `connection.isp`. */
    private val ISP_JSON = Regex("\"(?:isp|organization)\"\\s*:\\s*\"([^\"]+)\"")
    /** `"asn":"AS13335"` (geojs) or `"asn":13335` / `"asn":"AS13335"` (ipwho). */
    private val ASN_JSON = Regex("\"asn\"\\s*:\\s*\"?(AS?[0-9]{2,8})\"?")

    private const val TIMEOUT_MS = 5_000

    /**
     * Two-letter ISO code of [ip], uppercase, or null when nobody answered.
     *
     * Null — not a best guess — on failure: an unknown country must leave the
     * tunnel alone (a rotation on a wrong "not GB" verdict would churn
     * endpoints for nothing), and an empty string cannot be compared against a
     * preference.
     */
    fun countryOf(ip: String): String? {
        if (ip.isBlank()) return null
        for (template in LOOKUP_URLS) {
            try {
                val body = get(template.format(ip)) ?: continue
                CODE_JSON.find(body)?.groupValues?.get(1)?.let { return it.uppercase() }
            } catch (_: Throwable) {
                // Try the next endpoint.
            }
        }
        return null
    }

    /**
     * Country, city, ISP and ASN for [ip], merging whatever each endpoint knows.
     *
     * Best-effort and display-only: a null here means "every lookup failed",
     * which the caller renders as no detail line — never as a wrong city. The
     * country is special-cased: if no rich endpoint named one (geojs `/v1/ip/geo`
     * omits it for anycast addresses), [countryOf] is asked directly so the field
     * the rotation trusts is never lost to the detail lookup. Fields keep the
     * first non-blank value across endpoints, ipwho.is winning since it is first.
     */
    fun infoOf(ip: String): ExitInfo? {
        if (ip.isBlank()) return null
        var country: String? = null
        var city: String? = null
        var isp: String? = null
        var asn: String? = null
        for (template in INFO_URLS) {
            val body = try { get(template.format(ip)) } catch (_: Throwable) { null } ?: continue
            if (country == null)
                country = CODE_JSON.find(body)?.groupValues?.get(1)?.uppercase()
            if (city == null)
                city = CITY_JSON.find(body)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() && it != "0" }
            if (asn == null)
                asn = ASN_JSON.find(body)?.groupValues?.get(1)?.let { if (it.startsWith("AS")) it else "AS$it" }
            if (isp == null)
                // geojs stores "AS13335 Cloudflare, Inc." under organization; strip
                // the leading AS token so the ISP line does not repeat the ASN.
                isp = ISP_JSON.find(body)?.groupValues?.get(1)?.trim()
                    ?.replaceFirst(Regex("^AS\\d+\\s*"), "")
                    ?.trim()?.takeIf { it.isNotEmpty() }
        }
        if (country == null) country = countryOf(ip)
        val info = ExitInfo(country, city, isp, asn)
        return if (info.isEmpty) null else info
    }

    /** GET one URL, returning the body on 2xx or null on any failure. */
    private fun get(url: String): String? {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            requestMethod = "GET"
        }
        return try {
            if (connection.responseCode !in 200..299) null
            else connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }
}
