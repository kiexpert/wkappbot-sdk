package kr.kivilab.appbot.ui

import kr.kivilab.appbot.ui.recognizerdata.RecognizerDataTrustRoot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Real closed-schema Rank15 policy parser; test-only verified lease callback. */
class Rank15LocalMigrationPolicyTest {
    private val key = RecognizerDataTrustRoot.APK_ASSET
    private fun policy(max: Int): Rank15EnginePolicy = requireNotNull(Rank15EnginePolicy.parse(
        """{"schema":"WK15ENGINE1","policyVersion":1,"modeSplit":true,"maxLabels":897,
        "coarse":{"bits":32,"topK":96,"cap":192},
        "fine":{"resample":48,"feature":"band_rank_cmvn","distance":"l2","band":8,"slope":"none"},
        "aggregate":{"softminTau":32},"equivalenceClasses":[[634,635]],
        "localJoin":{"enabled":true,"personalWeight":1.0,"publicFallback":true,"minObservations":1},
        "localDbSchemaMin":1,"localDbSchemaMax":$max,
        "smoke":{"sequence":[1260,1260,1372,1372,1372,1260,1253,1305,675,4378,4381,797,797,797,797,741,797,797,797,797,797,797,797,797,741,741],"expect":"나"}}""".toByteArray()))

    @Test fun noKeyMustBePositivelyProven() {
        var calls = 0
        val migration: (() -> Boolean) -> Boolean = { allowed -> calls++; allowed() }
        assertTrue(Rank15LocalMigrationPolicy.gate(emptyArray(), { true }, { error("no key; no store") }, migration))
        assertFalse(Rank15LocalMigrationPolicy.gate(null, { true }, { error("unknown; no store") }, migration))
        assertFalse(Rank15LocalMigrationPolicy.gate(arrayOf(key), { true }, { false }, migration))
        assertEquals(1, calls)
    }

    @Test fun actualPolicyRangeIsNotRelaxedAndCompatibleLeaseSpansMigration() {
        var leased = false
        var calls = 0
        fun exercise(max: Int): Boolean = Rank15LocalMigrationPolicy.gate(arrayOf(key), { true },
            { work ->
                leased = true
                try { work(policy(max).compatibleWithLocalDb(2)) } finally { leased = false }
            }, { allowed -> check(leased); calls++; allowed() })
        assertFalse(exercise(1))
        assertTrue(exercise(2))
        assertEquals(1, calls)
        assertFalse(leased)
    }

    @Test fun finalRouteAuthorizationRecheckedInsideCompatibleLease() {
        var current = true
        var leased = false
        val result = Rank15LocalMigrationPolicy.gate(arrayOf(key), { current }, { work ->
            leased = true
            try { work(policy(2).compatibleWithLocalDb(2)) } finally { leased = false }
        }, { allowed ->
            check(leased); check(allowed())
            current = false
            allowed()
        })
        assertFalse(result)
        assertFalse(leased)
    }
}
