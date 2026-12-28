"""Country preferences must reach country-aware final hops inside supported chains."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
JAVA = ROOT / "app/src/main/java/com/msnguard/vpn"


def read(name: str) -> str:
    return (JAVA / name).read_text(encoding="utf-8")


def section(source: str, start: str, end: str) -> str:
    return source.split(start, 1)[1].split(end, 1)[0]


class ChainExitCountryContract(unittest.TestCase):
    def test_psiphon_region_preference_is_applied_with_chain_upstream(self):
        core = read("CoreConfig.kt")
        service = read("MsnGuardVpnService.kt")
        activity = read("MainActivity.kt")

        self.assertIn('const val EGRESS_REGION_PREF = "psiphon_egress_region"', core)
        self.assertIn('fun egressRegion(context: Context)', core)
        self.assertIn('"UpstreamProxyURL",', service)
        self.assertIn('"socks5://127.0.0.1:${CoreConfig.CHAIN_SOCKS_PORT}"', service)
        self.assertIn(
            'val preferredRegion = if (regionPhase) CoreConfig.egressRegion(this) else null',
            service,
        )
        self.assertIn('config.put("EgressRegion", preferredRegion)', service)

        # The preference row remains usable on Psiphon whether or not the chain
        # toggle is armed; its availability is not coupled to the chain state.
        self.assertIn('val chainAvailable = psiphonSelected && modeControlsEnabled', activity)
        self.assertIn('egressRegionRow?.apply {', activity)
        self.assertIn('setAvailable(chainAvailable)', activity)
        self.assertNotIn('chainArmed', section(activity, 'egressRegionRow?.apply {', '        // The mode row'))

    def test_tor_exit_nodes_preference_is_written_for_chained_tor_sessions(self):
        tor = read("TorManager.kt")
        service = read("MsnGuardVpnService.kt")
        activity = read("MainActivity.kt")

        torrc = section(tor, 'private fun writeTorrc(', '    // --------------------------------------------------------------- lyrebird')
        self.assertIn('val region = TorRegions.selected(context)', torrc)
        self.assertIn('appendLine("ExitNodes {${region.lowercase()}}")', torrc)
        self.assertIn('appendLine("StrictNodes 0")', torrc)

        chained_tor = section(
            service,
            '// --- Outer leg, when armed: WARP first, then Tor inside it ---',
            '                sendStatus(',
        )
        self.assertIn('TorManager.useUpstreamProxy("127.0.0.1:${CoreConfig.CHAIN_SOCKS_PORT}")', chained_tor)
        self.assertIn('if (!TorManager.start(this))', service)
        self.assertIn('torRegionRowRef?.setAvailable(torSelected && modeControlsEnabled)', activity)

    def test_ui_copy_does_not_promote_anycast_or_arbitrary_custom_exit_to_a_guarantee(self):
        activity = read("MainActivity.kt")
        strings = read("Strings.kt")
        russian = read("RussianStrings.kt")
        message = (
            "WARP country steering is best-effort because Cloudflare uses anycast. "
            "For Psiphon or Tor chains, choose the exit country in that transport's "
            "settings. A custom exit can target a country only when its provider supports it."
        )
        self.assertIn(message, activity)
        self.assertIn(message, strings)
        self.assertIn(message, russian)
        self.assertIn("because cloudflare uses anycast", activity.lower())


if __name__ == "__main__":
    unittest.main()
