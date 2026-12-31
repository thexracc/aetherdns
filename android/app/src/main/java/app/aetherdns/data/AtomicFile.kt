package app.aetherdns.data

import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

/** Atomic same-directory write: temp -> fsync -> rename -> best-effort dir fsync. */
object AtomicFile {
    fun write(file: File, bytes: ByteArray) {
        val parent = file.absoluteFile.parentFile ?: throw IllegalArgumentException("file has no parent: $file")
        if (!parent.isDirectory && !parent.mkdirs()) {
            throw IllegalStateException("cannot create directory: $parent")
        }
        val temp = File(parent, ".${file.name}.tmp-${System.nanoTime()}")
        try {
            FileOutputStream(temp).use { out ->
                out.write(bytes)
                out.flush()
                out.fd.sync()
            }
            try {
                Files.move(
                    temp.toPath(),
                    file.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            if (temp.exists()) temp.delete()
        }
        try {
            FileChannel.open(parent.toPath(), StandardOpenOption.READ).use { channel -> channel.force(true) }
        } catch (_: Exception) {
            // Directory fsync is best-effort on Android filesystems.
        }
    }
}
