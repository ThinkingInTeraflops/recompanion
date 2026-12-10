package com.recompanion.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.security.MessageDigest

/**
 * Extracts the fake NSPs in src/test/resources (random data, random keys, made by
 * "node test/selftest.js --make-fixtures") and checks every file's SHA-256.
 */
class NspExtractorTest {

    private fun resource(name: String): File =
        File(checkNotNull(javaClass.classLoader?.getResource(name)) { "missing test resource $name" }.toURI())

    private fun sha256(file: File): String =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun source(raf: RandomAccessFile) = object : RandomSource {
        override fun read(pos: Long, len: Int): ByteArray {
            if (pos + len > raf.length()) throw NspException("The NSP ends too early.")
            val buf = ByteArray(len)
            raf.seek(pos)
            raf.readFully(buf)
            return buf
        }
    }

    private fun roundTrip(prefix: String) {
        val keys = KeySet.parse(resource("$prefix.keys").readText())
        val out = Files.createTempDirectory("nsptest").toFile()
        try {
            RandomAccessFile(resource("$prefix.nsp"), "r").use { raf ->
                val extractor = NspExtractor(source(raf), keys)
                val plan = extractor.plan()
                var last = -1L
                extractor.extract(plan, FileSink(out), onProgress = { done, _ -> last = done })
                assertEquals("progress reaches the planned total", plan.totalBytes, last)

                val expected = resource("$prefix.txt").readLines().filter { it.isNotBlank() }
                assertEquals(expected.size, plan.fileCount)
                for (line in expected) {
                    val (hash, path) = line.split("  ", limit = 2)
                    val file = File(out, path)
                    assertTrue("$path was extracted", file.isFile)
                    assertEquals(path, hash, sha256(file))
                }
            }
        } finally {
            out.deleteRecursively()
        }
    }

    @Test
    fun extractsTitleKeyNsp() = roundTrip("titlekey")

    @Test
    fun extractsStandardCryptoNsp() = roundTrip("standard")

    @Test
    fun romfsOnlySkipsExefs() {
        val keys = KeySet.parse(resource("titlekey.keys").readText())
        RandomAccessFile(resource("titlekey.nsp"), "r").use { raf ->
            val plan = NspExtractor(source(raf), keys).plan(ExtractOptions(exefs = false, romfs = true))
            assertTrue(plan.jobs.isNotEmpty())
            assertTrue(plan.jobs.all { it.path.startsWith("romfs/") })
        }
    }

    @Test
    fun wrongKeysFailWithAClearMessage() {
        // Keys from the other fixture: header_key will not match.
        val keys = KeySet.parse(resource("standard.keys").readText())
        RandomAccessFile(resource("titlekey.nsp"), "r").use { raf ->
            val error = assertThrows(NspException::class.java) { NspExtractor(source(raf), keys).plan() }
            assertTrue(error.message!!.contains("header_key"))
        }
    }

    @Test
    fun cancellingStopsTheExtraction() {
        val keys = KeySet.parse(resource("titlekey.keys").readText())
        val out = Files.createTempDirectory("nsptest").toFile()
        try {
            RandomAccessFile(resource("titlekey.nsp"), "r").use { raf ->
                val extractor = NspExtractor(source(raf), keys)
                assertThrows(ExtractionCancelled::class.java) {
                    extractor.extract(extractor.plan(), FileSink(out), isCancelled = { true })
                }
            }
        } finally {
            out.deleteRecursively()
        }
    }
}
