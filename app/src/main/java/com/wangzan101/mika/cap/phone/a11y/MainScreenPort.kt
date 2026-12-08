package com.wangzan101.mika.cap.phone.a11y

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.Display
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.wangzan101.mika.core.screen.uistate.ActionResult
import com.wangzan101.mika.core.screen.uistate.DEFAULT_SWIPE_MS
import com.wangzan101.mika.core.screen.uistate.ScreenCheck
import com.wangzan101.mika.core.screen.uistate.ScreenDiagnosis
import com.wangzan101.mika.core.screen.uistate.ScreenEvent
import com.wangzan101.mika.core.screen.uistate.ScreenFacts
import com.wangzan101.mika.core.screen.uistate.ScreenPort
import com.wangzan101.mika.core.screen.uistate.ScreenSnapshot
import com.wangzan101.mika.core.screen.uistate.VisibleTextLine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

/**
 * Privilege-free phone screen: AccessibilityService operates the real main display directly.
 * App launch and link handling use public Android intents, so no ADB, Shizuku, root, or wireless debugging is required.
 */
internal class MainScreenPort(
    private val a11y: ScreenAccessibility,
) : ScreenPort {
    private val ids = NodeIds()
    private val metrics get() = a11y.resources.displayMetrics
    private val width get() = metrics.widthPixels
    private val height get() = metrics.heightPixels

    private fun windows(): List<AccessibilityWindowInfo> =
        a11y.windowsOn(Display.DEFAULT_DISPLAY).filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }

    private fun read(): ScreenRead = ScreenReader.read(windows(), width, height)

    override suspend fun snapshot(): ScreenSnapshot = withContext(Dispatchers.IO) {
        val snap = read()
        val id = snapshotId()
        ids.put(NodeSnapshot(id, snap.entries))
        ScreenSnapshot(
            snapshotId = id,
            packageName = snap.topPackage,
            elements = snap.entries.map { it.element },
            width = width,
            height = height,
            hasWindow = snap.anyAppWindow,
            windows = snap.windows,
            unreadableApp = snap.topPackage.takeIf { !snap.anyAppWindow },
        )
    }

    override suspend fun peek(): ScreenSnapshot = snapshot()

    override suspend fun screenshotPng(): ByteArray? = withContext(Dispatchers.IO) {
        val bitmap = mainBitmap() ?: return@withContext null
        try {
            ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }

    override suspend fun readVisibleText(): List<VisibleTextLine>? = withContext(Dispatchers.IO) {
        val bitmap = mainBitmap() ?: return@withContext null
        runCatching { PhoneOcr.read(bitmap) }.getOrNull()
    }

    override suspend fun tapRef(ref: String, snapshotId: String): ActionResult = withContext(Dispatchers.IO) {
        val node = resolve(ref, snapshotId) ?: return@withContext ActionResult.Failed("ref_expired")
        val before = read()
        val target = node.ancestorOrSelf { it.isClickable }
        val ok = target?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true || run {
            val rect = android.graphics.Rect().also { node.getBoundsInScreen(it) }
            tap(rect.centerX().toFloat(), rect.centerY().toFloat())
        }
        settled(before, ok)
    }

    override suspend fun tapXY(x: Int, y: Int): ActionResult = withContext(Dispatchers.IO) {
        val before = read()
        settled(before, tap(x.toFloat(), y.toFloat()))
    }

    override suspend fun doubleTapRef(ref: String, snapshotId: String): ActionResult = withContext(Dispatchers.IO) {
        val node = resolve(ref, snapshotId) ?: return@withContext ActionResult.Failed("ref_expired")
        val before = read()
        val rect = android.graphics.Rect().also { node.getBoundsInScreen(it) }
        settled(before, a11y.taps(Display.DEFAULT_DISPLAY, rect.exactCenterX(), rect.exactCenterY(), 2, 55, 90))
    }

    override suspend fun doubleTapXY(x: Int, y: Int): ActionResult = withContext(Dispatchers.IO) {
        val before = read()
        settled(before, a11y.taps(Display.DEFAULT_DISPLAY, x.toFloat(), y.toFloat(), 2, 55, 90))
    }

    override suspend fun typeText(ref: String?, snapshotId: String?, text: String): ActionResult = withContext(Dispatchers.IO) {
        val node = if (ref != null && snapshotId != null) {
            val found = resolve(ref, snapshotId) ?: return@withContext ActionResult.Failed("ref_expired")
            found.ancestorOrSelf(ScreenReader::canSetText) ?: return@withContext ActionResult.Failed("not_editable")
        } else {
            read().entries.firstOrNull { it.node.isFocused && ScreenReader.canSetText(it.node) }?.node
                ?: return@withContext ActionResult.Failed("no_focus")
        }
        val before = read()
        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        settled(before, ok, secret = node.isPassword)
    }

    override suspend fun clearText(ref: String?, snapshotId: String?): ActionResult =
        typeText(ref, snapshotId, "")

    override suspend fun scroll(ref: String?, snapshotId: String?, down: Boolean): ActionResult = withContext(Dispatchers.IO) {
        val before = read()
        val start = if (ref != null && snapshotId != null) {
            resolve(ref, snapshotId) ?: return@withContext ActionResult.Failed("ref_expired")
        } else read().entries.firstOrNull { it.node.isScrollable }?.node
        val scroller = start?.ancestorOrSelf { it.isScrollable }
        val ok = scroller?.performAction(
            if (down) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD,
        ) == true || run {
            val half = height / 4
            if (down) drag(listOf(width / 2 to height * 3 / 4, width / 2 to half), DEFAULT_SWIPE_MS)
            else drag(listOf(width / 2 to half, width / 2 to height * 3 / 4), DEFAULT_SWIPE_MS)
        }
        settled(before, ok)
    }

    override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): ActionResult = withContext(Dispatchers.IO) {
        val before = read()
        settled(before, drag(listOf(x1 to y1, x2 to y2), durationMs))
    }

    override suspend fun gesture(paths: List<List<Pair<Int, Int>>>, durationMs: Long): ActionResult = withContext(Dispatchers.IO) {
        if (paths.isEmpty() || paths.size > 2 || paths.any { it.size < 2 || it.size > 32 }) {
            return@withContext ActionResult.Failed("invalid_gesture")
        }
        val before = read()
        val strokes = paths.map { points ->
            Path().also { path ->
                points.forEachIndexed { i, (x, y) -> if (i == 0) path.moveTo(x.toFloat(), y.toFloat()) else path.lineTo(x.toFloat(), y.toFloat()) }
            }
        }
        settled(before, a11y.gesture(Display.DEFAULT_DISPLAY, strokes, durationMs.coerceAtLeast(1)))
    }

    override suspend fun back(): ActionResult = withContext(Dispatchers.IO) {
        val before = read()
        settled(before, a11y.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK))
    }

    override suspend fun pressKey(keyCode: Int): ActionResult = withContext(Dispatchers.IO) {
        val action = when (keyCode) {
            KeyEvent.KEYCODE_BACK -> android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK
            KeyEvent.KEYCODE_HOME -> android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME
            KeyEvent.KEYCODE_APP_SWITCH -> android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_RECENTS
            else -> return@withContext ActionResult.Failed("unsupported")
        }
        val before = read()
        settled(before, a11y.performGlobalAction(action))
    }

    override suspend fun openApp(packageName: String, cold: Boolean): ActionResult = withContext(Dispatchers.IO) {
        val intent = a11y.packageManager.getLaunchIntentForPackage(packageName)
            ?: return@withContext ActionResult.Failed("app_not_found")
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        a11y.startActivity(intent)
        waitForPackage(packageName)
    }

    override suspend fun openLink(action: String?, uri: String?, packageName: String?): ActionResult = withContext(Dispatchers.IO) {
        if (uri.isNullOrBlank()) return@withContext ActionResult.Failed("invalid_link")
        val before = read().topPackage
        val intent = Intent(action ?: Intent.ACTION_VIEW, Uri.parse(uri))
            .addCategory(Intent.CATEGORY_BROWSABLE)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        packageName?.let(intent::setPackage)
        if (a11y.packageManager.resolveActivity(intent, 0) == null) return@withContext ActionResult.Failed("link_unresolved")
        a11y.startActivity(intent)
        if (packageName != null) waitForPackage(packageName) else waitForPackageChange(before)
    }

    override suspend fun shareText(packageName: String, text: String): ActionResult = withContext(Dispatchers.IO) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
            setPackage(packageName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (a11y.packageManager.resolveActivity(intent, 0) == null) return@withContext ActionResult.Failed("cannot_share")
        a11y.startActivity(intent)
        waitForPackage(packageName)
    }

    override suspend fun waitStable(timeoutMs: Long): Boolean = withContext(Dispatchers.IO) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs.coerceAtLeast(0)
        var last = read().hash
        var sameSince = SystemClock.uptimeMillis()
        while (SystemClock.uptimeMillis() < deadline) {
            delay(100)
            val hash = read().hash
            if (hash != last) {
                last = hash
                sameSince = SystemClock.uptimeMillis()
            } else if (SystemClock.uptimeMillis() - sameSince >= 180) return@withContext true
        }
        false
    }

    override suspend fun awaitChange(timeoutMs: Long): Boolean = withTimeoutOrNull(timeoutMs.coerceAtLeast(0)) {
        a11y.eventsFor(Display.DEFAULT_DISPLAY).first { it.eventType and AndroidScreen.IGNORED_EVENTS == 0 }
        true
    } ?: false

    override suspend fun nextEvent(kind: String, packageName: String?, timeoutMs: Long): ScreenEvent? {
        if (kind == "notification") return withTimeoutOrNull(timeoutMs) {
            a11y.notificationEvents().first { packageName == null || it.packageName == packageName }
        }
        val event = withTimeoutOrNull(timeoutMs) { a11y.eventsFor(Display.DEFAULT_DISPLAY).first { event ->
            (packageName == null || event.packageName?.toString() == packageName) && when (kind) {
                "window" -> event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED
                "content" -> event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED || event.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
                else -> true
            }
        } } ?: return null
        return ScreenEvent(AccessibilityEvent.eventTypeToString(event.eventType), event.packageName?.toString(), event.text.joinToString(" ").take(2_000))
    }

    override suspend fun watchEvents(kind: String, packageName: String?, durationMs: Long, maxEvents: Int): List<ScreenEvent> =
        withContext(Dispatchers.IO) {
            val out = mutableListOf<ScreenEvent>()
            if (kind == "notification") {
                withTimeoutOrNull(durationMs) {
                    a11y.notificationEvents().filter { packageName == null || it.packageName == packageName }
                        .take(maxEvents).collect { out += it }
                }
                return@withContext out
            }
            withTimeoutOrNull(durationMs) {
                a11y.eventsFor(Display.DEFAULT_DISPLAY)
                    .filter { packageName == null || it.packageName?.toString() == packageName }
                    .take(maxEvents).collect { event ->
                        out += ScreenEvent(AccessibilityEvent.eventTypeToString(event.eventType), event.packageName?.toString(),
                            event.text.joinToString(" ").ifBlank { event.className?.toString().orEmpty() }.take(2_000))
                    }
                }
            out
        }

    override suspend fun listApps(): List<Pair<String, String>> = withContext(Dispatchers.IO) {
        launchableApps(a11y.packageManager, a11y.packageName)
    }

    override suspend fun checkScreen(): ScreenCheck = withContext(Dispatchers.IO) {
        val r = read()
        ScreenDiagnosis.classify(ScreenFacts(
            currentApp = r.topPackage,
            hasWindow = r.hasAppWindow,
            anyWindow = r.anyAppWindow,
            readableElements = r.entries.count { it.element.meaningful },
            changing = false,
            blackFrames = emptyList(),
            texts = r.texts,
            passwordField = r.passwordField,
            foregroundApp = r.topPackage,
        ))
    }

    override suspend fun isProtected(): Boolean = a11y.takeMainScreenshot() is ScreenAccessibility.MainShot.Secure

    private suspend fun mainBitmap(): Bitmap? = when (val shot = a11y.takeMainScreenshot()) {
        is ScreenAccessibility.MainShot.Ok -> shot.bitmap
        else -> null
    }

    private fun resolve(ref: String, snapshotId: String): AccessibilityNodeInfo? =
        (ids.lookup(ref, snapshotId) as? NodeIds.Lookup.Current)?.entry?.node

    private fun AccessibilityNodeInfo.ancestorOrSelf(test: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        var at: AccessibilityNodeInfo? = this
        repeat(10) {
            val n = at ?: return null
            if (test(n)) return n
            at = n.parent
        }
        return null
    }

    private suspend fun tap(x: Float, y: Float): Boolean =
        a11y.taps(Display.DEFAULT_DISPLAY, x, y, 1, 60, 0)

    private suspend fun drag(points: List<Pair<Int, Int>>, durationMs: Long): Boolean {
        val path = Path().also { p ->
            points.forEachIndexed { i, (x, y) -> if (i == 0) p.moveTo(x.toFloat(), y.toFloat()) else p.lineTo(x.toFloat(), y.toFloat()) }
        }
        return a11y.gesture(Display.DEFAULT_DISPLAY, path, durationMs.coerceAtLeast(DEFAULT_SWIPE_MS))
    }

    private suspend fun settled(before: ScreenRead, issued: Boolean, secret: Boolean = false): ActionResult {
        if (!issued) return ActionResult.Failed("action_failed")
        delay(180)
        val after = read()
        return ActionResult.Ok(
            changed = after.hash != before.hash,
            appSwitched = after.topPackage?.takeIf { it != before.topPackage },
            secret = secret,
        )
    }

    private suspend fun waitForPackage(packageName: String): ActionResult {
        val deadline = SystemClock.uptimeMillis() + 6_000
        while (SystemClock.uptimeMillis() < deadline) {
            val top = read().topPackage
            if (packageName.isNotBlank() && top == packageName) return ActionResult.Ok(changed = true)
            if (packageName.isBlank() && top != null) return ActionResult.Ok(changed = true)
            delay(120)
        }
        return ActionResult.Failed("app_not_in_front", "The app opened without privileged process control, but its window did not reach the foreground.")
    }

    private suspend fun waitForPackageChange(before: String?): ActionResult {
        val deadline = SystemClock.uptimeMillis() + 6_000
        while (SystemClock.uptimeMillis() < deadline) {
            val top = read().topPackage
            if (top != null && top != before) return ActionResult.Ok(changed = true)
            delay(120)
        }
        return ActionResult.Failed("app_not_in_front", "The destination did not reach the foreground without privileged process control.")
    }
}
