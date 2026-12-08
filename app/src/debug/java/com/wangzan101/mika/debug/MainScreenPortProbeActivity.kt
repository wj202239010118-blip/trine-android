package com.wangzan101.mika.debug

import android.app.Activity
import android.os.Bundle
import android.widget.ScrollView
import android.widget.TextView
import com.wangzan101.mika.cap.phone.a11y.MainScreenPort
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import com.wangzan101.mika.core.screen.uistate.ActionResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File

/** Debug-only probe for the privilege-free Accessibility execution path. */
class MainScreenPortProbeActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var output: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        output = TextView(this).apply { textSize = 15f; setPadding(32, 32, 32, 32) }
        setContentView(ScrollView(this).apply { addView(output) })
        scope.launch {
            val text = runCatching {
                val a11y = withTimeout(15_000) { ScreenAccessibility.instance.filterNotNull().first() }
                val port = MainScreenPort(a11y)
                val apps = withContext(Dispatchers.IO) { port.listApps() }
                val opened = withContext(Dispatchers.IO) { port.openApp("com.android.settings") }
                val snap = withContext(Dispatchers.IO) { port.snapshot() }
                if (opened is ActionResult.Ok) withContext(Dispatchers.IO) { port.back() }
                buildString {
                    appendLine("apps=" + apps.size)
                    appendLine("openSettings=" + opened::class.simpleName)
                    appendLine("package=" + snap.packageName)
                    appendLine("size=" + snap.width + "x" + snap.height)
                    appendLine("elements=" + snap.elements.size)
                    append("shell=none")
                }
            }.getOrElse { "FAILED: " + it::class.simpleName + ": " + it.message }
            File(filesDir, "main-screen-port-probe.txt").writeText(text)
            output.text = text
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
