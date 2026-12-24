package com.msnguard.vpn

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

/**
 * One question, answered with a real datagram: can UDP leave this carrier link
 * and come back?
 *
 * ## Why this exists
 *
 * The chain's outer ladder is WireGuard (UDP), MASQUE (H2 over TCP), WoW (UDP).
 * On a carrier that drops UDP, the UDP rungs burn their whole budgets for
 * nothing before the TCP rung even starts — and that first-ever connect is
 * exactly the one with no remembered rung to skip them. A datagram that comes
 * back is evidence the same kind the ladder's own ordering was built on; two
 * resolvers that stay silent are the same evidence pointing the other way.
 *
 * ## Why a DNS query and not a QUIC/WireGuard handshake
 *
 * DNS is the one UDP service that is carried even on heavily filtered links,
 * needs no identity or handshake state, and answers in one datagram. A QUIC or
 * WireGuard probe would test exactly one far endpoint's reachability — a
 * different and weaker question than "does this link carry UDP at all".
 *
 * ## The direction of every wrong answer
 *
 * - A middlebox that transparently answers DNS itself (transparent proxies,
 *   national resolvers) makes the probe say ALIVE when general UDP is dead.
 *   That is the safe direction: the ladder keeps its default order, which is
 *   what happens today anyway. Only the DEAD verdict moves anything, and it
 *   requires both sends to leave and both answers to not come back.
 * - A carrier that blocks foreign DNS but carries WireGuard says DEAD while
 *   UDP might still work. That is the bounded cost of this probe: one rung is
 *   tried first instead of another, nothing is removed from the ladder, and
 *   the first successful connect writes the remembered rung over the guess.
 *
 * ## The protect() guard is load-bearing
 *
 * In VPN mode the TUN already exists when the chain starts walking the ladder
 * — an unprotected socket routes into a tunnel that is not carrying traffic
 * yet, times out, and reports the TUN's silence as the carrier's. The caller
 * passes the VpnService's `protect()`; if protecting fails the honest answer
 * is UNKNOWN, never DEAD.
 */
object UdpEgressProbe {

    /** Budget per resolver, ms. Two resolvers, worst case, is still 3s. */
    private const val TIMEOUT_MS = 1_500

    /**
     * Two operators, because a single resolver conflates "UDP is dead" with
     * "this one anycast is blackholed here". Both are anycast and both are the
     * same addresses the TUN itself advertises as DNS for carrier-link
     * resolution, so the probe measures a path the app already depends on.
     */
    private val RESOLVERS = listOf("1.1.1.1", "8.8.8.8")

    /** A stable name with a short, well-known label set. Any answer counts. */
    private const val PROBE_NAME = "cp.cloudflare.com"

    /**
     * Is UDP egress alive on this carrier link?
     *
     * @param timeoutMs budget per resolver.
     * @param protect if non-null, called to keep the socket out of our own TUN
     *   before anything is sent. When it returns false the probe cannot
     *   measure the carrier and returns null.
     * @return true — a UDP answer came back; false — both datagrams left and
     *   neither answered; null — the probe could not run at all (protect
     *   refused, or no datagram could even be sent, e.g. no network).
     */
    fun udpEgressAlive(
        timeoutMs: Int = TIMEOUT_MS,
        protect: ((DatagramSocket) -> Boolean)? = null,
    ): Boolean? {
        var sent = 0
        for (resolver in RESOLVERS) {
            try {
                DatagramSocket().use { socket ->
                    socket.soTimeout = timeoutMs
                    if (protect != null && !protect(socket)) return null
                    val query = dnsAQuery()
                    socket.send(DatagramPacket(query, query.size, InetAddress.getByName(resolver), 53))
                    sent++
                    val buffer = ByteArray(512)
                    socket.receive(DatagramPacket(buffer, buffer.size))
                    // Any DNS answer at all — including REFUSED — proves a UDP
                    // datagram crossed the carrier link and came back. The
                    // content of the answer is not the question.
                    return true
                }
            } catch (_: java.net.SocketTimeoutException) {
                // Silence from this resolver: try the next one.
            } catch (_: Exception) {
                // Could not even send on this socket (no route, socket error).
                // Not evidence about UDP egress — the next resolver may still
                // answer, and if nothing can be sent the caller gets null.
            }
        }
        return if (sent > 0) false else null
    }

    /**
     * Minimal DNS A query for [PROBE_NAME]: random txn id, RD set, QDCOUNT 1.
     *
     * Built by hand for the same reason [ShardProbe] hand-writes its SOCKS
     * handshake: no platform resolver participates, so the probe owns every
     * byte that leaves the socket.
     */
    private fun dnsAQuery(): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val id = (Math.random() * 0xFFFF).toInt()
        out.write(id shr 8 and 0xFF); out.write(id and 0xFF)
        out.write(1)                                  // RD
        out.write(0); out.write(1)                    // QDCOUNT = 1
        out.write(0); out.write(0); out.write(0); out.write(0); out.write(0); out.write(0)
        PROBE_NAME.split('.').forEach { label ->
            val bytes = label.toByteArray(Charsets.US_ASCII)
            out.write(bytes.size); out.write(bytes)
        }
        out.write(0)                                  // root
        out.write(0); out.write(1)                    // QTYPE = A
        out.write(0); out.write(1)                    // QCLASS = IN
        return out.toByteArray()
    }
}
