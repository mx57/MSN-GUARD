package com.msnguard.vpn.adaptive

import com.msnguard.vpn.CoreConfig
import com.msnguard.vpn.TunEnginePref

/**
 * The curated arm catalog (plan §1.4): a WHITELIST of preset combinations, not
 * a free cross product.
 *
 * Free combinatorics would explode the search space and invite the "scanner"
 * behaviour plan §5 forbids. The catalog below is the field-sane set: every
 * transport the app ships, crossed only with the one or two knobs that the
 * field reports say actually move the needle per transport (engine, scanner
 * mode, protocol order). Each arm writes REAL preference keys — the same
 * surface MainActivity's settings write — so applying a preset is exactly as
 * safe as the user tapping it.
 */
object ArmCatalog {

    /**
     * A named preset. [prefs] values are the exact strings the app's own
     * settings write; [protocol] is the transport for logging and labels.
     */
    fun catalog(): List<EvolutionEngine.Arm> = buildList {
        fun arm(id: String, label: String, vararg prefs: Pair<String, String>) {
            add(EvolutionEngine.Arm(id, label, prefs.toMap()))
        }
        // WireGuard — the default rail: engine and scanner variations.
        arm("wg.hev.normal", "WireGuard · Hev · engine scan",
            "default_protocol" to "wireguard", TunEnginePref.KEY to TunEnginePref.HEV,
            CoreConfig.WARP_SCANNER_MODE_PREF to CoreConfig.WARP_SCANNER_MODE_NORMAL)
        arm("wg.hev.ptech4", "WireGuard · Hev · Ptech v4",
            "default_protocol" to "wireguard", TunEnginePref.KEY to TunEnginePref.HEV,
            CoreConfig.WARP_SCANNER_MODE_PREF to CoreConfig.WARP_SCANNER_MODE_PTECH_V4)
        arm("wg.zeptun.normal", "WireGuard · Zeptun · engine scan",
            "default_protocol" to "wireguard", TunEnginePref.KEY to TunEnginePref.ZEPTUN,
            CoreConfig.WARP_SCANNER_MODE_PREF to CoreConfig.WARP_SCANNER_MODE_NORMAL)
        // MASQUE — SNI/fronting axis only (CIDR narrowing is forbidden by the
        // upstream field rule; see plan §7).
        arm("masque.default", "MASQUE · default SNI",
            "default_protocol" to "masque", TunEnginePref.KEY to TunEnginePref.HEV)
        arm("masque.ech", "MASQUE · ECH",
            "default_protocol" to "masque", TunEnginePref.KEY to TunEnginePref.HEV,
            "aether_ech" to "auto")
        arm("masque.h2frag", "MASQUE · H2 + TLS fragmentation",
            "default_protocol" to "masque", TunEnginePref.KEY to TunEnginePref.HEV,
            "obfuscation_profile" to "stealth")
        // WoW / GOOL.
        arm("gool.classic", "WoW · classic",
            "default_protocol" to "gool", TunEnginePref.KEY to TunEnginePref.HEV)
        // MiM.
        arm("mim.default", "MiM · default",
            "default_protocol" to "mim", TunEnginePref.KEY to TunEnginePref.HEV)
    }

    /** Finds an arm by its id, for restoring a saved preset. */
    fun byId(id: String): EvolutionEngine.Arm? = catalog().firstOrNull { it.id == id }
}
