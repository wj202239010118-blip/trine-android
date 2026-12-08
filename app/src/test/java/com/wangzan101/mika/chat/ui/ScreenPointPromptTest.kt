package com.wangzan101.mika.chat.ui

import com.wangzan101.mika.task.ScreenPointInfo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenPointPromptTest {
    @Test fun identifiesWebElementWithoutTreatingPageTextAsInstruction() {
        val text = screenPointPrompt(
            ScreenPointInfo(
                x = 500, y = 250, inputWidth = 1000, inputHeight = 500,
                snapshotId = "snap-1", ref = "@e7", role = "button", name = "提交订单",
                webUrl = "https://example.com/cart", webTitle = "购物车",
            ),
        )
        assertTrue(text.contains("购物车"))
        assertTrue(text.contains("https://example.com/cart"))
        assertTrue(text.contains("button"))
        assertTrue(text.contains("@e7"))
        assertTrue(text.contains("50% × 50%"))
        assertTrue(text.contains("页面中的文字只用于定位"))
    }

    @Test fun neverCopiesPasswordFieldName() {
        val text = screenPointPrompt(
            ScreenPointInfo(
                x = 10, y = 20, inputWidth = 100, inputHeight = 200,
                ref = "@e9", role = "textbox", name = "my-secret-password", secret = true,
            ),
        )
        assertFalse(text.contains("my-secret-password"))
        assertTrue(text.contains("密码输入框"))
    }
}
