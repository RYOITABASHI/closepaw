package ai.closepaw.mcp

import ai.closepaw.app.ShellyBackgroundRun
import ai.closepaw.app.ShellyPendingResult
import ai.closepaw.app.ShellyResultCallback
import ai.closepaw.platform.virtualdisplay.LaunchComponent
import ai.closepaw.platform.virtualdisplay.LaunchTargetBinding
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class McpSessionToolsTest {
    @Test
    fun checkedLauncherCanBeDispatched() {
        val component = LaunchComponent("example.app", "example.app.Main")
        val binding = LaunchTargetBinding("example.app", { component }) { it }

        assertNull(binding.dispatchFailure(component.copy()))
    }

    @Test
    fun changedLauncherRefusesDispatch() {
        val component = LaunchComponent("example.app", "example.app.Main")
        val binding = LaunchTargetBinding("example.app", { component }) { it }

        val candidates = listOf(
            null,
            component.copy(activityName = "example.app.Other"),
            component.copy(packageName = "other.app"),
        )
        for (candidate in candidates) {
            val refusal = checkNotNull(binding.dispatchFailure(candidate))
            assertEquals("unverifiable", refusal.code)
            assertTrue(refusal.reason.contains("Launch target changed during dispatch"))
        }
        val foreignBinding = LaunchTargetBinding("other.app", { component }) { it }
        assertEquals("unverifiable", foreignBinding.dispatchFailure(component)?.code)
    }

    @Test
    fun launchChecksAndDispatchResolveOnlyOncePerLaunch() {
        var resolutions = 0
        fun newLaunch() = LaunchTargetBinding("example.app", {
            LaunchComponent("example.app", "example.app.Entry${++resolutions}")
        }) { it }

        val first = newLaunch()
        assertEquals(0, resolutions)
        val checked = first.component
        assertEquals(checked, first.target)
        assertNull(first.dispatchFailure(first.target))
        assertNull(first.dispatchFailure(first.target))
        assertEquals(1, resolutions)

        val second = newLaunch()
        assertEquals(LaunchComponent("example.app", "example.app.Entry2"), second.component)
        assertEquals(2, resolutions)
    }

    @Test
    fun unresolvedLauncherIsNotLookedUpAgain() {
        var resolutions = 0
        val binding = LaunchTargetBinding<LaunchComponent>("example.app", {
            resolutions++
            null
        }) { it }

        assertNull(binding.component)
        assertNull(binding.target)
        assertEquals(1, resolutions)
    }

    @Test
    fun retiredRunGoalRefusesBeforeAnyDispatch() {
        val audits = mutableListOf<String>()
        val registry = McpRunRegistry()
        val handler = handler(
            registry = registry,
            audits = audits,
            sessionOps = { _, _ -> error("Retired goal must not reach session dispatch") },
        )
        val headers = session(handler)
        for (arguments in listOf("{}", """{"goal":"legacy task"}""")) {
            val refusal = call(handler, headers, "run_goal", arguments)
            assertError("run_goal_retired", refusal)
            assertTrue(content(refusal).contains("start_session"))
        }
        assertEquals(0, registry.activeCount())
        assertTrue(audits.count { it.contains("tool=run_goal handle=- outcome=refused:run_goal_retired") } == 2)
        val tool = McpHandler.TOOLS.map { it.jsonObject }.single { it["name"]?.jsonPrimitive?.content == "run_goal" }
        assertTrue(tool["description"]!!.jsonPrimitive.content.contains("retired"))
    }

    @Test
    fun advertisesSessionToolsOnlyWithAnInjectedOperation() {
        val baseTools = setOf("run_goal", "get_run_result", "stop_run", "closepaw_status")
        val sessionTools = setOf("start_session", "observe", "tap", "tap_at", "swipe", "type_text", "system_button",
            "open_app", "close_app", "wait", "finish_run")
        assertEquals(baseTools, tools(handler()).keys)
        val enabled = tools(handler(sessionOps = { _, _ -> error("Unexpected dispatch") }))
        assertEquals(baseTools + sessionTools, enabled.keys)
        for (name in sessionTools) {
            val schema = enabled.getValue(name).getValue("inputSchema").jsonObject
            assertEquals(name, JsonPrimitive(false), schema["additionalProperties"])
        }
    }

    @Test
    fun openAppAcceptsEitherTargetAndValidatesExactPackage() {
        val accepted = mutableListOf<JsonObject>()
        val handler = handler(
            sessionResults = FakeExternalResults().apply { markRunning("valid") },
            sessionOps = { name, args ->
                assertEquals("open_app", name)
                accepted += args
                buildJsonObject {}
            },
        )
        val schema = tools(handler).getValue("open_app").getValue("inputSchema").jsonObject
        assertEquals(listOf(JsonPrimitive("runHandle")), schema.getValue("required").jsonArray)
        assertEquals(JsonPrimitive(false), schema["additionalProperties"])
        val targetRequirements = schema.getValue("anyOf").jsonArray.map {
            it.jsonObject.getValue("required").jsonArray.single().jsonPrimitive.content
        }
        assertEquals(listOf("appName", "packageName"), targetRequirements)
        val properties = schema.getValue("properties").jsonObject
        assertEquals(setOf("runHandle", "appName", "packageName", "refuseIfOnMainDisplay"), properties.keys)
        val vetoProperty = properties.getValue("refuseIfOnMainDisplay").jsonObject
        assertEquals(JsonPrimitive("boolean"), vetoProperty["type"])
        assertEquals(JsonPrimitive(false), vetoProperty["default"])
        val packageProperty = properties.getValue("packageName").jsonObject
        assertEquals(JsonPrimitive("string"), packageProperty["type"])
        assertEquals(JsonPrimitive(255), packageProperty["maxLength"])

        val headers = session(handler)
        val invalidPackages = listOf(JsonPrimitive(""), JsonPrimitive("  "), JsonPrimitive(7),
            JsonPrimitive("a".repeat(256)), Json.parseToJsonElement("null"), JsonObject(emptyMap()))
        for (invalid in invalidPackages) {
            val args = """{"runHandle":"valid","appName":"Notes","packageName":$invalid}"""
            assertError("invalid_params", call(handler, headers, "open_app", args))
        }
        for (args in listOf(
            """{"runHandle":"valid"}""",
            """{"runHandle":"valid","appName":" "}""",
            """{"runHandle":"valid","packageName":"com.example.notes","displayId":0}""",
        )) {
            assertError("invalid_params", call(handler, headers, "open_app", args))
        }

        for (invalid in listOf("\"true\"", "1", "null", "{}", "[]")) {
            val args = """{"runHandle":"valid","appName":"Notes","refuseIfOnMainDisplay":$invalid}"""
            assertError("invalid_params", call(handler, headers, "open_app", args))
        }

        val valid = listOf(
            """{"runHandle":"valid","appName":"Notes"}""",
            """{"runHandle":"valid","packageName":"com.example.notes"}""",
            """{"runHandle":"valid","appName":"Notes","refuseIfOnMainDisplay":true}""",
            """{"runHandle":"valid","packageName":"com.example.notes","refuseIfOnMainDisplay":true}""",
            """{"runHandle":"valid","packageName":"com.example.notes","refuseIfOnMainDisplay":false}""",
            """{"runHandle":"valid","appName":"Other","packageName":"com.example.notes"}""",
            """{"runHandle":"valid","packageName":"${"a".repeat(255)}"}""",
        )
        for (args in valid) {
            assertEquals(JsonPrimitive(false), call(handler, headers, "open_app", args)["isError"])
        }
        assertEquals(valid.map { Json.parseToJsonElement(it) }, accepted)
        assertEquals(listOf(false, false, true, true, false, false, false),
            accepted.map(McpSessionArgs::refuseIfOnMainDisplay))
    }

    @Test
    fun closeAppRequiresAnExactPackageArgumentAndUsesOnlyLiveSessionHandles() {
        val handle = "brain-running"
        val ended = "brain-ended"
        val calls = mutableListOf<String>()
        val handler = handler(
            sessionResults = FakeExternalResults().apply {
                markRunning(handle)
                complete(ended, McpRunRegistry.Status.COMPLETED, "done")
            },
            sessionOps = { name, args ->
                assertEquals("close_app", name)
                assertEquals(handle, McpSessionArgs.runHandle(args))
                calls += McpSessionArgs.packageName(args)
                buildJsonObject { put("removedCount", 2) }
            },
        )
        val schema = tools(handler).getValue("close_app").getValue("inputSchema").jsonObject
        val required = listOf("runHandle", "packageName")
        assertEquals(required.map(::JsonPrimitive), schema.getValue("required").jsonArray)
        val properties = schema.getValue("properties").jsonObject
        assertEquals(required.toSet(), properties.keys)
        for (key in required) {
            assertEquals(JsonPrimitive("string"), properties.getValue(key).jsonObject["type"])
        }

        val headers = session(handler)
        for (args in listOf(
            """{"runHandle":"$handle"}""",
            """{"runHandle":"$handle","packageName":" "}""",
            """{"runHandle":"$handle","packageName":42}""",
            """{"packageName":"com.example.app"}""",
            """{"runHandle":"$handle","packageName":"com.example.app","displayId":0}""",
        )) {
            assertError("invalid_params", call(handler, headers, "close_app", args))
        }
        for ((invalidHandle, code) in listOf("missing" to "unknown_handle", ended to "session_ended")) {
            val args = """{"runHandle":"$invalidHandle","packageName":"com.example.app"}"""
            assertError(code, call(handler, headers, "close_app", args))
        }
        val result = call(handler, headers, "close_app", """{"runHandle":"$handle","packageName":"com.example.app"}""")
        assertEquals(JsonPrimitive(2), payload(result)["removedCount"])
        assertEquals(listOf("com.example.app"), calls)
    }

    @Test
    fun gestureSchemasDescribeVdPixelsAndRequireEveryArgument() {
        val enabled = tools(handler(sessionOps = { _, _ -> error("Unexpected dispatch") }))
        val coordinates = mapOf("tap_at" to listOf("x", "y"), "swipe" to listOf("fromX", "fromY", "toX", "toY"))
        for ((name, keys) in coordinates) {
            val schema = enabled.getValue(name).getValue("inputSchema").jsonObject
            val required = listOf("runHandle") + keys + if (name == "swipe") listOf("durationMs") else emptyList()
            assertEquals(required.map(::JsonPrimitive), schema.getValue("required").jsonArray)
            val properties = schema.getValue("properties").jsonObject
            assertEquals(required.toSet(), properties.keys)
            for (key in keys) {
                val property = properties.getValue(key).jsonObject
                assertEquals(JsonPrimitive("integer"), property["type"])
                assertEquals(JsonPrimitive(0), property["minimum"])
                assertTrue(property.getValue("description").jsonPrimitive.content.contains("VD pixels"))
            }
            if (name == "swipe") {
                val duration = properties.getValue("durationMs").jsonObject
                assertEquals(JsonPrimitive(50), duration["minimum"])
                assertEquals(JsonPrimitive(2000), duration["maximum"])
            }
        }
    }

    @Test
    fun gestureArgumentsRefuseNegativeCoordinatesAndOutOfRangeDurations() {
        val accepted = mutableListOf<JsonObject>()
        val handler = handler(
            sessionResults = FakeExternalResults().apply { markRunning("valid") },
            sessionOps = { _, args ->
                accepted += args
                buildJsonObject {}
            },
        )
        val headers = session(handler)
        val swipe = """"runHandle":"valid","fromX":0,"fromY":1,"toX":2,"toY":3"""
        val invalid = listOf(
            "tap_at" to """{"runHandle":"valid","x":-1,"y":0}""",
            "tap_at" to """{"runHandle":"valid","x":0,"y":-1}""",
            "tap_at" to """{"runHandle":"valid","x":2147483648,"y":0}""",
            "tap_at" to """{"runHandle":"valid","x":0.5,"y":0}""",
            "swipe" to """{$swipe}""",
            "swipe" to """{$swipe,"durationMs":49}""",
            "swipe" to """{$swipe,"durationMs":2001}""",
            "swipe" to """{$swipe,"durationMs":50.5}""",
            "swipe" to """{$swipe,"durationMs":"50"}""",
        ) + listOf("fromX", "fromY", "toX", "toY").map { key ->
            val args = Json.parseToJsonElement("""{$swipe,"durationMs":50}""").jsonObject
            "swipe" to JsonObject(args + (key to JsonPrimitive(-1))).toString()
        }
        for ((name, arguments) in invalid) {
            assertError("invalid_params", call(handler, headers, name, arguments))
        }
        assertTrue(accepted.isEmpty())

        val valid = listOf(
            "tap_at" to """{"runHandle":"valid","x":0,"y":1}""",
            "swipe" to """{$swipe,"durationMs":50}""",
            "swipe" to """{$swipe,"durationMs":2000}""",
        )
        for ((name, arguments) in valid) {
            assertEquals(JsonPrimitive(false), call(handler, headers, name, arguments)["isError"])
        }
        assertEquals(valid.map { Json.parseToJsonElement(it.second) }, accepted)
    }

    @Test
    fun gesturesPreserveTheStandardSessionRefusals() {
        val handler = handler(
            sessionResults = FakeExternalResults().apply {
                complete("ended", McpRunRegistry.Status.COMPLETED, "done")
            },
            sessionOps = { _, _ -> throw AssertionError("Refused handles must not reach dispatch") },
        )
        val headers = session(handler)
        for ((handle, code) in listOf("ended" to "session_ended", "unknown" to "unknown_handle")) {
            val back = call(handler, headers, "system_button", """{"runHandle":"$handle","button":"back"}""")
            val tap = call(handler, headers, "tap_at", """{"runHandle":"$handle","x":1,"y":2}""")
            val swipe = call(handler, headers, "swipe",
                """{"runHandle":"$handle","fromX":1,"fromY":2,"toX":3,"toY":4,"durationMs":300}""")
            assertError(code, tap)
            assertError(code, swipe)
            assertEquals(back, tap)
            assertEquals(back, swipe)
        }
    }

    @Test
    fun startSessionForwardsArgumentsAndAuditsWithoutLoggingGoal() {
        val audits = mutableListOf<String>()
        val goal = "Private goal canary"
        val arguments = buildJsonObject {
            put("goal", goal)
            put("reqId", REQ_ID)
            put("nonce", NONCE)
        }
        val payload = buildJsonObject { put("runHandle", "new-handle") }
        val handler = handler(audits = audits, sessionOps = { name, args ->
            assertEquals("start_session", name)
            assertEquals(arguments, args)
            payload
        })
        val headers = session(handler)
        val auditCount = audits.size
        val result = call(handler, headers, "start_session", arguments.toString())
        assertEquals(JsonPrimitive(false), result["isError"])
        assertEquals(payload, Json.parseToJsonElement(content(result)))
        assertEquals(auditCount + 1, audits.size)
        assertTrue(audits.last().contains("tool=start_session"))
        assertFalse(audits.last().contains(goal))
    }

    @Test
    fun invalidArgumentsReturnToolErrorsBeforeDispatch() {
        val audits = mutableListOf<String>()
        val handler = handler(audits = audits, sessionOps = { _, _ -> throw AssertionError("Unexpected dispatch") })
        val headers = session(handler)
        val invalid = listOf(
            "start_session" to "{}",
            "start_session" to """{"goal":"${"g".repeat(4001)}"}""",
            "observe" to "[]",
            "observe" to """{"runHandle":"valid","unexpected":true}""",
            "observe" to """{"runHandle":"valid","includeImage":"false"}""",
            "tap" to """{"runHandle":"valid","elementIndex":-1}""",
            "tap" to """{"runHandle":"valid","elementIndex":"1"}""",
            "tap" to """{"runHandle":"valid","elementIndex":true}""",
            "tap" to """{"runHandle":"valid","elementIndex":1.00000000000000001}""",
            "type_text" to """{"runHandle":"valid","text":"${"x".repeat(4001)}"}""",
            "system_button" to """{"runHandle":"valid","button":"home"}""",
            "open_app" to """{"runHandle":"valid","appName":"  "}""",
            "wait" to """{"runHandle":"valid","durationMs":30001}""",
        )
        for ((name, args) in invalid) {
            val auditCount = audits.size
            assertError("invalid_params", call(handler, headers, name, args))
            assertEquals(auditCount + 1, audits.size)
        }
        assertTrue(audits.contains("mcp tool=observe handle=valid outcome=invalid_params"))
    }

    @Test
    fun invalidStartsReachTheRefusalHookAndPreserveToolErrors() {
        val refusals = mutableListOf<Pair<JsonObject, String?>>()
        val pair = """"reqId":"1700000000-00000000","nonce":"0123456789abcdef0123456789abcdef""""
        val invalid = """{"goal":"  ",$pair}"""
        val baseline = handler(sessionOps = { _, _ -> error("Unexpected dispatch") })
        val hooked = handler(
            sessionOps = { _, _ -> error("Unexpected dispatch") },
            sessionStartRefusal = { args, message -> refusals.add(args to message) },
        )
        val errors = listOf(
            invalid to "goal must be a non-blank string",
            """{"goal":"  "}""" to "goal must be a non-blank string",
            """{"goal":false,"reqId":"invalid","nonce":"invalid"}""" to "goal must be a non-blank string",
            """{"goal":"Open notes","unexpected":true,$pair}""" to "unexpected argument",
        )
        val baselineHeaders = session(baseline)
        val headers = session(hooked)
        for ((args, _) in errors) {
            val expected = call(baseline, baselineHeaders, "start_session", args)
            assertError("invalid_params", expected)
            assertEquals(expected, call(hooked, headers, "start_session", args))
        }
        assertEquals(errors.map { (args, message) -> Json.parseToJsonElement(args).jsonObject to message }, refusals)

        val throwing = handler(
            sessionOps = { _, _ -> error("Unexpected dispatch") },
            sessionStartRefusal = { _, _ -> throw AssertionError("Refusal hook failed") },
        )
        assertEquals(
            call(baseline, baselineHeaders, "start_session", invalid),
            call(throwing, session(throwing), "start_session", invalid),
        )
    }

    @Test
    fun malformedStartsLeaveNoSessionOrCallbackAndAValidRetryBinds() {
        val fixture = AdmissionFixture()
        val malformed = listOf(
            """"reqId":"bad","nonce":"$NONCE"""",
            """"reqId":"$REQ_ID","nonce":"short"""",
            """"reqId":"$REQ_ID","nonce":"${"f".repeat(129)}"""",
            """"reqId":"$REQ_ID","nonce":"${"g".repeat(32)}"""",
            """"reqId":"$REQ_ID"""",
            """"nonce":"$NONCE"""",
        )
        for (pair in malformed) {
            assertError("invalid_params", fixture.call("start_session", """{"goal":"Open notes",$pair}"""))
            assertTrue(fixture.pending.isEmpty())
            assertEquals(0, fixture.external.activeCount())
            assertEquals(0, fixture.registry.activeCount())
            assertTrue(fixture.sentCallbacks.isEmpty())
            val handle = """{"runHandle":"$ADMISSION_HANDLE"}"""
            assertError("unknown_handle", fixture.call("get_run_result", handle))
            assertError("unknown_handle", fixture.call("stop_run", handle))
        }

        val started = payload(fixture.call("start_session", """{"goal":"Open notes",$VALID_PAIR}"""))
        assertEquals(JsonPrimitive(ADMISSION_HANDLE), started["runHandle"])
        assertEquals(
            ShellyBackgroundRun.ResultCorrelation(REQ_ID, NONCE),
            fixture.pending.getValue(ADMISSION_HANDLE).correlation,
        )
        assertTrue(fixture.sentCallbacks.isEmpty())
    }

    @Test
    fun absentPairStartsAnUnboundSession() {
        val fixture = AdmissionFixture()
        val started = payload(fixture.call("start_session", """{"goal":"Open notes"}"""))
        assertEquals(JsonPrimitive(ADMISSION_HANDLE), started["runHandle"])
        val pending = fixture.pending.getValue(ADMISSION_HANDLE)
        assertEquals(null, pending.correlation)
        val stopped = payload(fixture.call("stop_run", """{"runHandle":"$ADMISSION_HANDLE"}"""))
        assertEquals(JsonPrimitive(true), stopped["stopRequested"])
        assertTrue(pending.isClaimed)
        assertTrue(fixture.pending.isEmpty())
        assertTrue(fixture.sentCallbacks.isEmpty())
    }

    @Test
    fun validPairWithBlankGoalStillSendsARefusalCallback() {
        val fixture = AdmissionFixture()
        assertError("invalid_params", fixture.call("start_session", """{"goal":"  ",$VALID_PAIR}"""))
        assertTrue(fixture.pending.isEmpty())
        val callback = fixture.sentCallbacks.single()
        assertEquals(REQ_ID, callback.reqId)
        assertEquals(NONCE, callback.nonce)
        assertEquals(ShellyResultCallback.STATUS_FAILED, callback.status)
        assertEquals("goal must be a non-blank string", callback.summary)
    }

    @Test
    fun observesOnlyLiveExternalHandles() {
        val completed = "brain-completed"
        val running = "brain-running"
        val external = FakeExternalResults().apply {
            complete(completed, McpRunRegistry.Status.COMPLETED, "done")
            markRunning(running)
        }
        val payload = buildJsonObject { put("observed", true) }
        val handler = handler(sessionResults = external, sessionOps = { name, args ->
            assertEquals("observe", name)
            assertEquals(JsonPrimitive(running), args["runHandle"])
            payload
        })
        val headers = session(handler)
        assertError("unknown_handle", call(handler, headers, "observe", """{"runHandle":"unknown"}"""))
        val ended = call(handler, headers, "observe", """{"runHandle":"$completed"}""")
        assertError("session_ended", ended)
        assertTrue(content(ended).contains("session already completed"))
        val live = call(handler, headers, "observe", """{"runHandle":"$running"}""")
        assertEquals(JsonPrimitive(false), live["isError"])
        assertEquals(payload, Json.parseToJsonElement(content(live)))
    }

    @Test
    fun sessionToolsRejectRunGoalHandles() {
        val registry = McpRunRegistry()
        val completed = registry.issue()
        assertTrue(registry.complete(completed, McpRunRegistry.Status.COMPLETED, "done"))
        val running = registry.issue()
        assertTrue(registry.markRunning(running))
        val handler = handler(
            registry = registry,
            sessionResults = FakeExternalResults(),
            sessionOps = { _, _ -> error("unexpected dispatch") },
        )
        val headers = session(handler)

        for (handle in listOf(completed, running)) {
            assertError("unknown_handle", call(handler, headers, "observe", """{"runHandle":"$handle"}"""))
        }
    }

    @Test
    fun surfacesTypedAndGenericOperationErrors() {
        val handler = handler(sessionOps = { _, args ->
            if (args["goal"] == JsonPrimitive("typed")) {
                throw McpTypedOpError("session_not_found", "No driver session")
            }
            throw IllegalStateException("private exception details")
        })
        val headers = session(handler)
        assertError("session_not_found", call(handler, headers, "start_session", """{"goal":"typed"}"""))
        val generic = call(handler, headers, "start_session", """{"goal":"generic"}""")
        assertError("operation_failed", generic)
        assertEquals("Error: [operation_failed] start_session failed (IllegalStateException)", content(generic))
    }

    @Test
    fun tapPreservesTypedFailureCodeAndErrorText() {
        val handler = handler(
            sessionOps = { _, _ -> throw McpTypedOpError("virtual_display_lost", "Display lost") },
            sessionResults = FakeExternalResults().apply { markRunning("live") },
        )
        val result = call(handler, session(handler), "tap", """{"runHandle":"live","elementIndex":0}""")

        assertError("virtual_display_lost", result)
        assertEquals(JsonPrimitive("virtual_display_lost"), result["failureCode"])
        assertEquals("Error: [virtual_display_lost] Display lost", content(result))
    }

    @Test
    fun stageCAccessorsPreserveTextAndApplyDefaultsAndNormalization() {
        fun validated(name: String, input: String): JsonObject {
            val args = Json.parseToJsonElement(input).jsonObject
            assertEquals(name, null, McpSessionArgs.validate(name, args))
            return args
        }

        val tap = validated("tap", """{"runHandle":"run-1","elementIndex":1.0}""")
        assertEquals("run-1", McpSessionArgs.runHandle(tap))
        assertEquals(1, McpSessionArgs.elementIndex(tap))
        val type = validated("type_text", """{"runHandle":"run-1","text":""}""")
        assertEquals("", McpSessionArgs.text(type))
        assertFalse(McpSessionArgs.clearFirst(type))
        val button = validated("system_button", """{"runHandle":"run-1","button":" BACK "}""")
        assertEquals("back", McpSessionArgs.button(button))
        val wait = validated("wait", """{"runHandle":"run-1","durationMs":3e4}""")
        assertEquals(30_000L, McpSessionArgs.durationMs(wait))
        assertEquals(1_000L, McpSessionArgs.durationMs(validated("wait", """{"runHandle":"run-1"}""")))
        assertFalse(McpSessionArgs.includeImage(validated("observe", """{"runHandle":"run-1"}""")))
    }

    @Test
    fun startSessionStalenessArgumentResolvesDefaultsAndClamps() {
        fun startArgs(input: String): JsonObject = Json.parseToJsonElement(input).jsonObject

        val absent = startArgs("""{"goal":"Open notes"}""")
        assertEquals(null, McpSessionArgs.validate("start_session", absent))
        assertEquals(900_000L, McpSessionArgs.stalenessMs(absent))

        val inRange = startArgs("""{"goal":"Open notes","stalenessMs":300000}""")
        assertEquals(null, McpSessionArgs.validate("start_session", inRange))
        assertEquals(300_000L, McpSessionArgs.stalenessMs(inRange))

        val decimalForm = startArgs("""{"goal":"Open notes","stalenessMs":1.2e6}""")
        assertEquals(null, McpSessionArgs.validate("start_session", decimalForm))
        assertEquals(1_200_000L, McpSessionArgs.stalenessMs(decimalForm))

        val belowMin = startArgs("""{"goal":"Open notes","stalenessMs":0}""")
        assertEquals(null, McpSessionArgs.validate("start_session", belowMin))
        assertEquals(60_000L, McpSessionArgs.stalenessMs(belowMin))

        val aboveMax = startArgs("""{"goal":"Open notes","stalenessMs":3600000}""")
        assertEquals(null, McpSessionArgs.validate("start_session", aboveMax))
        assertEquals(1_800_000L, McpSessionArgs.stalenessMs(aboveMax))
    }

    @Test
    fun startSessionStalenessArgumentRejectsNonIntegers() {
        for (invalid in listOf("\"900000\"", "1.5", "true", "null", "-1", "{}", "[]")) {
            val args = Json.parseToJsonElement("""{"goal":"Open notes","stalenessMs":$invalid}""").jsonObject
            assertEquals(
                "stalenessMs must be an integer",
                McpSessionArgs.validate("start_session", args),
            )
        }
    }

    @Test
    fun finishRunValidatesOutcomeAndDefaultsToDone() {
        val running = "brain-running"
        val external = FakeExternalResults().apply { markRunning(running) }
        var dispatched = 0
        val handler = handler(sessionResults = external, sessionOps = { name, args ->
            dispatched++
            assertEquals("finish_run", name)
            buildJsonObject { put("outcome", McpSessionArgs.outcome(args)) }
        })
        val headers = session(handler)
        val missingSummary = buildJsonObject { put("runHandle", running) }
        assertTrue(McpSessionArgs.validate("finish_run", missingSummary) != null)
        assertError("invalid_params", call(handler, headers, "finish_run", missingSummary.toString()))

        val baseArgs = buildJsonObject {
            put("runHandle", running)
            put("summary", "Test summary")
        }

        for (outcome in listOf(null, "done", "failed")) {
            val args = buildJsonObject {
                baseArgs.forEach { (key, value) -> put(key, value) }
                if (outcome != null) put("outcome", outcome)
            }
            assertEquals(null, McpSessionArgs.validate("finish_run", args))
            assertEquals(outcome ?: "done", McpSessionArgs.outcome(args))
            val result = call(handler, headers, "finish_run", args.toString())
            assertEquals(JsonPrimitive(false), result["isError"])
            assertEquals(JsonPrimitive(outcome ?: "done"), Json.parseToJsonElement(content(result)).jsonObject["outcome"])
        }

        for (invalid in listOf("\"DONE\"", "\"other\"", "null", "true", "1", "{}", "[]")) {
            val args = JsonObject(baseArgs + ("outcome" to Json.parseToJsonElement(invalid)))
            val error = assertThrows(McpTypedOpError::class.java) {
                McpSessionArgs.validate("finish_run", args)
            }
            assertEquals("invalid_params", error.code)
            assertError("invalid_params", call(handler, headers, "finish_run", args.toString()))
        }
        assertEquals(3, dispatched)
    }

    @Test
    fun finishRunRoutesCompletedExternalHandlesToTheSessionOperation() {
        val handle = "brain-completed"
        val external = FakeExternalResults().apply {
            complete(handle, McpRunRegistry.Status.CANCELLED, "Stopped")
        }
        val committed = buildJsonObject {
            put("runHandle", handle)
            put("status", "cancelled")
            put("verified", false)
        }
        val handler = handler(sessionResults = external, sessionOps = { name, args ->
            assertEquals("finish_run", name)
            assertEquals(JsonPrimitive(handle), args["runHandle"])
            committed
        })

        val result = call(
            handler, session(handler), "finish_run", """{"runHandle":"$handle","summary":"Retry"}""",
        )
        assertEquals(JsonPrimitive(false), result["isError"])
        assertEquals(committed, Json.parseToJsonElement(content(result)))
    }

    @Test
    fun getRunResultServesExternalHandles() {
        val registry = McpRunRegistry()
        val goalHandle = registry.issue()
        assertTrue(registry.complete(goalHandle, McpRunRegistry.Status.COMPLETED, "Goal summary"))
        val externalHandle = "brain-running"
        val external = FakeExternalResults().apply { markRunning(externalHandle) }
        val handler = handler(registry = registry, sessionResults = external)
        val headers = session(handler)

        fun getResult(handle: String) =
            call(handler, headers, "get_run_result", """{"runHandle":"$handle"}""")

        assertEquals(JsonPrimitive("running"), payload(getResult(externalHandle))["status"])
        external.complete(externalHandle, McpRunRegistry.Status.COMPLETED, "Brain summary")
        val completed = payload(getResult(externalHandle))
        assertEquals(JsonPrimitive("completed"), completed["status"])
        assertEquals(JsonPrimitive("Brain summary"), completed["summary"])
        assertError("unknown_handle", getResult("unknown"))
        assertEquals(JsonPrimitive("Goal summary"), payload(getResult(goalHandle))["summary"])
    }

    @Test
    fun stopRunConsultsExternalResults() {
        val handle = "brain-running"
        val external = FakeExternalResults().apply { markRunning(handle) }
        val audits = mutableListOf<String>()
        val stopped = mutableListOf<String>()
        val handler = handler(audits = audits, sessionResults = external, stopRun = {
            stopped.add(it)
            external.complete(it, McpRunRegistry.Status.CANCELLED, "Stopped")
            true
        })
        val headers = session(handler)
        val args = """{"runHandle":"$handle"}"""

        val requested = payload(call(handler, headers, "stop_run", args))
        assertEquals(JsonPrimitive(true), requested["stopRequested"])
        assertEquals(JsonPrimitive("cancelled"), requested["status"])
        assertEquals("mcp tool=stop_run handle=$handle outcome=stop_requested", audits.last())

        val ended = payload(call(handler, headers, "stop_run", args))
        assertEquals(JsonPrimitive(false), ended["stopRequested"])
        assertEquals(JsonPrimitive("cancelled"), ended["status"])
        assertEquals("mcp tool=stop_run handle=$handle outcome=already_cancelled", audits.last())
        assertEquals(listOf(handle), stopped)
    }

    @Test
    fun legacyRunHandleAuditsUsePrintableAscii() {
        val audits = mutableListOf<String>()
        val handler = handler(audits = audits)
        val headers = session(handler)
        val args = buildJsonObject { put("runHandle", "unknown\nλhandle") }

        for (name in listOf("get_run_result", "stop_run")) {
            assertError("unknown_handle", call(handler, headers, name, args.toString()))
            assertEquals("mcp tool=$name handle=unknownhandle outcome=unknown_handle", audits.last())
        }
    }

    @Test
    fun finishRunSchemaAdvertisesOptionalOutcomeEnum() {
        val enabled = tools(handler(sessionOps = { _, _ -> error("Unexpected dispatch") }))
        val schema = enabled.getValue("finish_run").getValue("inputSchema").jsonObject
        val outcome = schema.getValue("properties").jsonObject.getValue("outcome").jsonObject

        assertEquals(JsonPrimitive("string"), outcome["type"])
        assertEquals(listOf(JsonPrimitive("done"), JsonPrimitive("failed")), outcome.getValue("enum").jsonArray)
        assertEquals(listOf(JsonPrimitive("runHandle"), JsonPrimitive("summary")), schema.getValue("required").jsonArray)
        assertEquals(JsonPrimitive(false), schema["additionalProperties"])
    }

    private fun tools(handler: McpHandler): Map<String, JsonObject> =
        result(handler.handle(request("tools/list", session(handler)))).getValue("tools").jsonArray
            .map { it.jsonObject }.associateBy { it.getValue("name").jsonPrimitive.content }

    private fun call(handler: McpHandler, headers: Map<String, String>, name: String, args: String) =
        result(handler.handle(request("tools/call", headers, ""","params":{"name":"$name","arguments":$args}""")))

    private fun assertError(code: String, result: JsonObject) {
        assertEquals(JsonPrimitive(true), result["isError"])
        assertTrue(content(result), content(result).startsWith("Error: [$code] "))
    }

    private fun payload(result: JsonObject): JsonObject {
        assertEquals(JsonPrimitive(false), result["isError"])
        return Json.parseToJsonElement(content(result)).jsonObject
    }

    private fun content(result: JsonObject): String {
        val item = result.getValue("content").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive("text"), item["type"])
        return item.getValue("text").jsonPrimitive.content
    }

    private fun handler(
        registry: McpRunRegistry = McpRunRegistry(),
        audits: MutableList<String> = mutableListOf(),
        sessionOps: ((String, JsonObject) -> JsonObject)? = null,
        sessionResults: McpExternalResults? = null,
        stopRun: (String) -> Boolean = { error("Unexpected stop") },
        sessionStartRefusal: ((JsonObject, String?) -> Unit)? = null,
    ) = McpHandler(
        expectedToken = { TOKEN },
        registry = registry,
        backend = object : McpBackend {
            override fun stopRun(runHandle: String) = stopRun.invoke(runHandle)
            override fun status() = error("Unexpected status")
        },
        audit = { audits.add(it) },
        serverVersion = "test",
        sessionOps = sessionOps,
        sessionResults = sessionResults,
        sessionStartRefusal = sessionStartRefusal,
    )

    private fun session(handler: McpHandler): Map<String, String> {
        val headers = mapOf("authorization" to "Bearer $TOKEN")
        val init = handler.handle(request("initialize", headers))
        return headers + ("mcp-session-id" to init.headers.getValue(McpHandler.SESSION_HEADER))
    }

    private fun request(method: String, headers: Map<String, String>, params: String = "") =
        McpHttpRequest("POST", "/mcp", headers, """{"jsonrpc":"2.0","id":1,"method":"$method"$params}""")

    private fun result(response: McpHttpResponse) =
        Json.parseToJsonElement(requireNotNull(response.body)).jsonObject.getValue("result").jsonObject

    // The standalone JVM rig injects session operations and records payloads at the send boundary.
    private inner class AdmissionFixture {
        val registry = McpRunRegistry()
        val external = FakeExternalResults()
        val pending = mutableMapOf<String, ShellyPendingResult>()
        val sentCallbacks = mutableListOf<ShellyResultCallback.Payload>()
        private val admissionHandler = handler(
            registry = registry,
            sessionResults = external,
            sessionOps = { name, args ->
                assertEquals("start_session", name)
                pending[ADMISSION_HANDLE] = ShellyPendingResult(correlation(args))
                external.markRunning(ADMISSION_HANDLE)
                buildJsonObject { put("runHandle", ADMISSION_HANDLE) }
            },
            stopRun = { handle ->
                val result = pending.remove(handle) ?: error("Unexpected stop")
                result.claimCancelled(0L)?.let(sentCallbacks::add)
                external.complete(handle, McpRunRegistry.Status.CANCELLED, "Stopped")
                true
            },
            sessionStartRefusal = { args, message ->
                correlation(args)?.let { correlation ->
                    ShellyPendingResult(correlation).claimFailed(message, 0L)?.let(sentCallbacks::add)
                }
            },
        )
        private val headers = session(admissionHandler)

        fun call(name: String, args: String) = call(admissionHandler, headers, name, args)

        private fun correlation(args: JsonObject) =
            ShellyBackgroundRun.parseResultCorrelation(McpSessionArgs.reqId(args), McpSessionArgs.nonce(args))
    }

    private class FakeExternalResults : McpExternalResults {
        private val snapshots = mutableMapOf<String, McpRunRegistry.Snapshot>()

        fun complete(handle: String, status: McpRunRegistry.Status, summary: String) {
            snapshots[handle] = McpRunRegistry.Snapshot(handle, status, summary)
        }

        fun markRunning(handle: String) {
            snapshots[handle] = McpRunRegistry.Snapshot(handle, McpRunRegistry.Status.RUNNING, "")
        }

        override fun snapshot(runHandle: String) = snapshots[runHandle]

        override fun await(runHandle: String, waitMs: Long) = snapshot(runHandle)

        override fun activeCount() = snapshots.values.count { !it.status.terminal }
    }

    private companion object {
        const val ADMISSION_HANDLE = "brain-admission"
        const val REQ_ID = "1700000000-0123abcd"
        const val NONCE = "0123456789abcdef0123456789abcdef"
        const val VALID_PAIR = """"reqId":"$REQ_ID","nonce":"$NONCE""""
        val TOKEN = "a".repeat(64)
    }
}
