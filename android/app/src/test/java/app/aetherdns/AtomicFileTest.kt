package app.aetherdns

import app.aetherdns.data.AtomicFile
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AtomicFileTest {
    @Test
    fun writesReplaceContentAndLeaveNoTempFiles() {
        val dir = Files.createTempDirectory("aetherdns-atomic").toFile()
        try {
            val target = File(dir, "resolvers.json")
            AtomicFile.write(target, "first".toByteArray())
            assertContentEquals("first".toByteArray(), target.readBytes())
            AtomicFile.write(target, "second".toByteArray())
            assertContentEquals("second".toByteArray(), target.readBytes())
            val leftovers = dir.listFiles().orEmpty().filter { it.name.contains(".tmp-") }
            assertTrue(leftovers.isEmpty(), "temp files left: $leftovers")
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun createsMissingParentDirectory() {
        val dir = Files.createTempDirectory("aetherdns-atomic-parent").toFile()
        try {
            val target = File(File(dir, "nested/deeper"), "file.bin")
            AtomicFile.write(target, byteArrayOf(1, 2, 3))
            assertEquals(3, target.length())
        } finally {
            dir.deleteRecursively()
        }
    }
}
