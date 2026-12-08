package com.wangzan101.mika.core.agent

import com.wangzan101.mika.core.model.ModelError
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.prompt.Prompts
import kotlinx.coroutines.CancellationException

internal class PreparedAttachments(val task: String, val images: List<Part>)

private val IMAGE_SUFFIXES = setOf("png", "jpg", "jpeg", "webp")

/**
 * Turn the attachment lines copied by the chat into authoritative task context. Codex-style chat treats
 * the files sent with a message as part of that message, not as a clue to search the device. When the main
 * model cannot see images, the configured vision model pre-reads them once before the agent starts, so a
 * photo question does not degrade into a gallery or whole-filesystem search.
 */
internal suspend fun AgentLoop.prepareAttachments(raw: String): PreparedAttachments {
    val files = AttachmentLines.parse(raw).files
    if (files.isEmpty()) return PreparedAttachments(raw, emptyList())

    val readable = files.mapNotNull { (path, size) ->
        if (path.substringAfterLast('.', "").lowercase() !in IMAGE_SUFFIXES) null
        else tools.attachmentImage(path)?.let { Triple(path, size, it) }
    }
    val vision = tools.vision
    val images = if (tools.seesImages) readable.map { tools.modelImage(it.third.bytes, null) } else emptyList()
    val visionRead = if (!tools.seesImages && vision != null && readable.isNotEmpty()) {
        runCatching {
            vision.ask(Prompts.role("attachment_preflight"), visionQuestion(readable.map { it.first }), readable.map { it.third.bytes })
        }.getOrElse { e ->
            if (e is CancellationException) throw e
            if (e is ModelError) "" else ""
        }
    } else ""

    val context = buildString {
        append("\n\n[Trine attachment context - authoritative]\n")
        append("The user attached the following files to THIS message. They are already staged in the current task workspace. ")
        append("Use these exact paths as the attachments. Do not search the phone gallery, /sdcard, mounted storage, or the whole filesystem to find a user attachment; do not ask the user to send it again.\n")
        files.forEachIndexed { index, (path, size) ->
            append("${index + 1}. $path ($size)\n")
        }
        if (tools.seesImages && images.isNotEmpty()) {
            append("The attached image bytes are included with this task message in the same order as their image paths above. Inspect them directly.\n")
        } else if (readable.isNotEmpty() && vision != null) {
            if (visionRead.isNotBlank()) {
                append("\nVision pre-read (images in the same order as their paths above):\n")
                append(visionRead.trim().take(8_000))
                append('\n')
            } else {
                append("The image files are present at the paths above. If visual detail is still needed, call view_image on the exact path; do not search elsewhere.\n")
            }
        } else if (readable.isNotEmpty()) {
            append("The image files are present at the paths above. Use the exact path when the task needs the image; do not search elsewhere.\n")
        }
    }
    return PreparedAttachments(raw + context, images)
}

private fun visionQuestion(paths: List<String>): String = buildString {
    append("These are user chat attachments. The images are provided in this exact order:\n")
    paths.forEachIndexed { i, path -> append("${i + 1}. $path\n") }
    append("\nFor each image, return a numbered factual description under the same number. ")
    append("Include the main subject, important objects, layout, colours, and all visible text that could matter for the user's request. ")
    append("Do not give advice and do not guess details that are not visible.")
}
