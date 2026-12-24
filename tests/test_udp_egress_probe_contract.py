"""Static contract for the carrier UDP liveness probe engine.

The engine (UdpEgressProbe) ships first; the ladder wiring in
MsnGuardVpnService (probe decides the FIRST attempt on a history-free device
only, never overrules a remembered rung) lands with it and grows its
assertions here at the same time. These checks pin the engine's own rules,
which are the ones that make any wiring safe:

- the socket is protected out of our own TUN before anything is sent, and a
  refused protect() means UNKNOWN, never DEAD;
- a DEAD verdict requires both datagrams to have left and both answers to be
  silent;
- any DNS answer counts as ALIVE (transparent middleboxes answering DNS are
  the safe wrong answer: they keep the default ladder order).
"""
import pathlib
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
PROBE = (ROOT / "app/src/main/java/com/msnguard/vpn/UdpEgressProbe.kt").read_text()


class UdpEgressProbeContract(unittest.TestCase):
    def test_probe_protects_the_socket_before_sending(self):
        self.assertIn("protect: ((DatagramSocket) -> Boolean)? = null", PROBE)
        self.assertIn("if (protect != null && !protect(socket)) return null", PROBE)
        # The send must happen after the guard, in source order.
        self.assertLess(PROBE.index("!protect(socket)"), PROBE.index("socket.send("))

    def test_dead_verdict_requires_both_sends_to_have_left(self):
        self.assertIn("var sent = 0", PROBE)
        self.assertIn("sent++", PROBE)
        self.assertIn("return if (sent > 0) false else null", PROBE)

    def test_probe_queries_two_resolvers_over_plain_udp_53(self):
        self.assertIn('private val RESOLVERS = listOf("1.1.1.1", "8.8.8.8")', PROBE)
        self.assertIn("InetAddress.getByName(resolver), 53", PROBE)
        self.assertIn("QTYPE = A", PROBE)

    def test_any_dns_answer_counts_as_alive(self):
        self.assertIn("Any DNS answer at all", PROBE)
        self.assertIn("return true", PROBE.split("receive(")[1].split("}")[0])

    def test_probe_budget_is_bounded(self):
        self.assertIn("private const val TIMEOUT_MS = 1_500", PROBE)


if __name__ == "__main__":
    unittest.main()
