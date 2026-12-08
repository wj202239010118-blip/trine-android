package com.wangzan101.mika.task

import com.wangzan101.mika.cap.phone.a11y.PhoneUnavailable
import com.wangzan101.mika.i18n.ChineseTexts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test

class RunPhoneStageTest {
    @get:Rule val texts = ChineseTexts()

    @Test
    fun ordinaryTasksNeverFallBackToTheMainScreen() {
        val error = runCatching { requireVirtualPhoneShell(null) }.exceptionOrNull()

        assertSame(PhoneUnavailable::class.java, error?.javaClass)
        assertEquals(TaskRun.NO_PHONE_HELPER, error?.message)
    }
}
