package com.wangzan101.mika.sync

import com.wangzan101.mika.core.agent.Conversation
import com.wangzan101.mika.core.agent.Turn
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import org.junit.Assert.assertEquals
import org.junit.Test

class SharedTurnProjectionTest {
    @Test fun workerProjectionKeepsDeviceProvenance() {
        val turns = Json.parseToJsonElement(
            """[{"id":"turn-1","input":"inspect the build","status":"done","result":"fixed","originDeviceId":"phone","executorDeviceId":"mac","createdAt":"2026-12-07T10:00:00Z"}]"""
        ) as JsonArray

        val turn = SharedTurnProjection.fromWorker(turns).single()

        assertEquals("succeeded", turn.status)
        assertEquals("phone", turn.originDeviceId)
        assertEquals("mac", turn.executorDeviceId)
        assertEquals("turn-1", turn.remoteTaskId)
    }

    @Test fun cloudProjectionCannotEraseLocalTaskCognition() {
        val local = Turn(
            "inspect the build", "local verified answer", "succeeded", runId = "run-1",
            steers = listOf("also check tests"), groups = listOf("phone", "web"), remoteTaskId = "turn-1",
        )
        val remote = Turn(
            "inspect the build", "cloud summary", "succeeded", remoteTaskId = "turn-1", atMs = 42,
            originDeviceId = "phone", executorDeviceId = "mac",
        )

        val merged = Conversation.mergeRemote(local, remote)

        assertEquals("run-1", merged.runId)
        assertEquals(listOf("also check tests"), merged.steers)
        assertEquals(listOf("phone", "web"), merged.groups)
        assertEquals("local verified answer", merged.outcome)
        assertEquals("mac", merged.executorDeviceId)
        assertEquals(42L, merged.atMs)
    }

    @Test fun terminalCloudStateReplacesOnlyARunningTaskState() {
        val local = Turn("build it", "still running", "running", runId = "run-1", groups = listOf("sandbox"), remoteTaskId = "turn-1")
        val remote = Turn("build it", "finished", "succeeded", remoteTaskId = "turn-1", originDeviceId = "phone", executorDeviceId = "mac")

        val merged = Conversation.mergeRemote(local, remote)

        assertEquals("succeeded", merged.status)
        assertEquals("finished", merged.outcome)
        assertEquals("run-1", merged.runId)
        assertEquals(listOf("sandbox"), merged.groups)
    }
}
