package io.github.mangi.eta.agent.virtualdisplay

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CanvasDisplayProbeTest {

    private val physical =
        "Display 4630946903293830803 (HWC display 0): port=147 pnpId=QCM " +
            "screenPartStatus=UNSUPPORTED displayName=\"\""

    @Test
    fun physicalOnlyDumpHasNoVirtualToken() {
        assertNull(CanvasDisplayProbe.parseDisplayToken(physical))
    }

    @Test
    fun namedVirtualDisplayLineWins() {
        val dump = listOf(
            physical,
            "Display 11529215049128019232 (virtual display 6): EtaAgentVirtualDisplay",
        ).joinToString("\n")
        assertEquals("11529215049128019232", CanvasDisplayProbe.parseDisplayToken(dump))
    }

    @Test
    fun displayNameInBracketsIsAlsoMatched() {
        val dump = listOf(
            physical,
            "Display 11529215049128019232 (EtaAgentVirtualDisplay): 1272x2772",
        ).joinToString("\n")
        assertEquals("11529215049128019232", CanvasDisplayProbe.parseDisplayToken(dump))
    }

    @Test
    fun genericVirtualLineIsUsedWhenUnnamed() {
        val dump = listOf(
            physical,
            "Display 11529215049128019232 (virtual display 6)",
        ).joinToString("\n")
        assertEquals("11529215049128019232", CanvasDisplayProbe.parseDisplayToken(dump))
    }

    @Test
    fun ambiguousVirtualLinesReturnNull() {
        val dump = listOf(
            physical,
            "Display 11529215049128019232 (virtual display 6)",
            "Display 11529215057769308160 (virtual display 7)",
        ).joinToString("\n")
        assertNull(CanvasDisplayProbe.parseDisplayToken(dump))
    }

    @Test
    fun hexTokenIsNormalizedToDecimal() {
        val dump = listOf(
            physical,
            "Display 0xa0000000b65d0520 (EtaAgentVirtualDisplay)",
        ).joinToString("\n")
        assertEquals("11529215049128019232", CanvasDisplayProbe.parseDisplayToken(dump))
    }

    @Test
    fun stateJsonRoundTripKeepsSchemaV2Fields() {
        val state = CanvasControlState(
            state = CanvasControlCoordinator.STATE_READY,
            generation = 7,
            requestId = "punch-0800",
            packageName = "com.alibaba.android.rimet",
            displayId = 6,
            displayToken = "11529215049128019232",
            displayState = "DOZE",
            appAlive = true,
            warning = CanvasControlCoordinator.WARNING_DISPLAY_DOZING,
            elapsedMs = 1_842L,
            lastSeenRequestId = "punch-0800",
            lastSeenAction = CanvasControlCoordinator.ACTION_NAME_LAUNCH,
            lastSeenAt = 1_764_661_234_567L,
            updatedAt = 1_764_661_234_568L,
        )
        val restored = CanvasControlState.fromJson(JSONObject(state.toJson().toString()))
        assertEquals(CanvasControlCoordinator.SCHEMA_VERSION, restored.schemaVersion)
        assertEquals(state.state, restored.state)
        assertEquals(state.generation, restored.generation)
        assertEquals(state.requestId, restored.requestId)
        assertEquals(state.packageName, restored.packageName)
        assertEquals(state.displayId, restored.displayId)
        assertEquals(state.displayToken, restored.displayToken)
        assertEquals(state.displayState, restored.displayState)
        assertEquals(state.appAlive, restored.appAlive)
        assertEquals(state.warning, restored.warning)
        assertEquals(state.elapsedMs, restored.elapsedMs)
        assertEquals(state.lastSeenRequestId, restored.lastSeenRequestId)
        assertEquals(state.lastSeenAction, restored.lastSeenAction)
        assertEquals(state.lastSeenAt, restored.lastSeenAt)
        assertEquals(state.updatedAt, restored.updatedAt)
    }

    @Test
    fun idleStateSerializesNullsWithoutDroppingKeys() {
        val json = JSONObject(CanvasControlState(state = CanvasControlCoordinator.STATE_IDLE).toJson().toString())
        assertTrue(json.has("display_token"))
        assertTrue(json.isNull("display_token"))
        assertTrue(json.isNull("package"))
        assertTrue(json.isNull("app_alive"))
        assertNull(CanvasControlState.fromJson(json).displayToken)
    }
}
