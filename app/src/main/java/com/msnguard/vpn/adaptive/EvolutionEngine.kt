package com.msnguard.vpn.adaptive

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.ln
import kotlin.random.Random

/**
 * The evolution engine's core (plan §1.4): a per-network Thompson-Sampling
 * bandit over connection presets ("arms").
 *
 * Why a bandit and not the originally proposed LLM/genetic loop: each
 * fitness evaluation here costs a real connect on a real censored network
 * and draws provider attention, so the tool must (a) converge on few
 * evaluations, (b) budget exploration, (c) be deterministic for a seeded
 * RNG. Beta posteriors give all three; ~150 lines; no ML dependency.
 *
 * An arm's model is Beta(1+successes, 1+failures) over "usable" verdicts
 * (ReachabilityOracle.isUsable) — the binary the reward is ultimately about.
 * The continuous score is kept as a running mean for ranking/ties and
 * reporting, not for sampling.
 */
class EvolutionEngine(private val random: Random = Random(42)) {

    /** One preset the engine can try. See ArmCatalog for the curated set. */
    data class Arm(
        val id: String,
        val label: String,
        /** Pref keys to apply, e.g. "default_protocol" -> "masque". */
        val prefs: Map<String, String>,
    )

    data class ArmStats(
        var successes: Int = 0,
        var failures: Int = 0,
        var rewardSum: Double = 0.0,
        var lastUsed: Long = 0L,
    ) {
        val n: Int get() = successes + failures
        val meanReward: Double get() = if (n == 0) 0.0 else rewardSum / n

        /** Thompson draw from the Beta(1+succ, 1+fail) posterior, approximated. */
        fun sample(rnd: Random): Double {
            val a = 1.0 + successes
            val b = 1.0 + failures
            val mean = a / (a + b)
            val variance = (a * b) / ((a + b) * (a + b) * (a + b + 1.0))
            val sd = kotlin.math.sqrt(variance)
            val z = (rnd.nextDouble() * 2.0 - 1.0) + (rnd.nextDouble() * 2.0 - 1.0) // triangular, ~N(0,.41)
            return (mean + z * sd * 3.0).coerceIn(0.0, 1.0)
        }
    }

    private val stats = HashMap<String, ArmStats>()

    /** Hard-coded in plan §5: exploration budget per network, per 24 h. */
    private var explorationsLeft = DAILY_BUDGET

    /**
     * Draws the next arm to try. Deterministic for a fixed seed and history.
     *
     * Exploration semantics: arms with fewer than [MIN_EVIDENCE] observations
     * carry an uncertainty bonus, so Thompson sampling naturally tries them
     * first; once an arm has clear evidence the draw converges onto it. The
     * daily budget caps how often a non-best arm may be CHOSEN on purpose.
     */
    fun select(catalog: List<Arm>): Arm? {
        if (catalog.isEmpty()) return null
        val known = catalog.filter { stats[it.id]?.n ?: 0 >= MIN_EVIDENCE }
        val bestKnown = known.maxByOrNull { stats[it.id]!!.meanReward }
        if (bestKnown != null && explorationsLeft <= 0) return bestKnown
        val sampled = catalog.maxByOrNull { arm ->
            (stats[arm.id] ?: ArmStats()).let { s ->
                val draw = s.sample(random)
                if (s.n < MIN_EVIDENCE) draw + 0.25 else draw
            }
        } ?: return null
        val isExploration = bestKnown != null && sampled.id != bestKnown.id
        if (isExploration) explorationsLeft--
        return sampled
    }

    /** Feeds one outcome back. Usable verdicts are successes; unusable are failures. */
    fun observe(armId: String, verdict: ReachabilityOracle.Verdict) {
        val s = stats.getOrPut(armId) { ArmStats() }
        if (verdict.isUsable) s.successes++ else s.failures++
        s.rewardSum += verdict.score
        s.lastUsed = System.currentTimeMillis()
    }

    /** The current champion, if any arm has enough evidence. Null = cold. */
    fun champion(): Pair<String, Double>? =
        stats.filter { it.value.n >= MIN_EVIDENCE }
            .maxByOrNull { it.value.meanReward }
            ?.let { it.key to it.value.meanReward }

    fun remainingBudget(): Int = explorationsLeft

    // ---- persistence (plan §3 schema) ----

    fun toJson(): JSONObject {
        val arms = JSONArray()
        for ((id, s) in stats) arms.put(JSONObject()
            .put("id", id)
            .put("successes", s.successes)
            .put("failures", s.failures)
            .put("rewardSum", s.rewardSum)
            .put("lastUsed", s.lastUsed))
        return JSONObject()
            .put("arms", arms)
            .put("explorationsLeft", explorationsLeft)
    }

    fun fromJson(json: JSONObject) {
        stats.clear()
        val arms = json.optJSONArray("arms") ?: JSONArray()
        for (i in 0 until arms.length()) {
            val a = arms.optJSONObject(i) ?: continue
            stats[a.optString("id")] = ArmStats(
                a.optInt("successes"), a.optInt("failures"),
                a.optDouble("rewardSum"), a.optLong("lastUsed"),
            )
        }
        explorationsLeft = json.optInt("explorationsLeft", DAILY_BUDGET)
    }

    private companion object {
        const val MIN_EVIDENCE = 3
        const val DAILY_BUDGET = 12
    }
}
