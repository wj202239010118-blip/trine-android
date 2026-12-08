package com.wangzan101.mika.sync

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudDeviceProjectionTest {
    @Test fun accountDeviceLibraryKeepsAuthorizationAndPresence() {
        val rows = Json.parseToJsonElement(
            """[{"id":"phone","accountId":"account-1","name":"Trine Phone","kind":"trine-android","capabilities":["android","screen"],"allowControl":true,"online":true,"lastSeenAt":"2026-12-07T10:00:00Z"},{"id":"mac","accountId":"account-1","name":"Trine Mac","kind":"codex-local","capabilities":["shell"],"allowControl":false,"online":true}]"""
        ) as JsonArray

        val devices = parseCloudDevices(rows)

        assertEquals(listOf("phone", "mac"), devices.map { it.id })
        assertTrue(devices.first().allowControl)
        assertTrue(devices.first().online)
        assertEquals(listOf("android", "screen"), devices.first().capabilities)
        assertFalse(devices.last().allowControl)
    }
}
