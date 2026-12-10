package com.recompanion.app.core

import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

// Pure-JVM port of nsp-extract.js: no Android imports here, so it runs in unit tests.

/** A problem the user can act on; the message is shown as-is. */
class NspException(message: String) : Exception(message)

class ExtractionCancelled : Exception("Cancelled")

/** Random access to the NSP. Must return exactly [len] bytes or throw. */
interface RandomSource {
    fun read(pos: Long, len: Int): ByteArray
}

/** Where extracted files go. Paths are relative and use '/'. */
interface OutputSink {
    fun makeDir(path: String)
    fun createFile(path: String): OutputStream
}

class FileSink(private val root: File) : OutputSink {
    override fun makeDir(path: String) {
        val dir = File(root, path)
        if (!dir.isDirectory && !dir.mkdirs()) throw NspException("Could not create the folder $path.")
    }

    override fun createFile(path: String): OutputStream {
        val file = File(root, path)
        file.parentFile?.mkdirs()
        return file.outputStream()
    }
}

fun interface SectionReader {
    fun read(offset: Long, len: Int): ByteArray
}

class ExtractOptions(val exefs: Boolean = true, val romfs: Boolean = true, val logo: Boolean = false)

class FileJob internal constructor(
    internal val reader: SectionReader,
    internal val offset: Long,
    val size: Long,
    val path: String,
)

/** Everything that will be written, known before any data is copied. */
class ExtractionPlan internal constructor(
    val dirs: List<String>,
    val jobs: List<FileJob>,
    /** Things the user should know, e.g. a section that had to be skipped. */
    val notes: List<String>,
) {
    val totalBytes: Long = jobs.sumOf { it.size }
    val fileCount: Int get() = jobs.size
}

class KeySet private constructor(private val keys: Map<String, ByteArray>) {
    val count: Int get() = keys.size

    fun has(name: String): Boolean = keys.containsKey(name)

    fun need(name: String): ByteArray = keys[name]
        ?: throw NspException("The key \"$name\" is missing from your keys file. Re-dump your keys on current firmware.")

    companion object {
        private val LINE = Regex("""^\s*([A-Za-z0-9_]+)\s*=\s*([0-9A-Fa-f]+)\s*$""")

        fun parse(text: String): KeySet {
            val map = HashMap<String, ByteArray>()
            for (line in text.lineSequence()) {
                val m = LINE.matchEntire(line) ?: continue
                val hex = m.groupValues[2]
                if (hex.length % 2 != 0) continue
                map[m.groupValues[1].lowercase()] =
                    ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
            }
            return KeySet(map)
        }
    }
}

object Crypto {
    fun ecb(key: ByteArray, data: ByteArray, encrypt: Boolean): ByteArray {
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))
        return cipher.doFinal(data)
    }

    fun ctr(key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(data)
    }

    /** AES-XTS with Nintendo's big-endian sector tweak (standard XTS differs). */
    fun xts(key: ByteArray, data: ByteArray, startSector: Long, encrypt: Boolean, sectorSize: Int = 0x200): ByteArray {
        val k1 = key.copyOfRange(0, 16)
        val k2 = key.copyOfRange(16, 32)
        val out = ByteArray(data.size)
        var sector = startSector
        var off = 0
        while (off < data.size) {
            val sn = ByteArray(16)
            ByteBuffer.wrap(sn).putLong(8, sector)
            var t = ecb(k2, sn, true)
            val tweak = ByteArray(sectorSize)
            var b = 0
            while (b < sectorSize) {
                t.copyInto(tweak, b)
                val next = ByteArray(16)
                var carry = 0
                for (i in 0 until 16) {
                    val v = ((t[i].toInt() and 0xff) shl 1) or carry
                    next[i] = v.toByte()
                    carry = v ushr 8
                }
                if (carry != 0) next[0] = (next[0].toInt() xor 0x87).toByte()
                t = next
                b += 16
            }
            val chunk = data.copyOfRange(off, off + sectorSize)
            for (i in chunk.indices) chunk[i] = (chunk[i].toInt() xor tweak[i].toInt()).toByte()
            val mid = ecb(k1, chunk, encrypt)
            for (i in mid.indices) out[off + i] = (mid[i].toInt() xor tweak[i].toInt()).toByte()
            off += sectorSize
            sector++
        }
        return out
    }
}

/** Keeps extracted names inside the output folder and legal on Android storage. */
fun safeName(name: String): String {
    val cleaned = name.replace(Regex("""[\\/:*?"<>|\x00-\x1f]"""), "_")
    return if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") "_" else cleaned
}

private const val NONE = 0xFFFFFFFFL
private const val CHUNK = 1 shl 20
private const val MAX_TABLE = 512L * 1024 * 1024
private const val MAX_FILES = 2_000_000

private fun ByteArray.u8(o: Int): Int = this[o].toInt() and 0xff
private fun ByteArray.u16(o: Int): Int = u8(o) or (u8(o + 1) shl 8)
private fun ByteArray.u32(o: Int): Long =
    ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).getInt(o).toLong() and 0xFFFFFFFFL
private fun ByteArray.u64(o: Int): Long = ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).getLong(o)
private fun ByteArray.ascii(o: Int, len: Int): String = String(this, o, len, Charsets.ISO_8859_1)
private fun ByteArray.hex(from: Int, to: Int): String =
    (from until to).joinToString("") { "%02x".format(u8(it)) }

private fun ByteArray.cstr(o: Int): String {
    var end = o
    while (end < size && this[end].toInt() != 0) end++
    return String(this, o, end - o, Charsets.UTF_8)
}

private fun tableSize(value: Long): Int {
    if (value < 0 || value > MAX_TABLE) throw NspException("the file table has an impossible size.")
    return value.toInt()
}

private class PfsEntry(val name: String, val offset: Long, val size: Long)

private fun parsePfs0(reader: SectionReader, base: Long): List<PfsEntry> {
    val h = reader.read(base, 0x10)
    if (h.ascii(0, 4) != "PFS0") throw NspException("not a PFS0 partition.")
    val count = h.u32(4)
    val strSize = h.u32(8)
    val tableLen = tableSize(count * 0x18 + strSize)
    val table = reader.read(base + 0x10, tableLen)
    val dataStart = base + 0x10 + tableLen
    val names = (count * 0x18).toInt()
    return (0 until count.toInt()).map { i ->
        val e = i * 0x18
        PfsEntry(table.cstr(names + table.u32(e + 0x10).toInt()), dataStart + table.u64(e), table.u64(e + 8))
    }
}

private fun listPfs0(reader: SectionReader, base: Long, root: String, dirs: MutableList<String>, jobs: MutableList<FileJob>) {
    val entries = parsePfs0(reader, base)
    dirs += root
    for (e in entries) jobs += FileJob(reader, e.offset, e.size, "$root/${safeName(e.name)}")
}

private fun listRomfs(reader: SectionReader, base: Long, root: String, dirs: MutableList<String>, jobs: MutableList<FileJob>) {
    val h = reader.read(base, 0x50)
    if (h.u64(0) != 0x50L) throw NspException("not a RomFS image.")
    val dirTable = reader.read(base + h.u64(0x18), tableSize(h.u64(0x20)))
    val fileTable = reader.read(base + h.u64(0x38), tableSize(h.u64(0x40)))
    val dataOff = base + h.u64(0x48)
    val stack = ArrayDeque<Pair<Int, String>>()
    stack.addLast(0 to root)
    while (stack.isNotEmpty()) {
        val (off, dir) = stack.removeLast()
        dirs += dir
        var f = dirTable.u32(off + 0xC)
        while (f != NONE) {
            val fo = f.toInt()
            val nameLen = fileTable.u32(fo + 0x1C).toInt()
            val name = String(fileTable, fo + 0x20, nameLen, Charsets.UTF_8)
            jobs += FileJob(reader, dataOff + fileTable.u64(fo + 8), fileTable.u64(fo + 0x10), "$dir/${safeName(name)}")
            if (jobs.size > MAX_FILES) throw NspException("the file table is corrupt.")
            f = fileTable.u32(fo + 4)
        }
        var c = dirTable.u32(off + 8)
        while (c != NONE) {
            val co = c.toInt()
            val nameLen = dirTable.u32(co + 0x14).toInt()
            val name = String(dirTable, co + 0x18, nameLen, Charsets.UTF_8)
            stack.addLast(co to "$dir/${safeName(name)}")
            if (stack.size + dirs.size > MAX_FILES) throw NspException("the folder table is corrupt.")
            c = dirTable.u32(co + 4)
        }
    }
}

private class Ticket(val rightsId: String, val encKey: ByteArray, val personalized: Boolean)

private val SIG_SIZES = mapOf(
    0x10000L to 0x23C, 0x10001L to 0x13C, 0x10002L to 0x7C,
    0x10003L to 0x23C, 0x10004L to 0x13C, 0x10005L to 0x7C,
)

private fun parseTicket(buf: ByteArray): Ticket? {
    if (buf.size < 4) return null
    val sig = SIG_SIZES[buf.u32(0)] ?: return null
    val body = 4 + sig
    if (buf.size < body + 0x170) return null
    return Ticket(
        rightsId = buf.hex(body + 0x160, body + 0x170),
        encKey = buf.copyOfRange(body + 0x40, body + 0x50),
        personalized = buf.u8(body + 0x141) != 0,
    )
}

private class Section(
    val index: Int,
    val fsType: Int,
    val dataOffset: Long,
    val unsupported: String?,
    val reader: SectionReader,
)

private class Nca(val contentType: Int, val titleId: String, val sections: List<Section>)

class NspExtractor(private val source: RandomSource, private val keys: KeySet) {

    /** Reads the file tables and works out what would be written. Writes nothing. */
    fun plan(options: ExtractOptions = ExtractOptions()): ExtractionPlan {
        val whole = SectionReader { off, len -> source.read(off, len) }
        val entries = try {
            parsePfs0(whole, 0)
        } catch (e: NspException) {
            throw NspException("This doesn't look like an NSP file.")
        }
        if (entries.any { it.name.endsWith(".ncz", ignoreCase = true) }) {
            throw NspException("This is a compressed NSZ. Decompress it back to an NSP first.")
        }

        val tickets = HashMap<String, Ticket>()
        for (e in entries) {
            if (e.name.endsWith(".tik", ignoreCase = true) && e.size in 4..0x10000) {
                parseTicket(source.read(e.offset, e.size.toInt()))?.let { tickets[it.rightsId] = it }
            }
        }

        val programs = entries
            .filter { it.name.endsWith(".nca", ignoreCase = true) }
            .map { openNca(it.offset, tickets) }
            .filter { it.contentType == 0 }
        if (programs.isEmpty()) {
            throw NspException("There is no game program inside this NSP. DLC-only NSPs have nothing to extract.")
        }

        val dirs = ArrayList<String>()
        val jobs = ArrayList<FileJob>()
        val notes = ArrayList<String>()
        for (nca in programs) {
            val prefix = if (programs.size > 1) "${nca.titleId}/" else ""
            if (prefix.isNotEmpty()) dirs += nca.titleId
            for (sec in nca.sections) {
                val name = when (sec.index) {
                    0 -> "exefs"
                    1 -> "romfs"
                    2 -> "logo"
                    else -> continue
                }
                val wanted = when (name) {
                    "exefs" -> options.exefs
                    "romfs" -> options.romfs
                    else -> options.logo
                }
                if (!wanted) continue
                if (sec.unsupported != null) {
                    notes += "The $name was skipped: ${sec.unsupported}"
                    continue
                }
                try {
                    if (sec.fsType == 1) listPfs0(sec.reader, sec.dataOffset, prefix + name, dirs, jobs)
                    else listRomfs(sec.reader, sec.dataOffset, prefix + name, dirs, jobs)
                } catch (e: NspException) {
                    throw NspException("Could not read the $name: ${e.message} This usually means a key is wrong or outdated for this game.")
                } catch (e: RuntimeException) {
                    throw NspException("Could not read the $name. This usually means a key is wrong or outdated for this game.")
                }
            }
        }
        return ExtractionPlan(dirs, jobs, notes)
    }

    /** Decrypts and writes every file in [plan]. Throws [ExtractionCancelled] if [isCancelled] turns true. */
    fun extract(
        plan: ExtractionPlan,
        sink: OutputSink,
        onProgress: (done: Long, total: Long) -> Unit = { _, _ -> },
        isCancelled: () -> Boolean = { false },
    ) {
        val total = plan.totalBytes
        var done = 0L
        onProgress(0, total)
        for (dir in plan.dirs) sink.makeDir(dir)
        for (job in plan.jobs) {
            if (isCancelled()) throw ExtractionCancelled()
            sink.createFile(job.path).use { out ->
                var pos = 0L
                while (pos < job.size) {
                    if (isCancelled()) throw ExtractionCancelled()
                    val n = minOf(CHUNK.toLong(), job.size - pos).toInt()
                    out.write(job.reader.read(job.offset + pos, n))
                    pos += n
                    done += n
                    onProgress(done, total)
                }
            }
        }
        onProgress(done, total)
    }

    private fun openNca(base: Long, tickets: Map<String, Ticket>): Nca {
        val hdr = Crypto.xts(keys.need("header_key"), source.read(base, 0xC00), 0, false)
        val magic = hdr.ascii(0x200, 4)
        if (magic != "NCA3") {
            if (magic == "NCA2" || magic == "NCA0") throw NspException("This NSP uses the old $magic format, which is not supported.")
            throw NspException("The game could not be decrypted. The header_key in your keys file is wrong.")
        }
        val keyGen = maxOf(hdr.u8(0x206), hdr.u8(0x220))
        val mkey = "%02x".format(if (keyGen > 0) keyGen - 1 else 0)
        val rightsId = hdr.copyOfRange(0x230, 0x240)
        val keyKind = hdr.u8(0x207)

        val sectionKey: ByteArray by lazy {
            if (rightsId.any { it.toInt() != 0 }) {
                val id = rightsId.hex(0, 16)
                val ticket = tickets[id] ?: throw NspException("The NSP has no ticket for this game (rights id $id).")
                if (ticket.personalized) {
                    throw NspException("The ticket is tied to one console. Re-dump the game with the option to remove console-specific data.")
                }
                Crypto.ecb(keys.need("titlekek_$mkey"), ticket.encKey, false)
            } else {
                val kind = listOf("application", "ocean", "system").getOrElse(keyKind) { "application" }
                Crypto.ecb(keys.need("key_area_key_${kind}_$mkey"), hdr.copyOfRange(0x300, 0x340), false)
                    .copyOfRange(0x20, 0x30)
            }
        }

        val sections = ArrayList<Section>()
        for (i in 0 until 4) {
            val start = hdr.u32(0x240 + i * 0x10) * 0x200
            val end = hdr.u32(0x244 + i * 0x10) * 0x200
            if (end <= start) continue
            val fh = hdr.copyOfRange(0x400 + i * 0x200, 0x600 + i * 0x200)
            val fsType = fh.u8(2)
            val hashType = fh.u8(3)
            val encType = fh.u8(4)
            val ctrHi = fh.copyOfRange(0x140, 0x148).reversedArray()

            val unsupported = when {
                encType == 4 || encType == 6 || fh.u64(0x108) != 0L ->
                    "this is an update patch, which only works layered on the base game."
                fh.u16(0x170) != 0 -> "it uses sparse storage, which is not supported yet."
                fh.u64(0x180) != 0L -> "it uses NCA compression, which is not supported yet."
                encType != 1 && encType != 3 && encType != 5 -> "it uses an unsupported encryption type ($encType)."
                else -> null
            }

            val dataOffset = when (hashType) {
                2, 5 -> fh.u64(0x40)   // HierarchicalSha256 -> PFS0
                3, 6 -> fh.u64(0x90)   // IVFC level 6 -> RomFS
                else -> 0L
            }

            val reader = SectionReader { off, len ->
                if (encType == 1) {
                    source.read(base + start + off, len)
                } else {
                    val abs = start + off
                    val aligned = abs - (abs % 16)
                    val pad = (abs - aligned).toInt()
                    val n = minOf((pad + len).toLong(), end - aligned).toInt()
                    if (n < pad + len) throw NspException("a file runs past the end of its section.")
                    val iv = ByteArray(16)
                    ctrHi.copyInto(iv)
                    ByteBuffer.wrap(iv).putLong(8, aligned / 16)
                    val plain = Crypto.ctr(sectionKey, iv, source.read(base + aligned, n))
                    if (pad == 0 && plain.size == len) plain else plain.copyOfRange(pad, pad + len)
                }
            }
            sections += Section(i, fsType, dataOffset, unsupported, reader)
        }
        return Nca(hdr.u8(0x205), "%016x".format(hdr.u64(0x210)), sections)
    }
}
