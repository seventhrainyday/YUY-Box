package com.yuybox.app.system

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Cross-process readers must observe either the old state or a complete replacement. */
internal object RestoreStateFiles {
    /** Stop cleanup must attempt every fence even when one persistence operation fails. */
    fun persistAll(vararg operations: () -> Unit, onFailure: (Exception) -> Unit): Boolean {
        var saved = true
        for (operation in operations) {
            try { operation() } catch (failure: Exception) {
                saved = false
                onFailure(failure)
            }
        }
        return saved
    }

    fun write(target: File, text: String) {
        val directory = target.absoluteFile.parentFile!!
        check(directory.isDirectory || directory.mkdirs()) { "Cannot create restore state directory" }
        val temporary = File.createTempFile(target.name + ".tmp-", null, directory)
        try {
            FileOutputStream(temporary).use { stream ->
                stream.write(text.toByteArray(Charsets.UTF_8))
                stream.fd.sync()
            }
            // No delete/copy fallback: failure must preserve the last complete state and propagate.
            Files.move(temporary.toPath(), target.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temporary.delete()
        }
    }
}
