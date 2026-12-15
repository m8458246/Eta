package io.github.mangi.eta.agent.virtualdisplay

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CanvasDisplayProbeTest {

    private val physical =
        "Display 4630946903293830803 (HWC display 0): port=147 pnpId=QCM " +
            "screenPartStatus=UNSUPPORTED displayName=\"\""

    private val dd = "Display 11529215049128019232 (Virtual display): displayName=\"EtaAgentVirtualDisplay[dd]\""
    private val wx = "Display 11529215057769308160 (Virtual display): displayName=\"EtaAgentVirtualDisplay[wx]\""

    @Test
    fun physicalOnlyDumpHasNoVirtualToken() {
        assertNull(CanvasDisplayProbe.parseDisplayToken(physical))
    }

    @Test
    fun sessionDisplayNameSelectsItsOwnToken() {
        val dump = listOf(physical, dd, wx).joinToString("\n")
        assertEquals("11529215049128019232", CanvasDisplayProbe.parseDisplayToken(dump, "EtaAgentVirtualDisplay[dd]"))
        assertEquals("11529215057769308160", CanvasDisplayProbe.parseDisplayToken(dump, "EtaAgentVirtualDisplay[wx]"))
    }

    @Test
    fun bracketNamesDoNotCollideAsPrefixes() {
        val short = "Display 11529215049128019232 (Virtual display): displayName=\"EtaAgentVirtualDisplay[d]\""
        val long = "Display 11529215057769308160 (Virtual display): displayName=\"EtaAgentVirtualDisplay[dd]\""
        val dump = listOf(physical, short, long).joinToString("\n")
        assertEquals("11529215049128019232", CanvasDisplayProbe.parseDisplayToken(dump, "EtaAgentVirtualDisplay[d]"))
        assertEquals("11529215057769308160", CanvasDisplayProbe.parseDisplayToken(dump, "EtaAgentVirtualDisplay[dd]"))
    }

    @Test
    fun uniqueVirtualLineIsUsedWhenNameIsNotGiven() {
        val dump = listOf(physical, dd).joinToString("\n")
        assertEquals("11529215049128019232", CanvasDisplayProbe.parseDisplayToken(dump, "EtaAgentVirtualDisplay[none]"))
    }

    @Test
    fun ambiguousVirtualLinesReturnNull() {
        val dump = listOf(physical, dd, wx).joinToString("\n")
        assertNull(CanvasDisplayProbe.parseDisplayToken(dump, "EtaAgentVirtualDisplay[none]"))
    }

    @Test
    fun hexTokenIsNormalizedToDecimal() {
        val dump = listOf(
            physical,
            "Display 0xa0000000b65d0520 (Virtual display): displayName=\"EtaAgentVirtualDisplay[dd]\"",
        ).joinToString("\n")
        assertEquals("11529215049128019232", CanvasDisplayProbe.parseDisplayToken(dump, "EtaAgentVirtualDisplay[dd]"))
    }

    @Test
    fun sessionNameValidationMatchesDocumentedPattern() {
        listOf("default", "dd", "wx", "aj_1", "a-b", "1234567890123456").forEach {
            assertTrue(it, CanvasControlCoordinator.isSessionValid(it))
        }
        listOf("", "DD", "a b", "会话", "12345678901234567").forEach {
            assertFalse(it, CanvasControlCoordinator.isSessionValid(it))
        }
    }

    @Test
    fun stateJsonRoundTripKeepsFields() {
        val state = CanvasControlState(
            state = CanvasControlCoordinator.STATE_READY,
            session = "dd",
            generation = 7,
            requestId = "punch-0800",
            packageName = "com.alibaba.android.rimet",
            displayId = 6,
            displayToken = "11529215049128019232",
            displayState = "DOZE",
            appAlive = true,
            warning = CanvasControlCoordinator.WARNING_DISPLAY_DOZING,
            elapsedMs = 1_842L,
            updatedAt = 1_764_661_234_568L,
        )
        val restored = CanvasControlState.fromJson(JSONObject(state.toJson().toString()))
        assertEquals(state, restored)
    }

    @Test
    fun multiSessionFileRoundTripKeepsSessionsAndDefaultMirror() {
        val file = CanvasControlFile(
            lastSeenRequestId = "punch-0800",
            lastSeenAction = CanvasControlCoordinator.ACTION_NAME_LAUNCH,
            lastSeenAt = 1_764_661_234_567L,
            updatedAt = 1_764_661_234_568L,
            sessions = linkedMapOf(
                "default" to CanvasControlState(state = CanvasControlCoordinator.STATE_READY, session = "default", displayId = 6, packageName = "com.a"),
                "wx" to CanvasControlState(state = CanvasControlCoordinator.STATE_READY, session = "wx", displayId = 7, packageName = "com.b"),
            ),
        )
        val json = JSONObject(file.toJson().toString())
        assertEquals(CanvasControlCoordinator.SCHEMA_VERSION, json.getInt("schema_version"))
        assertEquals(2, json.getInt("count"))
        assertEquals(2, json.getJSONObject("sessions").length())
        // 顶层镜像 = default 会话
        assertEquals("READY", json.getString("state"))
        assertEquals(6, json.getInt("display_id"))
        assertEquals("punch-0800", json.getString("last_seen_request_id"))

        val restored = CanvasControlFile.fromJson(json)
        assertEquals(2, restored.sessions.size)
        assertEquals(6, restored.sessions.getValue("default").displayId)
        assertEquals(7, restored.sessions.getValue("wx").displayId)
        assertEquals("punch-0800", restored.lastSeenRequestId)
    }

    @Test
    fun legacyV2FileIsMigratedIntoDefaultSession() {
        val legacy = JSONObject(
            """
            {"schema_version":2,"state":"READY","generation":4,"request_id":"old","package":"com.a",
             "display_id":5,"display_token":"11529215049128019232","display_state":"ON","app_alive":true,
             "warning":null,"elapsed_ms":1200,"last_seen_request_id":"old","last_seen_action":"CANVAS_LAUNCH",
             "last_seen_at":1764661234567,"updated_at":1764661234567,"error_code":null,"error_message":null}
            """.trimIndent(),
        )
        val file = CanvasControlFile.fromJson(legacy)
        assertEquals(1, file.sessions.size)
        val migrated = file.sessions.getValue(CanvasControlCoordinator.DEFAULT_SESSION)
        assertEquals("READY", migrated.state)
        assertEquals(5, migrated.displayId)
        assertEquals("11529215049128019232", migrated.displayToken)
        assertEquals(4, migrated.generation)
        assertEquals("old", file.lastSeenRequestId)
        // 迁移后写出的仍然是 v3
        assertEquals(CanvasControlCoordinator.SCHEMA_VERSION, JSONObject(file.toJson().toString()).getInt("schema_version"))
    }

    @Test
    fun staleIdleSessionsArePrunedWhileActiveAndRecentSurvive() {
        val now = 1_800_000_000_000L
        val stale = now - CanvasControlFile.STALE_SESSION_MS - 1_000L
        val file = CanvasControlFile(
            updatedAt = now,
            sessions = linkedMapOf(
                "old" to CanvasControlState(state = CanvasControlCoordinator.STATE_IDLE, session = "old", updatedAt = stale),
                "gone" to CanvasControlState(state = CanvasControlCoordinator.STATE_FAILED, session = "gone", updatedAt = stale),
                "fresh" to CanvasControlState(state = CanvasControlCoordinator.STATE_IDLE, session = "fresh", updatedAt = now - 1_000L),
                "live" to CanvasControlState(state = CanvasControlCoordinator.STATE_READY, session = "live", updatedAt = stale),
            ),
        )
        val pruned = file.pruned(activeSessions = setOf("live"), now = now)
        assertEquals(setOf("fresh", "live"), pruned.sessions.keys)
        // 没有可裁剪项时原样返回同一个对象，不做无谓拷贝
        assertSame(file, file.pruned(activeSessions = setOf("live"), now = stale))
    }

    @Test
    fun retainedSessionEntriesAreCappedButHostedOnesAreKept() {
        val now = 1_800_000_000_000L
        val sessions = linkedMapOf<String, CanvasControlState>()
        repeat(CanvasControlFile.MAX_RETAINED_SESSIONS + 5) { index ->
            sessions["s$index"] = CanvasControlState(
                state = CanvasControlCoordinator.STATE_IDLE,
                session = "s$index",
                updatedAt = now - index * 1_000L,
            )
        }
        val hosted = "s${CanvasControlFile.MAX_RETAINED_SESSIONS + 4}"
        val pruned = CanvasControlFile(updatedAt = now, sessions = sessions).pruned(setOf(hosted), now)
        assertEquals(CanvasControlFile.MAX_RETAINED_SESSIONS, pruned.sessions.size)
        assertTrue(pruned.sessions.containsKey(hosted))
        assertTrue(pruned.sessions.containsKey("s0"))
    }
}
