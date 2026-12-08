package com.wangzan101.mika.backup

import android.app.Activity
import android.os.Bundle
import android.widget.Toast
import java.io.File
import kotlin.concurrent.thread

/**
 * Privileged whole-data export for a signed-package migration.
 *
 * Only callers holding android.permission.DUMP (ADB shell, system) can start
 * it. The archive is written inside this app's external-files directory,
 * where the maintenance importer can retrieve it after the new package is
 * installed. The source app never uploads the plaintext backup.
 */
class MaintenanceExportActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val relative = intent.getStringExtra(EXTRA_PATH).orEmpty().ifBlank { DEFAULT_PATH }
        thread(name = "trine-maintenance-export") {
            val message = runCatching {
                val root = requireNotNull(getExternalFilesDir(null)) { "external files unavailable" }.canonicalFile
                val target = File(root, relative).canonicalFile
                require(target.path.startsWith(root.path + File.separator)) { "export path escapes app directory" }
                target.parentFile?.mkdirs()
                val manifest = target.outputStream().use { BackupEngine.create(this).export(it) }
                "已导出 ${manifest.entries.size} 项：${target.absolutePath}"
            }.getOrElse { "导出失败：${it.message ?: it.javaClass.simpleName}" }
            runOnUiThread {
                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                finish()
            }
        }
    }

    private companion object {
        const val EXTRA_PATH = "path"
        const val DEFAULT_PATH = "migration/trine-pre-rebrand.zip"
    }
}
