package com.clashflux.android.core

import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/**
 * Unified atomic file persistence utilities shared by `core` and `data` layers.
 *
 * All write/copy/replace operations stage into a unique sibling `.tmp` file, move it into place
 * with [StandardCopyOption.ATOMIC_MOVE] (falling back to [StandardCopyOption.REPLACE_EXISTING] on
 * filesystems where atomic move is unsupported), and clean up any leftover temp file in `finally`.
 */
object AtomicFileOps {
    /**
     * 流式文件拷贝的默认缓冲区大小（64 KiB），用于降低大文件写入时的系统调用开销。
     */
    const val DEFAULT_COPY_BUFFER_SIZE = 64 * 1024

    fun moveAtomicOrReplace(
        source: File,
        target: File,
    ) {
        val parent = target.parentFile ?: target.absoluteFile.parentFile
        parent?.mkdirs()
        try {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
    }

    fun writeTextAtomic(
        target: File,
        content: String,
    ) {
        val parent = target.parentFile ?: target.absoluteFile.parentFile
        parent?.mkdirs()
        val tmp = File(parent, "${target.name}.${UUID.randomUUID()}.tmp")
        try {
            tmp.writeText(content)
            moveAtomicOrReplace(tmp, target)
        } finally {
            if (tmp.exists()) {
                runCatching { tmp.delete() }
            }
        }
    }

    /**
     * Copies [input] into a sibling temp file and atomically replaces [target].
     * When [requireNonEmpty] is true and the staged file is empty, returns `false` without
     * modifying [target].
     */
    fun copyStreamAtomic(
        input: InputStream,
        target: File,
        requireNonEmpty: Boolean = false,
        bufferSize: Int = DEFAULT_COPY_BUFFER_SIZE,
    ): Boolean {
        require(bufferSize > 0) { "bufferSize 必须为正整数: $bufferSize" }
        val parent = target.parentFile ?: target.absoluteFile.parentFile
        parent?.mkdirs()
        val tmp = File(parent, "${target.name}.${UUID.randomUUID()}.tmp")
        return try {
            FileOutputStream(tmp).use { output ->
                input.copyTo(output, bufferSize)
            }
            if (requireNonEmpty && (!tmp.exists() || tmp.length() == 0L)) {
                return false
            }
            moveAtomicOrReplace(tmp, target)
            true
        } finally {
            if (tmp.exists()) {
                runCatching { tmp.delete() }
            }
        }
    }

    /**
     * Copies [source] into a sibling temp file and atomically replaces [target].
     */
    fun copyFileAtomic(
        source: File,
        target: File,
        requireNonEmpty: Boolean = false,
        bufferSize: Int = DEFAULT_COPY_BUFFER_SIZE,
    ): Boolean =
        source.inputStream().use { input ->
            copyStreamAtomic(
                input = input,
                target = target,
                requireNonEmpty = requireNonEmpty,
                bufferSize = bufferSize,
            )
        }
}
