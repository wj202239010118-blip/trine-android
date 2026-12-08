package com.wangzan101.mika.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CloudThreadMetaTest {
    private val baseline = SharedThreadMeta("Cloud title", pinnedAt = null, archived = false)

    @Test
    fun firstObservedCloudValueSeedsTheBaseline() {
        assertEquals(
            ThreadMetaOwner.Remote,
            reconcileThreadMeta(local = baseline.copy(), remote = baseline.copy(pinnedAt = 42L), baseline = null),
        )
    }

    @Test
    fun unchangedLocalMetadataAcceptsANewCloudValue() {
        assertEquals(
            ThreadMetaOwner.Remote,
            reconcileThreadMeta(local = baseline.copy(), remote = baseline.copy(archived = true), baseline = baseline),
        )
    }

    @Test
    fun offlineLocalEditIsNotOverwrittenAfterRestart() {
        assertEquals(
            ThreadMetaOwner.Local,
            reconcileThreadMeta(
                local = baseline.copy(title = "Offline title", pinnedAt = 99L),
                remote = baseline.copy(),
                baseline = baseline,
            ),
        )
    }

    @Test
    fun localOfflineEditWinsWhenCloudAlsoChanged() {
        assertEquals(
            ThreadMetaOwner.Local,
            reconcileThreadMeta(
                local = baseline.copy(archived = true),
                remote = baseline.copy(title = "Remote edit"),
                baseline = baseline,
            ),
        )
    }

    @Test
    fun identicalStateNeedsNoWrite() {
        assertNull(reconcileThreadMeta(local = baseline.copy(), remote = baseline.copy(), baseline = baseline))
    }
}
