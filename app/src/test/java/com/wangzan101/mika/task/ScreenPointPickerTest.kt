package com.wangzan101.mika.task

import com.wangzan101.mika.core.screen.uistate.UiElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ScreenPointPickerTest {
    private fun element(ref: String, role: String, name: String, bounds: List<Int>, clickable: Boolean = false) =
        UiElement(ref, role, name, 0, 0, bounds, null, clickable, editable = false, scrollable = false)

    @Test fun preciseChildWinsOverClickableParent() {
        val parent = element("@e30", "RelativeLayout", "推荐", listOf(266, 325, 500, 439), clickable = true)
        val child = element("@e31", "ImageView", "推荐", listOf(309, 338, 456, 404))

        assertEquals(child, smallestScreenElementAt(listOf(parent, child), 380, 370))
    }

    @Test fun leafRoleWinsWhenParentAndChildHaveTheSameBounds() {
        val parent = element("@e1", "RelativeLayout", "推荐", listOf(10, 10, 90, 90), clickable = true)
        val child = element("@e2", "TextView", "推荐", listOf(10, 10, 90, 90))

        assertEquals(child, smallestScreenElementAt(listOf(parent, child), 50, 50))
    }

    @Test fun missesReturnNull() {
        assertNull(smallestScreenElementAt(listOf(element("@e1", "TextView", "推荐", listOf(0, 0, 10, 10))), 50, 50))
    }
}
