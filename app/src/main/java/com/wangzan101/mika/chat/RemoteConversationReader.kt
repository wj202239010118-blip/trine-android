package com.wangzan101.mika.chat

import android.graphics.Bitmap
import android.graphics.Bitmap.CompressFormat
import java.io.ByteArrayOutputStream
import com.wangzan101.mika.core.remote.RemoteScreen
import com.wangzan101.mika.core.remote.RemoteScreenPoint
import com.wangzan101.mika.core.remote.RemoteScreenElement
import kotlinx.coroutines.runBlocking
import com.wangzan101.mika.cap.phone.a11y.MainScreenPort
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import com.wangzan101.mika.core.screen.uistate.normalize
import com.wangzan101.mika.core.remote.RemoteCompanion
import com.wangzan101.mika.core.remote.RemoteConversation
import com.wangzan101.mika.core.remote.RemoteConversationPage
import com.wangzan101.mika.core.remote.RemoteRunning
import com.wangzan101.mika.core.remote.RemoteRunningView
import com.wangzan101.mika.core.remote.RemoteText
import com.wangzan101.mika.core.remote.RemoteTurn
import com.wangzan101.mika.task.TaskRun
import com.wangzan101.mika.task.smallestScreenElementAt

/**
 * Web 控制台读的手机一侧:对话从 [ConversationStore] 现读,运行中的任务从任务中心现读,不另存一份。
 * 只读;发送、派工、回答仍走任务 API 的既有入口。
 */
class RemoteConversationReader(
    private val store: ConversationStore,
    private val runs: () -> List<TaskRun>,
    private val mainScreen: suspend () -> Bitmap? = { null },
) : RemoteCompanion {
    private var lastFrame: Bitmap? = null
    private var lastScreen: RemoteScreen? = null

    override fun conversations(limit: Int): List<RemoteConversation> =
        store.listForConsole(limit).map { s ->
            RemoteConversation(
                id = s.id,
                title = clip(s.title, RemoteCompanion.MAX_TITLE),
                updatedAtMs = s.updatedAt,
                pinnedAtMs = s.pinnedAt,
                turnCount = s.turnCount,
            )
        }

    override fun conversation(id: String, from: Int, limit: Int): RemoteConversationPage? {
        if (!store.exists(id)) return null
        val all = store.turns(id)
        val title = store.title(id) ?: all.firstOrNull()?.userText ?: id
        val start = if (from < 0) (all.size - limit).coerceAtLeast(0) else from
        val turns = all.drop(start).take(limit).mapIndexed { offset, t ->
            val user = RemoteText.clip(t.userText, RemoteCompanion.MAX_USER_TEXT)
            val outcome = RemoteText.clip(t.outcome, RemoteCompanion.MAX_OUTCOME)
            val note = t.note?.let { RemoteText.clip(it, RemoteCompanion.MAX_NOTE) }
            val steers = t.steers.take(RemoteCompanion.MAX_STEERS).map { RemoteText.clip(it, RemoteCompanion.MAX_STEER) }
            RemoteTurn(
                index = start + offset,
                userText = user.text,
                outcome = outcome.text,
                status = t.status,
                note = note?.text,
                runId = t.runId,
                steers = steers.map { it.text },
                truncated = user.truncated || outcome.truncated || note?.truncated == true || steers.any { it.truncated },
            )
        }
        return RemoteConversationPage(id, RemoteText.clip(title, RemoteCompanion.MAX_TITLE).text, all.size, start, turns)
    }

    override fun running(): List<RemoteRunning> = runs().take(RemoteCompanion.MAX_RUNNING).map { run ->
        RemoteRunningView.of(run.conversationId, run.goal, run.state.value, run.runId.value)
    }

    @Synchronized override fun screen(conversationId: String?): RemoteScreen? {
        val all = runs()
        val run = if (conversationId.isNullOrBlank()) all.firstOrNull { it.frames.value != null } ?: all.firstOrNull()
        else all.firstOrNull { it.conversationId == conversationId }
        val taskFrame = run?.frames?.value?.takeUnless(Bitmap::isRecycled)
        // An active task is an isolation boundary: wait for its virtual-screen frame instead
        // of briefly exposing the user's main screen while the display is being created.
        if (run != null && taskFrame == null) return null
        val frame = taskFrame
            ?: runBlocking { mainScreen() }?.takeUnless(Bitmap::isRecycled)
            ?: return null
        if (frame === lastFrame) return lastScreen
        val out = ByteArrayOutputStream()
        frame.compress(CompressFormat.JPEG, 72, out)
        val screen = RemoteScreen(out.toByteArray(), frame.width, frame.height, run?.conversationId ?: conversationId, System.currentTimeMillis())
        lastFrame = frame
        lastScreen = screen
        return screen
    }

    override fun screenPoint(conversationId: String?, xPct: Double, yPct: Double): RemoteScreenPoint? {
        val run = runs().firstOrNull { conversationId.isNullOrBlank() || it.conversationId == conversationId }
        val frame = run?.frames?.value?.takeUnless(Bitmap::isRecycled)
        if (run != null && frame == null) return null
        val point = if (run != null && frame != null) {
            val x = (xPct.coerceIn(0.0, 1.0) * (frame.width - 1)).toInt()
            val y = (yPct.coerceIn(0.0, 1.0) * (frame.height - 1)).toInt()
            runBlocking { run.describeScreenPoint(frame.width, frame.height, x, y) }
        } else {
            val service = ScreenAccessibility.instance.value ?: return null
            val port = MainScreenPort(service)
            val snapshot = runBlocking { port.snapshot() }
            val x = (xPct.coerceIn(0.0, 1.0) * (snapshot.width - 1)).toInt()
            val y = (yPct.coerceIn(0.0, 1.0) * (snapshot.height - 1)).toInt()
            val nx = normalize(x, snapshot.width)
            val ny = normalize(y, snapshot.height)
            val hit = smallestScreenElementAt(snapshot.elements, nx, ny)
            com.wangzan101.mika.task.ScreenPointInfo(
                x = x, y = y, inputWidth = snapshot.width, inputHeight = snapshot.height,
                snapshotId = snapshot.snapshotId, ref = hit?.ref, role = hit?.role,
                name = hit?.name?.takeUnless { hit.secret }, packageName = snapshot.packageName,
                bounds = hit?.bounds.orEmpty(), webUrl = null, webTitle = null, secret = hit?.secret == true,
            )
        } ?: return null
        return RemoteScreenPoint(
            conversationId = run?.conversationId ?: conversationId, x = point.x, y = point.y,
            inputWidth = point.inputWidth, inputHeight = point.inputHeight,
            snapshotId = point.snapshotId, ref = point.ref, role = point.role, name = point.name,
            bounds = point.bounds, packageName = point.packageName, webUrl = point.webUrl,
            webTitle = point.webTitle, secret = point.secret,
        )
    }

    override fun screenElements(conversationId: String?): List<RemoteScreenElement> {
        val run = runs().firstOrNull { conversationId.isNullOrBlank() || it.conversationId == conversationId }
        val active = run?.let { runBlocking { it.screenElements() } }.orEmpty()
        if (run != null) {
            return active.map {
                RemoteScreenElement(it.snapshotId, it.ref, it.role, it.name, it.bounds, it.clickable, it.editable,
                    it.packageName, it.webUrl, it.webTitle, it.secret)
            }
        }
        val service = ScreenAccessibility.instance.value ?: return emptyList()
        val snapshot = runBlocking { MainScreenPort(service).snapshot() }
        return snapshot.elements.filter { it.meaningful }.map { element ->
            RemoteScreenElement(
                snapshot.snapshotId, element.ref, element.role,
                if (element.secret) "" else element.name, element.bounds, element.clickable, element.editable,
                snapshot.packageName, snapshot.web?.url, snapshot.web?.title, element.secret,
            )
        }
    }

    override fun screenGesture(
        conversationId: String?,
        startX: Double,
        startY: Double,
        endX: Double,
        endY: Double,
        durationMs: Long,
    ): Boolean {
        val run = runs().firstOrNull { conversationId.isNullOrBlank() || it.conversationId == conversationId }
        val frame = run?.frames?.value?.takeUnless(Bitmap::isRecycled)
        if (run != null && frame != null) {
            return runBlocking {
                val state = run.manualControl.state.value
                if (state == com.wangzan101.mika.core.run.ManualControl.State.Automatic && !run.beginScreenControl()) return@runBlocking false
                if (state == com.wangzan101.mika.core.run.ManualControl.State.Requesting ||
                    state == com.wangzan101.mika.core.run.ManualControl.State.Closed) return@runBlocking false
                val x1 = (startX.coerceIn(0.0, 1.0) * (frame.width - 1)).toInt()
                val y1 = (startY.coerceIn(0.0, 1.0) * (frame.height - 1)).toInt()
                val x2 = (endX.coerceIn(0.0, 1.0) * (frame.width - 1)).toInt()
                val y2 = (endY.coerceIn(0.0, 1.0) * (frame.height - 1)).toInt()
                run.touchScreen(frame.width, frame.height, x1, y1, x2, y2, durationMs, swipe = x1 != x2 || y1 != y2)
            }
        }
        // Viewing and element inspection may use the main screen, but input never does:
        // a normal task must operate on a Trine virtual display, never steal the user's screen.
        return false
    }

    override fun screenText(conversationId: String?, text: String): Boolean {
        val run = runs().firstOrNull { conversationId.isNullOrBlank() || it.conversationId == conversationId }
        val frame = run?.frames?.value?.takeUnless(Bitmap::isRecycled)
        if (run != null && frame != null) {
            return runBlocking {
                val state = run.manualControl.state.value
                if (state == com.wangzan101.mika.core.run.ManualControl.State.Automatic && !run.beginScreenControl()) return@runBlocking false
                if (state == com.wangzan101.mika.core.run.ManualControl.State.Requesting ||
                    state == com.wangzan101.mika.core.run.ManualControl.State.Closed) return@runBlocking false
                run.screenText(frame.width, frame.height, text)
            }
        }
        return false
    }

    private fun clip(text: String, max: Int): String = RemoteText.clip(text, max).text
}
