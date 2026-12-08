package com.wangzan101.mika.backup

import android.app.Activity
import android.os.Bundle
import android.widget.Toast
import com.wangzan101.mika.MikaQuit
import java.io.File
import kotlin.concurrent.thread

/**
 * Privileged maintenance import for recovery and device handoff.
 *
 * Only callers holding android.permission.DUMP (ADB shell, system) can start this
 * activity. The source is restricted to the app's own external-files directory and
 * is deleted after the atomic backup import. Ordinary apps cannot use it as a data
 * ingress or read the imported secrets.
 */
class MaintenanceImportActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val relative = intent.getStringExtra(EXTRA_PATH).orEmpty()
        thread(name = "trine-maintenance-import") {
            val message = runCatching {
                require(relative.isNotBlank()) { "missing backup path" }
                val root = requireNotNull(getExternalFilesDir(null)) { "external files unavailable" }.canonicalFile
                val source = File(root, relative).canonicalFile
                require(source.path.startsWith(root.path + File.separator)) { "backup path escapes app directory" }
                require(source.isFile) { "backup file not found" }
                source.inputStream().use { BackupEngine.create(this).import(it, replace = true) }
                source.delete()
                "配置已导入，Trine 将重新加载"
            }.getOrElse { "导入失败：${it.message ?: it.javaClass.simpleName}" }
            runOnUiThread {
                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                MikaQuit.quit(this)
                finish()
            }
        }
    }

    private companion object {
        const val EXTRA_PATH = "path"
    }
}
