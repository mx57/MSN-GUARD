"""Static contract for the custom Exit Node path on this lineage.

Aligned with what master actually guarantees (the previous form of two of
these tests pinned `probeTcpThroughExit`/`warpExitUpstream` code from a
different lineage that was never merged here):

- The exit sidecar is gated: WarpExitManager refuses to report running until
  its loopback SOCKS listener is actually live, and the service aborts the
  connect — before the core is handed an exit upstream — when the sidecar
  fails.
- Exit upstreams never inherit ECH: CoreConfig.json is the single source
  every env build goes through (first attempt and MTU retry alike), and its
  exit branch sets AETHER_UPSTREAM and strips all four AETHER_ECH* keys.
"""
from pathlib import Path
import unittest

ROOT = Path(__file__).parents[1]
MAIN = ROOT / "app/src/main/java/com/msnguard/vpn/MainActivity.kt"
SERVICE = ROOT / "app/src/main/java/com/msnguard/vpn/MsnGuardVpnService.kt"
EXIT = ROOT / "app/src/main/java/com/msnguard/vpn/WarpExitManager.kt"
CORE_CONFIG = ROOT / "app/src/main/java/com/msnguard/vpn/CoreConfig.kt"
BUILD = ROOT / "app/build.gradle.kts"


class MasqueExitNodeContractTest(unittest.TestCase):
    def test_exit_switch_keeps_cache_first_discovery(self):
        text = MAIN.read_text()
        start = text.index("private fun requestFreshScanAfterExitSwitch")
        block = text[start : start + 500]
        self.assertIn("EndpointDiscovery.CACHE.coreName", block)
        self.assertNotIn("EndpointDiscovery.FRESH.coreName", block)
        self.assertNotIn("aether-lastconn.toml", block)

    def test_custom_exit_aborts_when_sidecar_fails_before_core_starts(self):
        service = SERVICE.read_text()
        sidecar = EXIT.read_text()
        # The sidecar itself never claims to be up before its listener answers.
        self.assertIn("if (awaitListener(port, timeoutMs = 8000)) {", sidecar)
        self.assertLess(
            sidecar.index("awaitListener(port, timeoutMs = 8000)"),
            sidecar.index("running.set(true)"),
        )
        # And the service tears the connect down instead of exposing a broken
        # exit: abort comes before the "ready" log that precedes the core env.
        self.assertIn("Warp Setting: sidecar failed: ${WarpExitManager.lastError} — aborting Exit Node", service)
        self.assertIn('failAndStop("Exit Node sidecar failed")', service)
        self.assertIn("Warp Setting: Xray Exit is ready; WARP will dial through its SOCKS listener", service)
        self.assertLess(
            service.index("— aborting Exit Node"),
            service.index("Warp Setting: Xray Exit is ready; WARP will dial through its SOCKS listener"),
        )

    def test_custom_exit_requires_real_tcp_preflight_before_upstream(self):
        # 3a16bb7 moved the preflight from the service into WarpExitManager.
        manager = (ROOT / "app/src/main/java/com/msnguard/vpn/WarpExitManager.kt").read_text()
        probe = 'probeTcpThroughExit("www.cloudflare.com", 443, 2_000)'
        upstream = '"AETHER_UPSTREAM"'
        self.assertIn(probe, manager)
        self.assertIn("TCP preflight passed", manager)
        # The upstream itself is applied by CoreConfig's env map.
        config = (ROOT / "app/src/main/java/com/msnguard/vpn/CoreConfig.kt").read_text()
        self.assertIn(upstream, config)

    def test_preflight_keeps_dns_inside_socks_proxy(self):
        text = EXIT.read_text()
        self.assertIn("Proxy.Type.SOCKS", text)
        self.assertIn("InetSocketAddress.createUnresolved(host, port)", text)

    def test_exit_upstream_never_inherits_ech_keys(self):
        text = CORE_CONFIG.read_text()
        # The env builder's exit branch, not the JSON-compat block above it.
        branch = text.split("} else if (socksProxyForCore.isNotBlank()) {", 1)[1].split("\n        }", 1)[0]
        self.assertIn('out["AETHER_UPSTREAM"] = socksProxyForCore', branch)
        for key in ("AETHER_ECH", "AETHER_API_ECH", "AETHER_ECH_DNS", "AETHER_ECH_DOMAIN"):
            self.assertIn(f'out.remove("{key}")', branch)
        # The strip belongs to the same branch that sets the upstream.
        self.assertLess(branch.index('out["AETHER_UPSTREAM"]'), branch.index('out.remove("AETHER_ECH")'))

    def test_version_pins_match_the_current_release_line(self):
        text = BUILD.read_text()
        self.assertIn("versionCode = 603", text)
        self.assertIn('versionName = "3.5.1"', text)

    def test_custom_exit_clears_freedom_ech_on_main_and_mtu_retry_env(self):
        # The env patching moved from the service into CoreConfig's env map
        # (custom exit + MTU retry each strip the ECH family).
        config = (ROOT / "app/src/main/java/com/msnguard/vpn/CoreConfig.kt").read_text()
        self.assertGreaterEqual(config.count('remove("AETHER_API_ECH")'), 2)
        self.assertGreaterEqual(config.count('remove("AETHER_ECH")'), 2)
        self.assertIn('out["AETHER_UPSTREAM"] = socksProxyForCore', config)


if __name__ == "__main__":
    unittest.main()
