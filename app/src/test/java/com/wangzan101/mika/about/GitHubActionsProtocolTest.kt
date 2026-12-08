package com.wangzan101.mika.about

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GitHubActionsProtocolTest {
    @Test fun dispatchCarriesUniqueRequestId() {
        val body = GitHubActionsProtocol.dispatchBody(
            GitHubBuildRequest("perf", runTests = true, requestId = "phone-12345678"),
        )
        assertTrue(body.contains("\"request_id\":\"phone-12345678\""))
        assertTrue(body.contains("\"run_tests\":\"true\""))
    }

    @Test fun runDiscoveryMatchesOnlyItsRequest() {
        val body = """{
          "workflow_runs": [
            {"id": 1, "path": ".github/workflows/trine-peer-build.yml", "status": "queued",
             "head_sha": "abc1234", "display_title": "Trine Android other-12345678",
             "created_at": "2026-12-06T08:00:00Z"},
            {"id": 2, "path": ".github/workflows/trine-peer-build.yml", "status": "queued",
             "head_sha": "abc1234", "display_title": "Trine Android phone-12345678",
             "created_at": "2026-12-06T08:00:01Z"}
          ]
        }"""
        val run = GitHubActionsProtocol.findDispatchedRun(
            body,
            dispatchedAtMillis = 1_765_008_000_000,
            expectedHeadSha = "abc1234",
            expectedRequestId = "phone-12345678",
        )
        assertEquals(2L, run?.id)
        assertNull(GitHubActionsProtocol.findDispatchedRun(
            body,
            dispatchedAtMillis = 1_765_008_000_000,
            expectedHeadSha = "abc1234",
            expectedRequestId = "missing-12345678",
        ))
    }
}
