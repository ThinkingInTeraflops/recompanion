package com.recompanion.app.catalog

import java.text.Normalizer

// Pure Kotlin (no Android imports) so it runs in unit tests.

/** How the folder scan recognises the user's own copy of the game a port needs. */
data class MatchRule(
    /** File types the game usually comes in, lower case, no dot. */
    val extensions: List<String> = emptyList(),
    /** Groups of words; a file matches when every word of any one group is in its name. */
    val keywords: List<List<String>> = emptyList(),
    /** Exact file names, lower case (for PC games with fixed data-file names). */
    val files: List<String> = emptyList(),
    /** SHA-1 checksums of the exact game versions the port accepts, lower case hex. */
    val sha1: List<String> = emptyList(),
) {
    val isEmpty: Boolean get() = keywords.isEmpty() && files.isEmpty() && sha1.isEmpty()
}

/** One port a scanned file could be used with. [exact] means the checksum matched, not just the name. */
data class PortMatch(val entryId: String, val exact: Boolean)

object GameMatcher {
    /** Lower-case words of a file name with accents, punctuation and the extension removed. */
    fun tokens(fileName: String): List<String> {
        val base = fileName.substringBeforeLast('.', fileName)
        val plain = Normalizer.normalize(base, Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
        return plain.lowercase().split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }
    }

    fun extension(fileName: String): String = fileName.substringAfterLast('.', "").lowercase()

    private fun hasWord(word: String, tokens: List<String>, joined: String): Boolean =
        word in tokens || (word.length >= 5 && joined.contains(word))

    /** True when the file's name and type fit the rule. Checksums are checked separately. */
    fun nameMatches(fileName: String, rule: MatchRule): Boolean {
        if (fileName.lowercase() in rule.files) return true
        if (rule.keywords.isEmpty() || extension(fileName) !in rule.extensions) return false
        val tokens = tokens(fileName)
        val joined = tokens.joinToString("")
        return rule.keywords.any { group -> group.isNotEmpty() && group.all { hasWord(it, tokens, joined) } }
    }

    /** True when it is worth computing this file's checksum for the rule. */
    fun wantsChecksum(fileName: String, rule: MatchRule): Boolean =
        rule.sha1.isNotEmpty() && extension(fileName) in rule.extensions

    /**
     * Ports this file could be used with. [sha1] is the file's checksum when one was computed.
     * A checksum match is exact; when a port lists checksums and the file's is different,
     * a name match is still reported, as a possible (probably wrong-version) match.
     */
    fun match(fileName: String, sha1: String?, rules: Map<String, MatchRule>): List<PortMatch> {
        val out = ArrayList<PortMatch>()
        for ((id, rule) in rules) {
            when {
                sha1 != null && sha1.lowercase() in rule.sha1 -> out += PortMatch(id, exact = true)
                nameMatches(fileName, rule) -> out += PortMatch(id, exact = false)
            }
        }
        return out.sortedByDescending { it.exact }
    }

    /** Every file type any rule cares about, to skip unrelated files quickly. */
    fun interestingExtensions(rules: Collection<MatchRule>): Set<String> = rules.flatMap { it.extensions }.toSet()

    fun interestingFileNames(rules: Collection<MatchRule>): Set<String> = rules.flatMap { it.files }.toSet()
}
