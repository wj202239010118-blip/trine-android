package com.wangzan101.mika.task

import com.wangzan101.mika.core.run.ManualControl
import com.wangzan101.mika.core.screen.uistate.UiElement
import kotlin.math.roundToInt

/** A point selected in the live screen preview, with the smallest UI element found underneath it. */
data class ScreenPointInfo(
    val x: Int,
    val y: Int,
    val inputWidth: Int,
    val inputHeight: Int,
    val snapshotId: String? = null,
    val ref: String? = null,
    val role: String? = null,
    val name: String? = null,
    val bounds: List<Int> = emptyList(),
    val packageName: String? = null,
    val webUrl: String? = null,
    val webTitle: String? = null,
    val secret: Boolean = false,
) {
    val xPercent: Int get() = if (inputWidth <= 1) 0 else (x * 100f / (inputWidth - 1)).roundToInt()
    val yPercent: Int get() = if (inputHeight <= 1) 0 else (y * 100f / (inputHeight - 1)).roundToInt()
}

data class ScreenElementInfo(
    val snapshotId: String,
    val ref: String,
    val role: String,
    val name: String,
    val bounds: List<Int>,
    val clickable: Boolean,
    val editable: Boolean,
    val packageName: String? = null,
    val webUrl: String? = null,
    val webTitle: String? = null,
    val secret: Boolean = false,
)

private val containerRoles = setOf(
    "ViewGroup", "FrameLayout", "LinearLayout", "RelativeLayout", "GridLayout",
    "ConstraintLayout", "CoordinatorLayout", "ScreenView", "DecorView", "View",
)

/** 点选上下文要的是最具体的内容节点；可点击父容器只在没有更小节点时兜底。 */
internal fun smallestScreenElementAt(elements: List<UiElement>, x: Int, y: Int): UiElement? =
    elements.asSequence()
        .filter { it.meaningful && it.bounds.size == 4 }
        .filter { it.bounds[0] <= x && x <= it.bounds[2] && it.bounds[1] <= y && y <= it.bounds[3] }
        .sortedWith(
            compareBy<UiElement> { (it.bounds[2] - it.bounds[0]).coerceAtLeast(0) * (it.bounds[3] - it.bounds[1]).coerceAtLeast(0) }
                .thenBy { if (it.role in containerRoles || it.role.endsWith("Layout")) 1 else 0 }
                .thenByDescending { it.clickable || it.editable }
                .thenByDescending { it.name.isNotBlank() },
        )
        .firstOrNull()

/** 界面只依赖本次运行的控制入口，设备测试可替换输入端口。 */
internal interface ScreenControl {
    val key: String
    val manualControl: ManualControl
    suspend fun beginScreenControl(): Boolean
    suspend fun continueAfterScreenControl()
    suspend fun resizeScreen(width: Int, height: Int): Boolean
    suspend fun touchScreen(width: Int, height: Int, x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long, swipe: Boolean): Boolean
    suspend fun screenBack(width: Int, height: Int): Boolean
    suspend fun screenText(width: Int, height: Int, text: String): Boolean
    suspend fun describeScreenPoint(width: Int, height: Int, x: Int, y: Int): ScreenPointInfo?
    suspend fun screenElements(): List<ScreenElementInfo>
}

/** 手机预览经过缩放，输入端口使用完整虚拟屏像素；网页也走同一比例转换。 */
internal fun controlPoint(x: Int, y: Int, previewWidth: Int, previewHeight: Int, inputWidth: Int, inputHeight: Int): Pair<Int, Int> {
    require(previewWidth > 0 && previewHeight > 0 && inputWidth > 0 && inputHeight > 0)
    require(x in 0 until previewWidth && y in 0 until previewHeight)
    return (x.toLong() * inputWidth / previewWidth).toInt() to (y.toLong() * inputHeight / previewHeight).toInt()
}
