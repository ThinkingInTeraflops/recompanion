package com.recompanion.app.catalog

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GameMatcherTest {
    private val n64 = listOf("z64", "n64", "v64")
    private val rules = mapOf(
        "shipwright" to MatchRule(extensions = n64, keywords = listOf(listOf("ocarina")), sha1 = listOf("abc123")),
        "ghostship" to MatchRule(extensions = n64, keywords = listOf(listOf("super", "mario", "64"))),
        "spaghettikart" to MatchRule(extensions = n64, keywords = listOf(listOf("mario", "kart"))),
        "kartpad" to MatchRule(extensions = listOf("iso", "wbfs"), keywords = listOf(listOf("mario", "kart"))),
        "starship" to MatchRule(extensions = n64, keywords = listOf(listOf("star", "fox"), listOf("starfox"))),
        "gen1" to MatchRule(extensions = listOf("gb"), keywords = listOf(listOf("pokemon", "red"))),
        "devilutionx" to MatchRule(files = listOf("diabdat.mpq")),
    )

    private fun ids(name: String, sha1: String? = null) = GameMatcher.match(name, sha1, rules).map { it.entryId }

    @Test
    fun matchesByNameAndFileType() {
        assertEquals(listOf("shipwright"), ids("Legend of Zelda, The - Ocarina of Time (USA) (Rev 2).z64"))
        assertEquals(listOf("ghostship"), ids("Super Mario 64 (USA).z64"))
        assertEquals(listOf("starship"), ids("StarFox64.n64"))
        assertEquals(listOf("starship"), ids("Star Fox 64 (USA) (Rev 1).z64"))
    }

    @Test
    fun fileTypeSeparatesPortsOfSimilarlyNamedGames() {
        assertEquals(listOf("spaghettikart"), ids("Mario Kart 64 (USA).z64"))
        assertEquals(listOf("kartpad"), ids("Mario Kart Wii (USA).wbfs"))
    }

    @Test
    fun ignoresWrongFileTypesAndUnrelatedNames() {
        assertTrue(ids("Ocarina of Time soundtrack.mp3").isEmpty())
        assertTrue(ids("Super Mario World (USA).z64").isEmpty())
        // "64" must be its own word, not part of another number.
        assertTrue(ids("Super Mario 1964 hack.z64").isEmpty())
    }

    @Test
    fun handlesAccentsAndExactFileNames() {
        assertEquals(listOf("gen1"), ids("Pokémon - Red Version (USA, Europe).gb"))
        assertEquals(listOf("devilutionx"), ids("DIABDAT.MPQ"))
    }

    @Test
    fun checksumMatchIsExactAndWinsOverAName() {
        val byHash = GameMatcher.match("renamed-file.z64", "ABC123", rules)
        assertEquals(listOf(PortMatch("shipwright", exact = true)), byHash)

        // Right name, different checksum: still reported, but not as exact.
        val byName = GameMatcher.match("Ocarina of Time (Europe).z64", "ffff", rules)
        assertEquals(listOf(PortMatch("shipwright", exact = false)), byName)
    }

    @Test
    fun onlyChecksumsFilesAPortCouldUse() {
        assertTrue(GameMatcher.wantsChecksum("anything.z64", rules.getValue("shipwright")))
        assertFalse(GameMatcher.wantsChecksum("anything.iso", rules.getValue("shipwright")))
        assertFalse(GameMatcher.wantsChecksum("anything.z64", rules.getValue("ghostship")))
    }
}
