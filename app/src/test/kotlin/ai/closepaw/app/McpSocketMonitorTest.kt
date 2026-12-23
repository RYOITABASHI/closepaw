package ai.closepaw.app

import ai.closepaw.app.McpSocketMonitor.Action
import ai.closepaw.mcp.McpBackend
import ai.closepaw.mcp.McpHandler
import ai.closepaw.mcp.McpHttpServer
import ai.closepaw.mcp.McpRunRegistry
import ai.closepaw.mcp.superviseAccepts
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test

class McpSocketMonitorTest {
    @Test fun acceptExitIsSilentOnlyForStoppedListener() {
        for (stopped in listOf(false, true)) {
            var closed = false
            val exits = mutableListOf<String>()
            superviseAccepts<Unit>({ closed }, {
                closed = stopped
                throw SocketException()
            }, {}, { exits.add(it) }) { true }
            assertEquals(if (stopped) emptyList() else listOf("accept socket exception"), exits)

            closed = false
            exits.clear()
            superviseAccepts({ closed }, { Unit }, {}, { exits.add(it) }) {
                closed = stopped
                false
            }
            assertEquals(if (stopped) emptyList() else listOf("accept registration rejected"), exits)
        }
    }

    @Test fun successfulAcceptResetsOnlyConsecutiveIoFailures() {
        var attempts = 0
        val errors = mutableListOf<String>()
        val exits = mutableListOf<String>()
        superviseAccepts<Unit>({ attempts > 20 }, {
            if (++attempts != 10) throw IOException()
        }, { errors.add(it) }, { exits.add(it) }) { true }
        assertEquals(20, attempts)
        assertEquals(19, errors.size)
        assertEquals(listOf("accept not progressing"), exits)
    }

    @Test fun acceptBoundaryReportsUnexpectedThrowableOnce() {
        val errors = mutableListOf<String>()
        val exits = mutableListOf<String>()
        superviseAccepts({ false }, { Unit }, { errors.add(it) }, { exits.add(it) }) {
            throw AssertionError()
        }
        assertEquals(listOf("accept loop failed: AssertionError"), errors)
        assertEquals(errors, exits)
    }

    @Test fun countsOnlyLocalCloseWait() {
        assertEquals(1, McpSocketMonitor.count(sequenceOf(
            " sl local_address rem_address st",
            " 0: 0100007F:2240 0100007F:AAAA 08 0",
            " 1: 0100007F:AAAA 0100007F:2240 08 0",
            " 2: 00000000:2240 00000000:0000 0A 0",
            " 3: 0100007F:2240",
        )))
    }

    @Test fun needsSustainedPressureAndCanUseFlightCountAlone() {
        val plan = McpSocketMonitor()
        assertEquals(Action.WATCH, plan.sample(0, 8, 0))
        assertEquals(Action.OK, plan.sample(10_000, 7, 15))
        assertEquals(Action.WATCH, plan.sample(20_000, null, 16))
        assertEquals(Action.WATCH, plan.sample(30_000, null, 16))
        assertEquals(Action.RESTART, plan.sample(40_000, null, 16))
    }

    @Test fun escalatesThirdRestartInWindowAndAgesOutOldBreaches() {
        val plan = McpSocketMonitor()
        fun breach(at: Long): Action {
            plan.sample(at, 8, 1)
            plan.sample(at + 10_000, 8, 1)
            return plan.sample(at + 20_000, 8, 1)
        }
        assertEquals(Action.RESTART, breach(0))
        assertEquals(Action.RESTART, breach(30_000))
        assertEquals(Action.ESCALATE, breach(60_000))
        assertEquals(Action.RESTART, breach(700_000))
    }

    @Test fun probeReachesRealPreAuthDispatch() = runBlocking {
        val backend = object : McpBackend {
            override fun stopRun(runHandle: String): Boolean = error("unexpected stop")
            override fun status(): McpBackend.Status = error("unexpected status")
        }
        val handler = McpHandler({ error("unexpected auth") }, McpRunRegistry(), backend, {}, "test")
        val server = McpHttpServer(handler, 0, InetAddress.getByName("127.0.0.1"))
        try {
            server.start()
            val probe = McpLoopbackProbe(server.boundPort)
            assertEquals(ProbeOutcome.SUCCESS, probe.run())
            assertEquals(true, probe.connected)
            assertEquals(true, server.lastAcceptAtMs != null)
        } finally {
            server.stop()
        }
    }

    @Test fun probeSendsOnlyEmptyGetAndDistinguishesSilenceFromBadResponses() = runBlocking {
        for (response in listOf("", "HTTP/1.1 500 Internal Server Error\r\n\r\n", "HTTP/1.1 404 Not Found\r\n\r\n")) {
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
                server.soTimeout = 5_000
                val peer = async(Dispatchers.IO) {
                    server.accept().use { client ->
                        client.soTimeout = 5_000
                        val input = client.getInputStream().bufferedReader(Charsets.US_ASCII)
                        assertEquals("GET /__closepaw_probe HTTP/1.1", input.readLine())
                        assertEquals("Host: 127.0.0.1:${server.localPort}", input.readLine())
                        assertEquals("Connection: close", input.readLine())
                        assertEquals("", input.readLine())
                        client.getOutputStream().write(response.toByteArray())
                    }
                }
                val expected = if (response.isEmpty()) ProbeOutcome.TRANSPORT_SILENCE else ProbeOutcome.UNEXPECTED_RESPONSE
                assertEquals(expected, McpLoopbackProbe(server.localPort).run())
                peer.await()
            }
        }
    }

    @Test fun cancellationClosesAnOutstandingExchange() = runBlocking {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5_000
            val probe = McpLoopbackProbe(server.localPort)
            val exchange = async(Dispatchers.IO) { probe.run() }
            withContext(Dispatchers.IO) {
                server.accept().use { client ->
                    client.soTimeout = 2_000
                    val input = client.getInputStream().bufferedReader(Charsets.US_ASCII)
                    repeat(4) { input.readLine() }
                    withTimeout(2_000L) { exchange.cancelAndJoin() }
                    assertEquals(true, exchange.isCancelled)
                    assertEquals(-1, input.read())
                }
            }
        }
    }

    @Test fun skippedTicksAndStaleResultsCannotChangeEvidence() {
        val plan = McpSocketMonitor()
        plan.beginGeneration(1)
        assertEquals(listOf(false, false, true), List(3) { plan.probeDue() })
        assertEquals(Action.WATCH, plan.probe(1, ProbeOutcome.TRANSPORT_SILENCE, 1, 101, false))
        val first = plan.snapshot
        repeat(2) {
            assertEquals(null, plan.probe(1, ProbeOutcome.SKIPPED, 2, 102, false))
            assertEquals(first, plan.snapshot)
        }
        assertEquals(Action.WATCH, plan.probe(1, ProbeOutcome.UNEXPECTED_RESPONSE, 3, 103, false))
        assertEquals(2, plan.snapshot.consecutiveProbeFailures)
        plan.beginGeneration(2)
        val pending = plan.snapshot
        assertEquals(0, pending.consecutiveProbeFailures)
        assertEquals(null, pending.lastOutcomeAtMs)
        assertEquals(null, plan.probe(1, ProbeOutcome.SUCCESS, 4, 104, false))
        assertEquals(null, plan.probe(1, ProbeOutcome.TRANSPORT_SILENCE, 5, 105, false))
        assertEquals(pending, plan.snapshot)
        assertEquals(Action.OK, plan.probe(2, ProbeOutcome.SUCCESS, 6, 106, false))
        assertEquals(101L, plan.snapshot.failureWindowStartWallMs)
        assertEquals(103L, plan.snapshot.lastFailureWallMs)
    }

    @Test fun busyWorkersTightenCadenceWithoutChargingProbeRestarts() {
        val plan = McpSocketMonitor()
        // Four long-running workers plus queued/parsing sockets over the 150 s session window.
        val inFlight = McpHttpServer.WORKERS + McpHttpServer.QUEUE + 4
        repeat(15) { tick ->
            val at = tick * McpSocketMonitor.PERIOD_MS
            assertEquals(Action.WATCH, plan.probe(
                0, ProbeOutcome.TRANSPORT_SILENCE, at, at, McpSocketMonitor.underPressure(null, inFlight),
            ))
            assertEquals(true, plan.probeDue())
        }
        assertEquals(0, plan.snapshot.restartCount)
        listOf(Action.WATCH, Action.WATCH, Action.RESTART).forEachIndexed { index, action ->
            val at = 150_000L + index * 30_000L
            assertEquals(action, plan.probe(
                0, ProbeOutcome.TRANSPORT_SILENCE, at, at, McpSocketMonitor.underPressure(null, 0),
            ))
            assertEquals(false, plan.suspectedWorkerPressure)
        }
        assertEquals("probe", plan.snapshot.lastRestartReason)
    }

    @Test fun everyFailureMustBeLowPressureAndSuccessBreaksTheStreak() {
        val plan = McpSocketMonitor()
        fun fail(wait: Int?, flight: Int) = plan.probe(
            0, ProbeOutcome.UNEXPECTED_RESPONSE, 1, 2, McpSocketMonitor.underPressure(wait, flight),
        )
        for ((wait, flight) in listOf(8 to 0, 0 to 16)) {
            assertEquals(Action.WATCH, fail(7, 15))
            assertEquals(Action.WATCH, fail(null, 0))
            assertEquals(Action.WATCH, fail(wait, flight))
            assertEquals(true, plan.suspectedWorkerPressure)
        }
        assertEquals(Action.WATCH, fail(0, 0))
        assertEquals(Action.OK, plan.probe(0, ProbeOutcome.SUCCESS, 3, 4, false))
        assertEquals(0, plan.snapshot.consecutiveProbeFailures)
        assertEquals(Action.WATCH, fail(0, 0))
        assertEquals(Action.WATCH, fail(0, 0))
        assertEquals(Action.RESTART, fail(0, 0))
    }

    @Test fun pressureAcceptExitAndProbeShareOneRollingBudgetAcrossGenerations() {
        val plan = McpSocketMonitor()
        repeat(2) { assertEquals(Action.WATCH, plan.sample(it.toLong(), 8, 0)) }
        assertEquals(Action.RESTART, plan.sample(2, 8, 0))
        assertEquals("pressure", plan.snapshot.lastRestartReason)
        plan.beginGeneration(1)
        assertEquals(Action.RESTART, plan.acceptExit(3, 103, "accept not progressing"))
        assertEquals("accept_exit", plan.snapshot.lastRestartReason)
        plan.beginGeneration(2)
        repeat(2) { assertEquals(Action.WATCH, plan.probe(2, ProbeOutcome.TRANSPORT_SILENCE, 4, 104, false)) }
        assertEquals(Action.ESCALATE, plan.probe(2, ProbeOutcome.TRANSPORT_SILENCE, 5, 105, false))
        assertEquals(true, plan.snapshot.recovering)
        plan.beginGeneration(3)
        assertEquals(Action.OK, plan.probe(3, ProbeOutcome.SUCCESS, 6, 106, false))
        assertEquals(3, plan.snapshot.restartCount)
        assertEquals("accept not progressing", plan.snapshot.acceptExitReason)
        assertEquals(105L, plan.snapshot.lastRestartAt)
        assertEquals(false, plan.snapshot.recovering)
    }
}
