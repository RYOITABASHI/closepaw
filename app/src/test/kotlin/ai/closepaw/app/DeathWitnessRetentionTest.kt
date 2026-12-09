package ai.closepaw.app

import java.time.ZoneId
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Item 7 (recurrence-prevention bundle): death-witness retention. Written without the ability to
 * run Gradle on the authoring machine; expected to be executed by CI.
 */
class DeathWitnessRetentionTest {
    private val death = 1_796_089_515_000L
    private val jst: ZoneId = ZoneId.of("Asia/Tokyo")

    private fun line(atMs: Long, level: String = "I", tag: String = "Tag", msg: String = "filler") =
        "%d.%03d  1000  2000 %s %s: %s".format(atMs / 1000, atMs % 1000, level, tag, msg)

    private fun bytes(lines: List<String>) = lines.sumOf { it.toByteArray(Charsets.UTF_8).size + 1 }

    /** 100 ms cadence over [death - 75 s, death + 5 s): every 50th line is adbd, every 7th (offset 3) a warning. */
    private fun busyWindow(): List<String> = (0 until 800).map { i ->
        val t = death - 75_000 + i * 100L
        when {
            i % 50 == 0 -> line(t, tag = "adbd", msg = "event $i")
            i % 7 == 3 -> line(t, level = "W", msg = "warn $i")
            else -> line(t, msg = "filler $i")
        }
    }

    // ---- coverage-preserving cap -------------------------------------------------------------------

    @Test fun capKeepsTimeCoverageAndPriorityLinesUnderBytePressure() {
        val all = busyWindow()
        assertTrue(bytes(all) > 8 * 1024)
        val kept = DeathWitnessPlan.mergeWindow(emptyList(), all, death, maxLines = 100, maxBytes = 8 * 1024)
        assertTrue(kept.size <= 100)
        assertTrue(bytes(kept) <= 8 * 1024)
        // earliest and latest lines of the window are always kept
        assertEquals(all.first(), kept.first())
        assertEquals(all.last(), kept.last())
        // every priority-0 (adbd) line survives
        assertEquals(all.filter { it.contains("adbd:") }, kept.filter { it.contains("adbd:") })
        // no stretch of time disappears: consecutive kept stamps are at most 3 s apart
        val stamps = kept.map { checkNotNull(DeathWitnessPlan.lineEpochMs(it)) }
        assertTrue(stamps.zipWithNext().all { (a, b) -> b - a <= 3_000 })
        assertTrue(DeathWitnessPlan.windowCoverageMs(kept, death) >= DeathWitnessPlan.COVERAGE_REQUIRED_MS)
    }

    @Test fun capDropsLowPriorityBeforeHighPriority() {
        val lines = (0 until 40).map { i ->
            val t = death - 60_000 + i * 1_000L
            if (i == 20) line(t, tag = "AdbDebuggingManager", msg = "host connected") else line(t, msg = "filler $i")
        }
        val kept = DeathWitnessPlan.capByPriority(lines, maxLines = 3, maxBytes = 10_000)
        assertEquals(3, kept.size)
        assertEquals(lines.first(), kept.first())
        assertEquals(lines.last(), kept.last())
        assertTrue(kept.any { it.contains("AdbDebuggingManager") })
    }

    @Test fun capIsIdentityWhenWithinBounds() {
        val lines = (0 until 5).map { line(death - 10_000 + it * 1_000L) }
        assertEquals(lines, DeathWitnessPlan.capByPriority(lines, 100, 100_000))
        assertEquals(emptyList<String>(), DeathWitnessPlan.capByPriority(emptyList(), 1, 1))
    }

    @Test fun windowRangeIsMinus75sToPlus5sAndDropsUnstampedLines() {
        val tooOld = line(death - 75_001)
        val first = line(death - 75_000)
        val atDeath = line(death)
        val last = line(death + 5_000)
        val tooLate = line(death + 5_001)
        val merged = DeathWitnessPlan.mergeWindow(
            emptyList(), listOf("--------- beginning of main", tooLate, last, atDeath, tooOld, first, first), death,
        )
        assertEquals(listOf(first, atDeath, last), merged)
    }

    @Test fun rollingSpoolCapKeepsSixtySecondsWhenTheSpoolHasThem() {
        // 5 minutes at 100 ms (3000 lines), squeezed into a small cap as the old spool would have been.
        val spoolLines = (0 until 3_000).map { i -> line(death - 300_000 + i * 100L, msg = "filler $i") }
        val spool = DeathWitnessPlan.mergeLogcatSpool(emptyList(), spoolLines, death, maxLines = 500, maxBytes = 24 * 1024)
        assertTrue(spool.size <= 500)
        assertEquals(spoolLines.first(), spool.first())
        val window = DeathWitnessPlan.mergeWindow(emptyList(), spool, death)
        assertTrue(DeathWitnessPlan.windowCoverageMs(window, death) >= DeathWitnessPlan.COVERAGE_REQUIRED_MS)
        // a death captured from the spool alone reports the coverage
        val snapshot = DeathWitnessPlan.assemble(
            detectedAtMs = death, detectedUptimeS = 1, lastSeen = WitnessRecord(),
            settings = DeathSettings(null, null), wifi = DeathWifiState(false, null, null, null),
            ring = emptyList(), logcatSpool = spool,
        )
        assertTrue(snapshot.preDeathCoverageOk)
        assertTrue(snapshot.preDeathCoverageMs >= 60_000)
    }

    @Test fun coverageOkIsFalseWhenTheLogIsShort() {
        val short = (0..30).map { line(death - 30_000 + it * 1_000L) }
        assertEquals(30_000L, DeathWitnessPlan.windowCoverageMs(short, death))
        val snapshot = DeathWitnessPlan.assemble(
            detectedAtMs = death, detectedUptimeS = 1, lastSeen = WitnessRecord(),
            settings = DeathSettings(null, null), wifi = DeathWifiState(false, null, null, null),
            ring = emptyList(), logcatSpool = short,
        )
        assertFalse(snapshot.preDeathCoverageOk)
        assertEquals(30_000L, snapshot.preDeathCoverageMs)
        // a quiet tail (nothing in the last 30 s) also counts against coverage
        val quietTail = (0..45).map { line(death - 75_000 + it * 1_000L) }
        assertEquals(45_000L, DeathWitnessPlan.windowCoverageMs(quietTail, death))
        assertEquals(0L, DeathWitnessPlan.windowCoverageMs(emptyList(), death))
        assertEquals(0L, DeathWitnessPlan.windowCoverageMs(listOf("no stamp"), death))
        val ok = (0..75).map { line(death - 75_000 + it * 1_000L) }
        assertTrue(DeathWitnessPlan.windowCoverageMs(ok, death) >= DeathWitnessPlan.COVERAGE_REQUIRED_MS)
    }

    @Test fun harvestWindowRaisesCoverageOfASnapshotThatStartedShort() {
        val spool = (0..40).map { line(death - 75_000 + it * 1_000L) } // ends at death - 35 s
        val base = DeathWitnessPlan.assemble(
            detectedAtMs = death, detectedUptimeS = 1, lastSeen = WitnessRecord(),
            settings = DeathSettings(null, null), wifi = DeathWifiState(false, null, null, null),
            ring = emptyList(), logcatSpool = spool,
        )
        assertFalse(base.preDeathCoverageOk)
        val full = (0..80).map { line(death - 75_000 + it * 1_000L) }
        val harvest = DeathHarvest(
            harvestedAtMs = death + 60_000, logcatLines = emptyList(),
            server = WitnessObs.Absent, adbd = WitnessObs.Absent, serverCgroup = null, adbdCgroup = null,
            wifiRecLines = emptyList(), windowLines = full, adbHostLines = listOf("post-D|x"),
        )
        val done = DeathWitnessPlan.completeHarvest(base, harvest)
        assertTrue(done.preDeathCoverageOk)
        assertEquals(full, done.preDeathWindow)
        assertEquals(emptyList<String>(), done.harvest?.windowLines)
        assertEquals(listOf("post-D|x"), done.adbHostHistory)
        // a later spool refresh never shrinks the window
        val refreshed = DeathWitnessPlan.refreshFromSpool(done, spool)
        assertEquals(done.preDeathWindow, refreshed.preDeathWindow)
        assertEquals(done, DeathWitnessPlan.decodeSnapshot(DeathWitnessPlan.encodeSnapshot(done)))
    }

    // ---- power / USB extras ------------------------------------------------------------------------

    @Test fun batteryExtrasParseWithLabelsAndMissingExtras() {
        val usb = DeathPowerWitness.withBattery(DeathPowerState(), plugged = 2, status = 2, level = 87, scale = 100, atMs = 10)
        assertEquals("usb", usb.plugged)
        assertEquals("charging", usb.status)
        assertEquals(87, usb.level)
        assertEquals(10L, usb.batteryAtMs)
        assertEquals("ac+usb", DeathPowerWitness.pluggedLabel(3))
        assertEquals("none", DeathPowerWitness.pluggedLabel(0))
        assertEquals("wireless", DeathPowerWitness.pluggedLabel(4))
        assertNull(DeathPowerWitness.pluggedLabel(-1))
        assertEquals(75, DeathPowerWitness.withBattery(DeathPowerState(), 0, 3, 150, 200, 1).level)
        // all extras missing (or the -1 default) leaves the state untouched; nothing is fabricated
        assertEquals(DeathPowerState(), DeathPowerWitness.withBattery(DeathPowerState(), null, null, null, null, 5))
        assertEquals(DeathPowerState(), DeathPowerWitness.withBattery(DeathPowerState(), -1, -1, -1, -1, 5))
        // a missing extra keeps what was known
        val partial = DeathPowerWitness.withBattery(usb, null, null, 50, 100, 20)
        assertEquals("usb", partial.plugged)
        assertEquals(50, partial.level)
        assertNull(DeathPowerState().plugged)
    }

    @Test fun usbExtrasParseFunctionFlagsAndMissingExtras() {
        val state = DeathPowerWitness.withUsb(
            DeathPowerState(),
            mapOf("connected" to true, "configured" to true, "adb" to true, "mtp" to true, "ptp" to false,
                "host_connected" to false, "Weird-Name" to true),
            atMs = 7,
        )
        assertEquals(true, state.usbConnected)
        assertEquals(true, state.usbConfigured)
        assertEquals(listOf("adb", "mtp"), state.usbFunctions)
        assertEquals(7L, state.usbAtMs)
        assertEquals(DeathPowerState(), DeathPowerWitness.withUsb(DeathPowerState(), emptyMap(), 9))
        // only `connected` present: configured stays unknown, not false
        val connectedOnly = DeathPowerWitness.withUsb(DeathPowerState(), mapOf("connected" to false), 1)
        assertEquals(false, connectedOnly.usbConnected)
        assertNull(connectedOnly.usbConfigured)
        assertTrue(state.describe().contains("fn=adb,mtp"))
        assertTrue(DeathPowerState().describe().contains("plugged=?"))
    }

    @Test fun powerAndUsbTransitionsBecomeRingEvents() {
        val none = DeathPowerWitness.withBattery(DeathPowerState(), 0, 3, 80, 100, 1)
        val usb = DeathPowerWitness.withBattery(none, 2, 2, 80, 100, 2)
        assertNull(DeathPowerWitness.batteryTransition(DeathPowerState(), none, 1, 1)) // baseline only
        assertNull(DeathPowerWitness.batteryTransition(none, none.copy(level = 79), 2, 2)) // level tick
        assertEquals(DeathPowerWitness.KIND_POWER_CONNECTED, DeathPowerWitness.batteryTransition(none, usb, 2, 2)?.kind)
        assertEquals(DeathPowerWitness.KIND_POWER_DISCONNECTED, DeathPowerWitness.batteryTransition(usb, none, 3, 3)?.kind)
        assertTrue(DeathPowerWitness.batteryTransition(none, usb, 2, 2)!!.detail.contains("prev=none"))
        assertEquals(
            DeathPowerWitness.KIND_POWER_DISCONNECTED,
            DeathPowerWitness.powerActionEvent(false, none, 4, 4).kind,
        )

        val connected = DeathPowerWitness.withUsb(DeathPowerState(), mapOf("connected" to true, "configured" to true, "adb" to true), 5)
        val dropped = DeathPowerWitness.withUsb(connected, mapOf("connected" to false, "configured" to false), 6)
        assertEquals(DeathPowerWitness.KIND_USB_STATE, DeathPowerWitness.usbTransition(connected, dropped, 6, 6)?.kind)
        assertNull(DeathPowerWitness.usbTransition(connected, connected.copy(usbAtMs = 99), 7, 7))
        // events survive the ring encoding
        val event = checkNotNull(DeathPowerWitness.usbTransition(connected, dropped, 6, 6))
        assertEquals(event, DeathWitnessPlan.decodeEvent(DeathWitnessPlan.encodeEvent(event)))
    }

    @Test fun powerStateJsonRoundTripsAndOldFilesDecodeAsNull() {
        val state = DeathPowerWitness.withUsb(
            DeathPowerWitness.withBattery(DeathPowerState(), 2, 2, 55, 100, 3),
            mapOf("connected" to true, "configured" to false, "adb" to true), 4,
        )
        val json = Json.parseToJsonElement(DeathPowerWitness.encode(state).toString())
        assertEquals(state, DeathPowerWitness.decode(json))
        assertNull(DeathPowerWitness.decode(null))
        assertNull(DeathPowerWitness.decode(Json.parseToJsonElement("\"x\"")))
        assertEquals(DeathPowerState(), DeathPowerWitness.decode(Json.parseToJsonElement("{}")))
    }

    // ---- adb host history --------------------------------------------------------------------------

    private val fakePublicKey = "QAAAAK" + "abcdEFGH0123+/".repeat(50) + "="

    @Test fun adbHostHistoryKeepsLabelsAndFingerprintsButNoKeyMaterial() {
        val output = listOf(
            DeathPowerWitness.ADB_SECTION_DUMPSYS,
            "user_keys: $fakePublicKey alice@laptop",
            "<adbKey key=\"$fakePublicKey\" lastConnection=\"1796089400000\"/>",
            "lastConnection=1796089400000 host=alice@laptop",
            "-----BEGIN PRIVATE KEY-----",
            "adb_wifi: enabled=true connected=0",
            DeathPowerWitness.ADB_SECTION_LOGCAT,
            "1796089500.123   500   500 I AdbDebuggingManager: Host alice@laptop connected",
            "1796089501.200   100   100 I adbd: host disconnected, restarting",
        ).joinToString("\n")
        val lines = DeathPowerWitness.parseAdbHostHistory(output)
        val fp = DeathPowerWitness.fingerprintPrefix(fakePublicKey)
        assertTrue(lines.any { it == "D|user_keys: key#$fp alice@laptop" })
        assertTrue(lines.any { it.contains("lastConnection=\"1796089400000\"") && it.contains("key#$fp") })
        assertTrue(lines.any { it.startsWith("D|lastConnection=1796089400000") })
        assertTrue(lines.any { it.startsWith("L|1796089500.123") && it.contains("alice@laptop") })
        assertTrue(lines.none { it.contains("PRIVATE KEY") })
        assertTrue(lines.none { it.contains("abcdEFGH0123") })
        assertNull(Regex("[A-Za-z0-9+/=_-]{32,}").find(lines.joinToString("\n")))
        assertEquals(8, fp.length)
        // origin tag for post-death readings
        assertTrue(DeathPowerWitness.parseAdbHostHistory(output, origin = "post-").all { it.startsWith("post-") })
    }

    @Test fun adbHostHistoryIsBounded() {
        val dump = (0 until 100).map { "lastConnection=$it host=h$it" }
        val logcat = (0 until 500).map { "${1_796_089_000 + it}.000  1  1 I adbd: host connect $it" }
        val output = (listOf(DeathPowerWitness.ADB_SECTION_DUMPSYS) + dump +
            listOf(DeathPowerWitness.ADB_SECTION_LOGCAT) + logcat).joinToString("\n")
        val lines = DeathPowerWitness.parseAdbHostHistory(output)
        assertTrue(lines.size <= DeathPowerWitness.ADB_HOST_MAX_LINES)
        assertEquals(DeathPowerWitness.ADB_DUMP_MAX_LINES, lines.count { it.startsWith("D|") })
        assertTrue(lines.last().endsWith("host connect 499"))
        assertTrue(lines.none { it.endsWith("host connect 0") })
        assertEquals(emptyList<String>(), DeathPowerWitness.parseAdbHostHistory("no markers at all"))
        // the rolling merge is de-duplicated and bounded to its newest entries
        val merged = DeathPowerWitness.mergeAdbHostHistory(
            (0 until 100).map { "a$it" }, (50 until 200).map { "a$it" }, max = 120,
        )
        assertEquals(120, merged.size)
        assertEquals("a199", merged.last())
        assertEquals(merged.distinct(), merged)
        // very long lines are clipped
        val long = DeathPowerWitness.sanitizeAdbLine("x ".repeat(500))!!
        assertTrue(long.length <= 240)
        assertNull(DeathPowerWitness.sanitizeAdbLine("   "))
    }

    @Test fun adbHostHistoryCommandCollectsDumpsysAndLogcat() {
        val command = DeathPowerWitness.buildAdbHostHistoryCommand(death, jst)
        assertTrue(command.contains(DeathPowerWitness.ADB_SECTION_DUMPSYS))
        assertTrue(command.contains(DeathPowerWitness.ADB_SECTION_LOGCAT))
        assertTrue(command.contains("dumpsys adb"))
        assertTrue(command.contains("logcat -b main -b system -d -v epoch -T \"12-01 10:15:15.000\""))
        assertTrue(command.contains("AdbDebuggingManager"))
        assertTrue(command.contains("timeout 5"))
        assertEquals(
            listOf("level: 80"),
            DeathPowerWitness.sanitizePowerLines(listOf("  level: 80", "serial: ABC123", "")),
        )
    }

    // ---- snapshot / harvest wiring -----------------------------------------------------------------

    private fun baseSnapshot(power: DeathPowerState? = null, adb: List<String> = emptyList(), spool: List<String> = emptyList()) =
        DeathWitnessPlan.assemble(
            detectedAtMs = death, detectedUptimeS = 42, lastSeen = WitnessRecord(),
            settings = DeathSettings("1", "1"), wifi = DeathWifiState(true, "wifi", null, true),
            ring = emptyList(), logcatSpool = spool, power = power, adbHostHistory = adb,
        )

    @Test fun snapshotRoundTripsWithAndWithoutTheNewFields() {
        val without = baseSnapshot()
        assertNull(without.power)
        assertEquals(emptyList<String>(), without.preDeathWindow)
        assertFalse(without.preDeathCoverageOk)
        assertEquals(without, DeathWitnessPlan.decodeSnapshot(DeathWitnessPlan.encodeSnapshot(without)))

        val power = DeathPowerWitness.withUsb(
            DeathPowerWitness.withBattery(DeathPowerState(), 2, 2, 90, 100, 1),
            mapOf("connected" to true, "configured" to true, "adb" to true), 2,
        )
        val spool = busyWindow()
        val with = baseSnapshot(power, listOf("D|lastConnection=1 host=h"), spool)
        assertEquals(power, with.power)
        assertTrue(with.preDeathCoverageOk)
        val decoded = checkNotNull(DeathWitnessPlan.decodeSnapshot(DeathWitnessPlan.encodeSnapshot(with)))
        assertEquals(with, decoded)
        assertEquals(power, decoded.power)
        assertEquals(with.preDeathWindow, decoded.preDeathWindow)

        val encoded = Json.parseToJsonElement(DeathWitnessPlan.encodeSnapshot(with)).jsonObject
        val missing = encoded["attribution"]!!.jsonObject["missingEvidence"].toString()
        assertFalse(missing.contains("pre_death_window_60s"))
        assertFalse(missing.contains("usb_charging_state"))
        assertTrue(DeathWitnessPlan.encodeSnapshot(without).contains("pre_death_window_60s"))
    }

    @Test fun snapshotsWrittenBeforeItem7StillDecode() {
        val newKeys = setOf("power", "adbHostHistory", "preDeathWindow", "preDeathCoverageMs", "preDeathCoverageOk")
        val encoded = Json.parseToJsonElement(DeathWitnessPlan.encodeSnapshot(baseSnapshot(spool = busyWindow()))).jsonObject
        val old = JsonObject(encoded.filterKeys { it !in newKeys }).toString()
        val decoded = checkNotNull(DeathWitnessPlan.decodeSnapshot(old))
        assertNull(decoded.power)
        assertEquals(emptyList<String>(), decoded.adbHostHistory)
        assertEquals(emptyList<String>(), decoded.preDeathWindow)
        assertEquals(0L, decoded.preDeathCoverageMs)
        assertFalse(decoded.preDeathCoverageOk)
        // the minimal legacy shape
        val legacy = checkNotNull(DeathWitnessPlan.decodeSnapshot("""{"detectedAtMs":$death,"pendingHarvest":false}"""))
        assertNull(legacy.power)
        assertFalse(legacy.preDeathCoverageOk)
        // a file with a window but no coverage fields recomputes them
        val windowOnly = JsonObject(encoded.filterKeys { it != "preDeathCoverageMs" && it != "preDeathCoverageOk" }).toString()
        assertTrue(checkNotNull(DeathWitnessPlan.decodeSnapshot(windowOnly)).preDeathCoverageOk)
    }

    @Test fun mergeKeepsTheFirstPowerReadingAndUnionsWindowAndHistory() {
        val atDeath = DeathPowerWitness.withBattery(DeathPowerState(), 2, 2, 90, 100, 1)
        val later = DeathPowerWitness.withBattery(DeathPowerState(), 0, 3, 89, 100, 9)
        val first = (0..40).map { line(death - 75_000 + it * 1_000L) }
        val second = (40..75).map { line(death - 75_000 + it * 1_000L) }
        val stored = baseSnapshot(atDeath, listOf("D|a"), first)
        val incoming = baseSnapshot(later, listOf("D|b"), second)
        val merged = DeathWitnessPlan.mergeSnapshot(stored, incoming)
        assertEquals(atDeath, merged.power)
        assertEquals(listOf("D|a", "D|b"), merged.adbHostHistory)
        assertTrue(merged.preDeathCoverageOk)
        assertEquals(76, merged.preDeathWindow.size)
        // no stored copy: the incoming one is taken as is
        assertEquals(incoming, DeathWitnessPlan.mergeSnapshot(null, incoming))
        // a stored copy without power adopts the incoming reading
        assertEquals(later, DeathWitnessPlan.mergeSnapshot(baseSnapshot(), incoming).power)
    }

    @Test fun harvestCommandCarriesTheNewSectionsAndUsesClassIdentityCounting() {
        val command = DeathWitnessPlan.buildHarvestCommand(death)
        assertTrue(command.contains("===DEATH_WINDOW==="))
        assertTrue(command.contains("===DEATH_ADBHOST==="))
        assertTrue(command.contains("===DEATH_POWER==="))
        assertTrue(command.contains("-v epoch"))
        assertTrue(command.contains(ShizukuServerForms.SERVER_PIDS_FUNCTION))
        assertTrue(command.contains("sp=\$(${ShizukuServerForms.SERVER_PIDS_FN} | head -n 1)"))
        assertFalse(command.contains("sp=\$(pidof shizuku_server"))
        // the pre-existing sections are still there
        assertTrue(command.contains("dumpsys wifi"))
        assertTrue(command.contains("===DEATH_LAUNCH==="))
        val window = DeathWitnessPlan.buildWindowCommand(death, jst)
        assertTrue(window.contains("-T \"12-01 10:44:00.000\""))
        assertTrue(window.contains("hi=1796089520.000"))
        assertTrue(window.contains("logcat -b main -b system -b events -b crash -d -v epoch"))
    }

    @Test fun spoolCommandIsUnfilteredAndIncremental() {
        val now = death
        val first = DeathWitnessPlan.buildLogcatSpoolCommand(now, null, jst)
        assertTrue(first.contains("-b main -b system -b events -b crash -d -v epoch -T \"12-01 10:40:15.000\""))
        assertFalse(first.contains("grep"))
        assertTrue(first.contains("tail -c ${DeathWitnessPlan.SPOOL_FETCH_MAX_BYTES}"))
        // 20 s since the previous sample: dump from 5 s before it
        val incremental = DeathWitnessPlan.buildLogcatSpoolCommand(now, now - 20_000, jst)
        assertTrue(incremental.contains("-T \"12-01 10:44:50.000\""))
        // a stale marker is clamped to the 5-minute floor
        val stale = DeathWitnessPlan.buildLogcatSpoolCommand(now, now - 3_600_000, jst)
        assertTrue(stale.contains("-T \"12-01 10:40:15.000\""))
    }

    @Test fun harvestParserReadsWindowAdbHostAndPowerSections() {
        val windowLines = listOf(
            line(death - 75_000), line(death - 30_000, tag = "adbd", msg = "restarting"), line(death + 4_000),
            line(death + 9_000),
        )
        val output = (
            listOf("===DEATH_IDENT===", "srv=1:2 cg=", "adbd=3:4 cg=", "===DEATH_WINDOW===") + windowLines +
                listOf(
                    "===DEATH_ADBHOST===", DeathPowerWitness.ADB_SECTION_DUMPSYS, "user_keys: $fakePublicKey bob@desk",
                    DeathPowerWitness.ADB_SECTION_LOGCAT,
                    "1796089530.000 1 1 I AdbDebuggingManager: Host bob@desk connected",
                    "===DEATH_POWER===", "level: 80", "serial: SECRET123", "USB powered: true",
                )
            ).joinToString("\n")
        val harvest = checkNotNull(DeathWitnessPlan.parseHarvest(output, death, death + 60_000))
        // the +9 s line is outside [death - 75 s, death + 5 s]
        assertEquals(windowLines.take(3), harvest.windowLines)
        assertTrue(harvest.adbHostLines.isNotEmpty())
        assertTrue(harvest.adbHostLines.all { it.startsWith("post-") })
        assertTrue(harvest.adbHostLines.none { it.contains("abcdEFGH0123") })
        assertTrue(harvest.adbHostLines.any { it.contains("bob@desk") })
        assertEquals(listOf("level: 80", "USB powered: true"), harvest.powerLines)
        // harvest JSON carries the new lists and an old harvest object without them still decodes
        val done = DeathWitnessPlan.completeHarvest(baseSnapshot(), harvest)
        assertNotNull(done.harvest)
        assertEquals(harvest.powerLines, done.harvest?.powerLines)
        assertEquals(done, DeathWitnessPlan.decodeSnapshot(DeathWitnessPlan.encodeSnapshot(done)))
        val oldHarvest = """{"detectedAtMs":$death,"pendingHarvest":false,"harvest":{"harvestedAtMs":5,"logcatLines":["l"]}}"""
        val decoded = checkNotNull(DeathWitnessPlan.decodeSnapshot(oldHarvest))
        assertEquals(emptyList<String>(), decoded.harvest?.windowLines)
        assertEquals(emptyList<String>(), decoded.harvest?.powerLines)
    }

    // ---- review D9: logcat spool / window / harvest lines are redacted before persisting ----------

    @Test fun logcatLinesAreRedactedBeforePersistingButKeepTimestampsAndTags() {
        val hexToken = "0123456789abcdef".repeat(2) // 32 hex chars (40+ would be redacted as key#<fp>)
        val keyLine = line(death - 40_000, tag = "AdbDebuggingManager", msg = "Received public key $fakePublicKey bob@desk")
        val tokenLine = line(death - 30_000, tag = "SomeApp", msg = "session $hexToken ok")
        val secretLine = line(death - 20_000, tag = "OtherApp", msg = "login password=hunter2")
        val classLine = line(death - 10_000, level = "E", tag = "AndroidRuntime",
            msg = "at Lrikka/shizuku/server/ShizukuServiceManager;.onCreate")
        val plain = line(death - 5_000, tag = "adbd", msg = "restarting")
        val raw = listOf(keyLine, tokenLine, secretLine, classLine, plain)
        val fp = SecretRedaction.fingerprintPrefix(fakePublicKey)
        fun assertClean(lines: List<String>, label: String) {
            val text = lines.joinToString("\n")
            assertFalse(label, text.contains("abcdEFGH0123"))
            assertFalse(label, text.contains(hexToken))
            assertFalse(label, text.contains("hunter2"))
            assertNull(label, Regex("[0-9a-f]{32,}").find(text))
            // timestamps and tags stay, so stamps parse and the window keeps every line in time order
            assertEquals(label, raw.map { DeathWitnessPlan.lineEpochMs(it) }, lines.map { DeathWitnessPlan.lineEpochMs(it) })
            assertTrue(label, lines[0].contains(" I AdbDebuggingManager: Received public key key#$fp bob@desk"))
            assertTrue(label, lines[1].endsWith(" I SomeApp: session ${SecretRedaction.TOKEN_PLACEHOLDER} ok"))
            assertTrue(label, lines[2].endsWith(" I OtherApp: ${SecretRedaction.REDACTED_MESSAGE}"))
            // digit-free JNI class paths are evidence, not tokens
            assertEquals(label, classLine, lines[3])
            assertEquals(label, plain, lines[4])
        }
        // rolling spool (what DeathWitnessStore.appendLogcatSpool writes to disk)
        assertClean(DeathWitnessPlan.mergeLogcatSpool(emptyList(), raw, death,
            maxLines = DeathWitnessPlan.SPOOL_MAX_LINES, maxBytes = DeathWitnessPlan.SPOOL_MAX_BYTES), "spool")
        // an older, unsanitized spool on disk is cleaned on the next merge
        assertClean(DeathWitnessPlan.mergeLogcatSpool(raw, emptyList(), death), "old spool")
        // pre-death window, snapshot assembly and harvest window / logcat lines
        assertClean(DeathWitnessPlan.mergeWindow(emptyList(), raw, death), "window")
        val output = (listOf("===DEATH_LOGCAT===") + raw + listOf("===DEATH_IDENT===", "srv=1:2 cg=", "adbd=3:4 cg=",
            "===DEATH_WINDOW===") + raw).joinToString("\n")
        val harvest = checkNotNull(DeathWitnessPlan.parseHarvest(output, death, death + 60_000))
        assertClean(harvest.windowLines, "harvest window")
        assertClean(harvest.logcatLines, "harvest logcat")
        val done = DeathWitnessPlan.completeHarvest(baseSnapshot(), harvest)
        val encoded = DeathWitnessPlan.encodeSnapshot(done)
        assertFalse(encoded.contains("abcdEFGH0123"))
        assertFalse(encoded.contains(hexToken))
        assertFalse(encoded.contains("hunter2"))
        // idempotent: re-sanitizing persisted lines changes nothing
        val once = SecretRedaction.sanitizeLogLines(raw)
        assertEquals(once, SecretRedaction.sanitizeLogLines(once))
        // the adb host sanitizer keeps its behaviour through the shared helper
        assertEquals("user_keys: key#$fp alice@laptop", DeathPowerWitness.sanitizeAdbLine("user_keys: $fakePublicKey alice@laptop"))
    }
}
