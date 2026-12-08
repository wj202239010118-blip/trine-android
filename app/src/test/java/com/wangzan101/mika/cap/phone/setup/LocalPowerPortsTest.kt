package com.wangzan101.mika.cap.phone.setup

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalPowerPortsTest {
    @Test fun onlyTheFirstRetryMayOpenTheAdbAuthorizationDialog() {
        assertTrue(localPowerAllowsAuthorization(0))
        for (attempt in 1..7) assertFalse(localPowerAllowsAuthorization(attempt))
    }

    @Test
    fun authorizationPromptIsSuppressedAcrossProcessRestartForTheSameBootAndPort() {
        assertTrue(localPowerNeedsAuthorizationPrompt(51_234, 9, null, -1, -1))
        assertFalse(localPowerNeedsAuthorizationPrompt(51_234, 9, 51_234, -1, -1))
        assertFalse(localPowerNeedsAuthorizationPrompt(51_234, 9, null, 51_234, 9))
        assertTrue(localPowerNeedsAuthorizationPrompt(51_234, 10, null, 51_234, 9))
        assertTrue(localPowerNeedsAuthorizationPrompt(51_235, 9, null, 51_234, 9))
    }

    @Test
    fun portIsKeptOnlyForTheBootThatOpenedIt() {
        assertTrue(LocalPowerPorts.usable(51_234, savedBoot = 9, currentBoot = 9))
        assertFalse(LocalPowerPorts.usable(51_234, savedBoot = 8, currentBoot = 9))
        assertFalse(LocalPowerPorts.usable(51_234, savedBoot = -1, currentBoot = 9))
    }

    @Test
    fun portOutsideTheClassicAdbRangeIsRejected() {
        assertFalse(LocalPowerPorts.usable(5_555, savedBoot = 9, currentBoot = 9))
        assertFalse(LocalPowerPorts.usable(49_151, savedBoot = 9, currentBoot = 9))
        assertTrue(LocalPowerPorts.usable(49_152, savedBoot = 9, currentBoot = 9))
        assertTrue(LocalPowerPorts.usable(65_535, savedBoot = 9, currentBoot = 9))
    }
}
