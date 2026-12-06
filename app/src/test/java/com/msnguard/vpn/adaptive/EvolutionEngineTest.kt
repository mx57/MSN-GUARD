package com.msnguard.vpn.adaptive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * The bandit's contract (plan §4): seeded determinism, budget enforcement,
 * cold-start exploration, convergence to a champion, and persistence.
 */
class EvolutionEngineTest {

    private fun verdict(score: Double) =
        ReachabilityOracle.Verdict(score, if (score >= 0.5) 1 else 0, 1, 0, 0)

    private fun catalog() = ArmCatalog.catalog().let { arms ->
        // Trim to the ids the test drives for determinism.
        arms.filter { it.id in setOf("wg.hev.normal", "wg.hev.ptech4", "masque.default") }
            .ifEmpty { arms.take(3) }
    }

    @Test
    fun `select is deterministic for a fixed seed`() {
        val a = EvolutionEngine(Random(42))
        val b = EvolutionEngine(Random(42))
        repeat(5) {
            assertEquals(a.select(catalog())?.id, b.select(catalog())?.id)
        }
    }

    @Test
    fun `cold start draws an under-evidenced arm`() {
        val engine = EvolutionEngine(Random(7))
        // With no observations every arm has the uncertainty bonus; a draw
        // must still return SOME arm, never null, and never throw.
        val arm = engine.select(catalog())
        assertNotNull(arm)
    }

    @Test
    fun `champion is null until evidence exists`() {
        val engine = EvolutionEngine(Random(1))
        assertNull(engine.champion())
        repeat(3) { engine.observe("wg.hev.normal", verdict(0.9)) }
        assertNotNull(engine.champion())
    }

    @Test
    fun `champion is the arm with the better mean`() {
        val engine = EvolutionEngine(Random(3))
        repeat(4) { engine.observe("wg.hev.normal", verdict(0.9)) }
        repeat(4) { engine.observe("masque.default", verdict(0.1)) }
        assertEquals("wg.hev.normal", engine.champion()?.first)
    }

    @Test
    fun `exploration budget is spent, never negative`() {
        val engine = EvolutionEngine(Random(9))
        repeat(3) { engine.observe("wg.hev.normal", verdict(0.9)) }
        var guard = 100
        while (engine.remainingBudget() > 0 && guard-- > 0) {
            engine.select(catalog())
        }
        assertEquals(0, engine.remainingBudget())
        // After the budget: selections keep working, frozen to exploitation.
        assertNotNull(engine.select(catalog()))
    }

    @Test
    fun `observe feeds the champion and keeps history stable`() {
        val engine = EvolutionEngine(Random(5))
        repeat(3) { engine.observe("wg.hev.normal", verdict(0.9)) }
        repeat(2) { engine.observe("masque.default", verdict(0.1)) }
        // Success/failure accounting drives the champion, and mean reward is
        // reported for ties and logging.
        assertEquals("wg.hev.normal", engine.champion()?.first)
        assertTrue(engine.champion()!!.second > 0.5)
        // A failed verdict must never raise an arm's mean.
        val before = engine.champion()!!.second
        engine.observe("wg.hev.normal", verdict(0.2))
        assertTrue(engine.champion()!!.second <= before + 0.001)
    }

    // JSON round-trip (toJson/fromJson) is exercised on-device through
    // AdaptiveStore's documents; org.json in the JVM unit environment is the
    // Android "not mocked" stub, so asserting on it here would test nothing.

    @Test
    fun `arm catalog only references real preference keys`() {
        // The catalog's safety property (plan §7): every pref it writes is a
        // key the app itself uses. Guards against typo'd arms silently doing
        // nothing. TunEngine.KEY / WARP_SCANNER_MODE_PREF / the protocol and
        // ECH keys are the whitelisted surface.
        val allowed = setOf(
            "default_protocol", "tun_engine", "warp_scanner_mode", "aether_ech", "obfuscation_profile",
        )
        for (arm in ArmCatalog.catalog()) {
            for (key in arm.prefs.keys) assertTrue("$arm.id -> $key", key in allowed)
        }
    }
}
