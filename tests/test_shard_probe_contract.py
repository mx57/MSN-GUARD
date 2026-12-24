"""Static contract for the SHARD health probe (HTTPS-443 form).

The probe decides which nodes look alive: ShardManager's watchdog, the SHARD
real-delay tester and the Warp identity fetcher all sit on it. These checks
pin the form the change gave it — TLS on 443 through the node, with the
routing rule still derived from the same target list — so neither the
transport nor the rule lists can drift back to plaintext port 80 on their
own.
"""
import pathlib
import re
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
PROBE = (ROOT / "app/src/main/java/com/msnguard/vpn/ShardProbe.kt").read_text()

TARGETS = re.search(
    r"private val TARGETS = listOf\((.*?)\n    \)", PROBE, re.S
).group(1)


class ShardProbeContract(unittest.TestCase):
    def test_every_target_is_probed_over_tls_443(self):
        triples = re.findall(r'Triple\("([^"]+)", "([^"]+)", (\d+)\)', TARGETS)
        self.assertEqual(len(triples), 3, "three operators, not one blast radius")
        for _, _, port in triples:
            self.assertEqual(port, "443", "a non-443 target breaks the single-port pin")
        self.assertNotIn(", 80)", TARGETS)
        self.assertNotIn(", 80,\n", TARGETS)

    def test_probe_handshakes_tls_over_the_socks_tunnel_with_sni(self):
        self.assertIn(
            'createSocket(socket, host, port, true) as SSLSocket',
            PROBE,
        )
        self.assertIn("startHandshake()", PROBE)
        self.assertIn("SNIHostName(host)", PROBE)

    def test_handshake_failure_is_endpoint_bad_not_node_dead(self):
        # The SOCKS half answered, so the node is alive; one bad TLS exchange
        # must try the next target, not write the node off.
        self.assertIn('Result.ENDPOINT_BAD to "tls handshake failed with', PROBE)

    def test_http_exchange_happens_inside_tls(self):
        self.assertIn("val output = tls.outputStream", PROBE)
        self.assertIn("val input = tls.inputStream", PROBE)
        self.assertIn("try { sendRequest(output, host, path) }", PROBE)

    def test_rule_lists_derive_from_targets(self):
        self.assertIn("val RULE_HOSTS: List<String> = TARGETS.map { it.first }", PROBE)
        self.assertIn(
            'val RULE_PORTS: String = TARGETS.map { it.third }.distinct().sorted().joinToString(",")',
            PROBE,
        )


if __name__ == "__main__":
    unittest.main()
