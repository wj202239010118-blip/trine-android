package com.wangzan101.mika.chat.ui

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceAccountScopeTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun parserKeepsAccountOwnership() {
        val root = json.parseToJsonElement(
            """{"devices":[{"id":"phone-1","accountId":"account-a","name":"Phone","allowControl":true,"online":true}]}"""
        ).jsonObject

        val target = parseDeviceTargets(root).single()

        assertEquals("phone-1", target.id)
        assertEquals("account-a", target.accountId)
    }

    @Test
    fun parserRejectsDeviceWithoutAccountOwnership() {
        val root = json.parseToJsonElement(
            """{"devices":[{"id":"phone-1","name":"Phone","allowControl":true}]}"""
        ).jsonObject

        assertThrows(IllegalStateException::class.java) { parseDeviceTargets(root) }
    }

    @Test
    fun onlyCurrentAccountControllableDevicesAreVisible() {
        val targets = listOf(
            DeviceTarget("device-a", "Phone", "trine-android", allowControl = true, accountId = "account-a"),
            DeviceTarget("device-b", "Phone", "trine-android", allowControl = true, accountId = "account-b"),
            DeviceTarget("device-c", "Blocked", "trine-android", allowControl = false, accountId = "account-a"),
            DeviceTarget("device-d", "Laptop", "codex-agent", allowControl = true, accountId = "account-a"),
        )

        val visible = accountDeviceTargets(targets, "account-a", "device-a")

        assertEquals(listOf("device-a", "device-d"), visible.map { it.id })
        assertTrue(visible.first().isLocal)
        assertFalse(visible.last().isLocal)
        assertEquals(listOf("Phone", "Laptop"), visible.map { it.name.removePrefix("本机 · ") })
    }

    @Test
    fun unknownAccountShowsNoRemoteDevices() {
        val targets = listOf(
            DeviceTarget("device-a", "Phone", accountId = "account-a"),
        )

        assertTrue(accountDeviceTargets(targets, "", "device-a").isEmpty())
    }
}
