package ai.closepaw.app

import ai.closepaw.auth.FakeSharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DuplicateAdjudicationTest {
    private val a = ShizukuServerIdentity.Present(2100, 41_000)
    private val b = ShizukuServerIdentity.Present(2380, 43_500)
    private val c = ShizukuServerIdentity.Present(29778, 812_000)
    private val d = ShizukuServerIdentity.Present(30001, 815_000)
    private val adjudicator = "5200:9100"
    private val current = "6300:9900"

    private fun adjudicated(vararg ids: ShizukuServerIdentity.Present) =
        ShizukuIncident(openedAtMs = 1_000).withDuplicate(
            DuplicateAdjudication.of(ShizukuInventory.Multiple(ids.toList()), adjudicator, 2_000),
        )

    @Test
    fun generation147ShapeAdjudicatedDuplicateWithAbsentInventoryIsDiscarded() {
        val incident = adjudicated(a, b)
        val decision = DuplicateAdjudication.decide(incident, ShizukuInventory.Absent, current, 3_000)
        assertEquals(DuplicateVerdict.DISCARD, decision.verdict)
        assertFalse(decision.refuses)
        assertTrue(decision.evidence, decision.evidence.contains("inventory=absent"))
        assertTrue(decision.evidence, decision.evidence.contains("live=0/2"))
        assertTrue(decision.evidence, decision.evidence.contains("by=$adjudicator"))
        assertEquals("shizuku_duplicate_discarded", decision.healDetail)

        val cleared = decision.applyTo(incident)
        assertEquals(RecoveryStage.PENDING, cleared.spawn)
        assertNull(cleared.duplicate())
        assertNull(cleared.duplicateIdentities)
    }

    @Test
    fun legacyStickyDuplicateWithAbsentInventoryIsDiscarded() {
        val incident = ShizukuIncident(openedAtMs = 1_000, spawn = RecoveryStage.DUPLICATE,
            duplicateIdentities = "2100:41000,2380:43500")
        val held = incident.duplicate()
        assertEquals(listOf(a, b), held?.identities)
        assertNull(held?.adjudicatedBy)
        val decision = DuplicateAdjudication.decide(incident, ShizukuInventory.Absent, current, 3_000)
        assertEquals(DuplicateVerdict.DISCARD, decision.verdict)
        assertTrue(decision.evidence, decision.evidence.contains("by=legacy"))
    }

    @Test
    fun singleSurvivorIsNotADuplicate() {
        val decision = DuplicateAdjudication.decide(adjudicated(a, b), ShizukuInventory.One(b), current, 3_000)
        assertEquals(DuplicateVerdict.DISCARD, decision.verdict)
        assertTrue(decision.evidence, decision.evidence.contains("live=1/2"))
    }

    @Test
    fun multipleWithTheSameIdentitiesKeepsTheAdjudication() {
        val incident = adjudicated(a, b)
        val same = DuplicateAdjudication.decide(incident, ShizukuInventory.Multiple(listOf(a, b)), current, 3_000)
        assertEquals(DuplicateVerdict.KEEP, same.verdict)
        assertTrue(same.refuses)
        assertEquals(incident, same.applyTo(incident))

        val superset = DuplicateAdjudication.decide(incident, ShizukuInventory.Multiple(listOf(a, b, c)), current, 3_000)
        assertEquals(DuplicateVerdict.KEEP, superset.verdict)
    }

    @Test
    fun multipleWithDifferentIdentitiesIsReadjudicated() {
        val incident = adjudicated(a, b)
        for (inventory in listOf(ShizukuInventory.Multiple(listOf(c, d)), ShizukuInventory.Multiple(listOf(b, c)))) {
            val decision = DuplicateAdjudication.decide(incident, inventory, current, 3_000)
            assertEquals(DuplicateVerdict.READJUDICATE, decision.verdict)
            assertTrue(decision.refuses)
            val fresh = decision.adjudication!!
            assertEquals(inventory.identities.sortedBy { it.pid }, fresh.identities)
            assertEquals(current, fresh.adjudicatedBy)
            assertEquals(3_000L, fresh.adjudicatedAtMs)
            val applied = decision.applyTo(incident)
            assertEquals(RecoveryStage.DUPLICATE, applied.spawn)
            assertEquals(fresh, applied.duplicate())
        }
    }

    @Test
    fun unavailableInventoryCannotDisproveTheAdjudication() {
        val decision = DuplicateAdjudication.decide(adjudicated(a, b), ShizukuInventory.Unavailable, current, 3_000)
        assertEquals(DuplicateVerdict.KEEP, decision.verdict)
        assertTrue(decision.evidence, decision.evidence.contains("keep_unverifiable"))
    }

    @Test
    fun withoutAnAdjudicationOnlyMultipleAdjudicates() {
        val none = DuplicateAdjudication.decide(ShizukuIncident(1_000), ShizukuInventory.Absent, current, 3_000)
        assertEquals(DuplicateVerdict.NONE, none.verdict)
        assertFalse(none.refuses)
        assertNull(none.healDetail)
        assertEquals(DuplicateVerdict.NONE,
            DuplicateAdjudication.decide(null, ShizukuInventory.One(a), current, 3_000).verdict)

        val fresh = DuplicateAdjudication.decide(null, ShizukuInventory.Multiple(listOf(b, a)), current, 3_000)
        assertEquals(DuplicateVerdict.ADJUDICATE, fresh.verdict)
        assertEquals("shizuku_duplicate", fresh.healDetail)
        assertEquals(listOf(a, b), fresh.adjudication?.identities)
    }

    @Test
    fun liveInRequiresTwoRecordedIdentitiesInTheCurrentInventory() {
        val adjudication = DuplicateAdjudication(listOf(a, b), adjudicator, 2_000)
        assertTrue(adjudication.liveIn(ShizukuInventory.Multiple(listOf(a, b))))
        assertFalse(adjudication.liveIn(ShizukuInventory.Multiple(listOf(a, c))))
        assertFalse(adjudication.liveIn(ShizukuInventory.One(a)))
        assertFalse(adjudication.liveIn(ShizukuInventory.Absent))
        assertFalse(adjudication.liveIn(ShizukuInventory.Unavailable))
        // A recycled pid with another start time is a different server.
        val recycled = ShizukuServerIdentity.Present(a.pid, a.startTicks + 1)
        assertFalse(adjudication.liveIn(ShizukuInventory.Multiple(listOf(recycled, b))))
    }

    @Test
    fun encodingRoundTripsAndContainsNoRecordSeparator() {
        val adjudication = DuplicateAdjudication(listOf(a, b), adjudicator, 2_000)
        val encoded = adjudication.encode()
        assertFalse(encoded.contains('|'))
        assertEquals("2100:41000,2380:43500;5200:9100;2000", encoded)
        assertEquals(adjudication, DuplicateAdjudication.decode(encoded))
        assertEquals(DuplicateAdjudication(listOf(a, b), null, 0),
            DuplicateAdjudication.decode("2100:41000,2380:43500;;0"))
        assertNull(DuplicateAdjudication.decode(""))
        assertNull(DuplicateAdjudication.decode("2100:41000,2380:43500"))
        assertEquals(listOf(a), DuplicateAdjudication.parseIdentities("2100:41000,bad,0:1,7"))
    }

    @Test
    fun storeRoundTripsTheAdjudicationInTheExistingFieldCount() {
        val prefs = FakeSharedPreferences()
        val store = ShizukuIncidentStore(prefs)
        val stored = store.update(1_000) { adjudicated(a, b) }
        assertEquals(stored, store.open())
        assertEquals(DuplicateAdjudication(listOf(a, b), adjudicator, 2_000), store.open()?.duplicate())
        val raw = prefs.getString(OPEN, null)!!
        // Still 10 fields: a rolled-back build stores the duplicate field as opaque text.
        assertEquals(10, raw.split('|').size)

        val cleared = store.update(4_000) { it.withoutDuplicate() }
        assertEquals(cleared, store.open())
        assertNull(store.open()?.duplicate())
    }

    @Test
    fun storeDecodesOldNineAndTenFieldRecords() {
        val prefs = FakeSharedPreferences()
        val store = ShizukuIncidentStore(prefs)
        check(prefs.edit().putString(OPEN, "1000|DEFERRED|PENDING|PENDING|PENDING||5000|0|0").commit())
        val nine = store.open()!!
        assertEquals(RecoveryStage.DEFERRED, nine.spawn)
        assertEquals(5_000L, nine.nextStartAtMs)
        assertNull(nine.duplicateIdentities)
        assertNull(nine.duplicate())

        check(prefs.edit().putString(OPEN,
            "1000|DUPLICATE|PENDING|PENDING|PENDING||0|0|0|2100:41000,2380:43500").commit())
        val ten = store.open()!!
        assertEquals("2100:41000,2380:43500", ten.duplicateIdentities)
        assertNull(ten.duplicateAdjudication)
        assertEquals(listOf(a, b), ten.duplicate()?.identities)
        val decision = DuplicateAdjudication.decide(ten, ShizukuInventory.Absent, current, 3_000)
        assertEquals(DuplicateVerdict.DISCARD, decision.verdict)
        store.update(3_000) { decision.applyTo(it) }
        assertEquals(RecoveryStage.PENDING, store.open()?.spawn)
        assertNull(store.open()?.duplicate())
    }

    private companion object {
        const val OPEN = "coordinatorIncidentOpen"
    }
}
