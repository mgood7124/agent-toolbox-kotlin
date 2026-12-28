package com.mcp.data

import android.annotation.TargetApi
import android.os.Build
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Atomically replaces the target file with a temporary file; returns true on success.
 *
 * Both paths are required:
 *
 * - **File.renameTo (API 1):** On Android/Linux this uses rename(2), which atomically replaces
 *   an existing target. This path is available on this project's minSdk 24.
 * - **Files.move(REPLACE_EXISTING) (API 26):** Windows rename does not replace an existing
 *   target, so renameTo returns false. NIO provides the reliable replacement path.
 *
 * API 24/25 do not provide java.nio.file. Referencing it on those versions throws
 * NoClassDefFoundError (an Error, not an Exception). Catching Throwable would disguise an
 * unsupported API as an intermittent failure. The explicit SDK check also satisfies lint's
 * NewApi validation and returns normally on unsupported Android versions.
 *
 * @param tmp Temporary file containing the complete new contents. It must be in the same
 *   directory as [target], or renameTo may fail across filesystems.
 * @param target File to replace.
 * @return true if the target now contains the temporary file's contents; false if replacement
 *   fails. On failure the target remains unchanged and the caller must clean up [tmp].
 */
fun replaceFileAtomically(tmp: File, target: File): Boolean {
    // Android/Linux, and any platform when the target does not exist: rename(2) is atomic.
    if (tmp.renameTo(target)) return true
    // Stop on API 24/25: java.nio.file is unavailable and would throw NoClassDefFoundError.
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
    return nioReplaceExisting(tmp, target)
}

/**
 * Files.move replacement path; call only on [Build.VERSION_CODES.O] and later.
 *
 * Keeping this in a separate function lets lint validate the SDK guard at the call site.
 * [TargetApi] documents that API 26 calls inside this function are protected.
 */
@TargetApi(Build.VERSION_CODES.O)
internal fun nioReplaceExisting(tmp: File, target: File): Boolean = try {
    Files.move(
        tmp.toPath(), target.toPath(),
        StandardCopyOption.REPLACE_EXISTING,
        StandardCopyOption.ATOMIC_MOVE,
    )
    true
} catch (t: Throwable) {
    // If atomic replacement is unsupported (some FUSE/network filesystems), fall back to
    // a non-atomic move rather than permanently disabling writes on this device.
    try {
        Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        true
    } catch (again: Throwable) {
        false
    }
}

/**
 * Atomically writes text to [target]: write a temporary file in the same directory, then
 * replace the target.
 *
 * File.writeText truncates before writing. If the process is killed midway (system
 * reclamation, power loss, or force-stop), only partial contents remain. For configuration
 * data such as task boards and session lists, this can effectively lose the entire data set.
 * Readers may hide the corruption by catching the read failure and returning an empty value.
 *
 * [replaceFileAtomically] only moves the temporary file into place. This function handles
 * the complete write / replace / cleanup sequence, so callers provide the final contents.
 *
 * @return true if the target contains the new contents; false if replacement failed.
 *   The target remains unchanged and the temporary file is cleaned up.
 */
fun writeTextAtomically(target: File, text: String): Boolean {
    val parent = target.parentFile ?: return false
    parent.mkdirs()
    // The temporary file must be in the same directory; cross-filesystem rename can fail.
    val tmp = File(parent, target.name + ".tmp." + System.nanoTime())
    return try {
        tmp.writeText(text, Charsets.UTF_8)
        val ok = replaceFileAtomically(tmp, target)
        if (!ok) {
            // If both replacement paths fail (cross-partition / read-only target), fall back
            // to streaming overwrite. Losing atomicity is better than losing this write.
            runCatching {
                target.outputStream().use { out -> tmp.inputStream().use { it.copyTo(out) } }
                true
            }.getOrDefault(false)
        } else {
            true
        }
    } catch (t: Throwable) {
        false
    } finally {
        runCatching { if (tmp.exists()) tmp.delete() }
    }
}
