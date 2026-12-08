package dev.grey.quire.dictionary

import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.sql.Connection
import java.sql.DriverManager

/** Runs the app's lookup over the bundled dictionary.db with the same SQL. */
class DictionaryTest {
    private class JdbcLexicon(private val db: Connection) : Lexicon {
        override fun senses(word: String) = db.prepareStatement(SENSES_SQL).use { s ->
            s.setString(1, word)
            s.executeQuery().use { r ->
                buildList { while (r.next()) add(SenseRow(r.getString(1), r.getString(2), r.getString(3), r.getString(4))) }
            }
        }

        override fun exceptions(form: String) = db.prepareStatement(EXCEPTIONS_SQL).use { s ->
            s.setString(1, form)
            s.executeQuery().use { r -> buildList { while (r.next()) add(r.getString(1) to r.getString(2)) } }
        }
    }

    companion object {
        private val db = DriverManager.getConnection("jdbc:sqlite:src/main/assets/dictionary.db?open_mode=1")
        private val dictionary = Dictionary(JdbcLexicon(db))

        @JvmStatic
        @AfterClass
        fun close() = db.close()
    }

    private fun lemmas(word: String, pos: PartOfSpeech) =
        dictionary.lookup(word).groups.filter { it.pos == pos }.map { it.lemma }

    @Test
    fun exactWordHasDefinitionsExamplesAndSynonyms() {
        val def = dictionary.lookup("Happy")
        assertEquals("happy", def.word)
        val adjective = def.groups.first { it.pos == PartOfSpeech.Adjective }
        assertEquals("happy", adjective.lemma)
        assertTrue(adjective.senses.first().definition.startsWith("enjoying or showing or marked by joy"))
        assertTrue(adjective.senses.any { it.example != null })
        assertTrue(adjective.senses.any { "felicitous" in it.synonyms })
        assertTrue(adjective.senses.none { "happy" in it.synonyms })
    }

    @Test
    fun normalizesQuotesPossessivesAndAccents() {
        assertEquals("dog", normalizeWord("“Dog’s"))
        assertEquals("dogs", normalizeWord("dogs’"))
        assertEquals("cafe", normalizeWord("Café,"))
        assertEquals(listOf("dog"), lemmas("Dog’s", PartOfSpeech.Noun))
    }

    @Test
    fun irregularFormsUseWordNetExceptions() {
        assertEquals(listOf("go"), lemmas("went", PartOfSpeech.Verb))
        assertTrue("see" in lemmas("saw", PartOfSpeech.Verb))
        assertEquals(listOf("child"), lemmas("children", PartOfSpeech.Noun))
        assertTrue("good" in lemmas("better", PartOfSpeech.Adjective))
        assertEquals(setOf("ax", "axis"), lemmas("axes", PartOfSpeech.Noun).toSet())
    }

    @Test
    fun regularInflectionsReduceToTheirBase() {
        assertEquals(listOf("run"), lemmas("running", PartOfSpeech.Verb))
        assertEquals(listOf("hope"), lemmas("hoping", PartOfSpeech.Verb))
        assertEquals(listOf("hop"), lemmas("hopped", PartOfSpeech.Verb))
        assertEquals(listOf("eat"), lemmas("eating", PartOfSpeech.Verb))
        assertEquals(listOf("end"), lemmas("ended", PartOfSpeech.Verb))
        assertEquals(listOf("carry"), lemmas("carried", PartOfSpeech.Verb))
        assertEquals(listOf("watch"), lemmas("watches", PartOfSpeech.Verb))
        assertEquals(listOf("box"), lemmas("boxes", PartOfSpeech.Noun))
        assertEquals(listOf("city"), lemmas("cities", PartOfSpeech.Noun))
        assertEquals(listOf("big"), lemmas("biggest", PartOfSpeech.Adjective))
        assertEquals(listOf("nice"), lemmas("nicer", PartOfSpeech.Adjective))
        assertEquals(listOf("happy"), lemmas("happier", PartOfSpeech.Adjective))
    }

    @Test
    fun adverbsFallBackToTheirAdjective() {
        assertEquals(listOf("quickly"), lemmas("quickly", PartOfSpeech.Adverb))
        assertTrue(lemmas("quickly", PartOfSpeech.Adjective).isEmpty())
        assertEquals(listOf("cranky"), lemmas("crankily", PartOfSpeech.Adjective))
        assertEquals(listOf("bossy"), lemmas("bossily", PartOfSpeech.Adjective))
    }

    @Test
    fun richestPartOfSpeechComesFirst() {
        val running = dictionary.lookup("running").groups
        assertEquals(PartOfSpeech.Verb to "run", running.first().let { it.pos to it.lemma })
        assertTrue(running.any { it.pos == PartOfSpeech.Noun && it.lemma == "running" })
    }

    @Test
    fun unknownWordsHaveNoGroups() {
        assertTrue(dictionary.lookup("qwzxv").groups.isEmpty())
        assertTrue(dictionary.lookup("—").groups.isEmpty())
    }
}
