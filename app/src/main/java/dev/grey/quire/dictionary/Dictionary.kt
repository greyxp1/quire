package dev.grey.quire.dictionary

import java.text.Normalizer
import java.util.Locale

enum class PartOfSpeech(val code: String, val label: String) {
    Noun("n", "Noun"),
    Verb("v", "Verb"),
    Adjective("a", "Adjective"),
    Adverb("r", "Adverb"),
}

data class Sense(val definition: String, val example: String?, val synonyms: List<String>)

/** Senses of [lemma] as one part of speech. [lemma] differs from the looked-up word for inflections. */
data class SenseGroup(val pos: PartOfSpeech, val lemma: String, val senses: List<Sense>)

data class Definition(val word: String, val groups: List<SenseGroup>)

/** One sense row as stored in dictionary.db. */
data class SenseRow(val pos: String, val definition: String, val example: String, val synonyms: String)

const val SENSES_SQL =
    "SELECT w.pos, s.definition, s.example, s.synonyms FROM words w JOIN synsets s ON s.id = w.synset WHERE w.word = ? ORDER BY w.pos, w.rank"
const val EXCEPTIONS_SQL = "SELECT pos, lemma FROM exceptions WHERE form = ?"

/** Raw dictionary.db queries, so the same lookup runs on Android and in JVM tests. */
interface Lexicon {
    /** Runs [SENSES_SQL]. */
    fun senses(word: String): List<SenseRow>

    /** Runs [EXCEPTIONS_SQL] and returns part of speech code to base form pairs. */
    fun exceptions(form: String): List<Pair<String, String>>
}

private val accents = Regex("\\p{M}+")

/** Lowercases, folds smart quotes and accents, and strips surrounding punctuation and possessives. */
fun normalizeWord(raw: String): String {
    val folded = Normalizer.normalize(raw.replace('’', '\'').replace('‘', '\''), Normalizer.Form.NFD)
        .replace(accents, "")
        .lowercase(Locale.ROOT)
        .trim { !it.isLetterOrDigit() }
    return folded.removeSuffix("'s").trim { !it.isLetterOrDigit() }
}

// Ordered so the most specific ending wins. A null replacement marks a stem that may have
// dropped a silent e or doubled its final consonant.
private val endings = mapOf(
    PartOfSpeech.Noun to listOf(
        "ies" to "y", "ses" to "s", "xes" to "x", "zes" to "z", "ches" to "ch", "shes" to "sh", "men" to "man", "s" to "",
    ),
    PartOfSpeech.Verb to listOf("ies" to "y", "ied" to "y", "s" to "", "es" to "", "ed" to null, "ing" to null),
    PartOfSpeech.Adjective to listOf("ier" to "y", "iest" to "y", "er" to null, "est" to null),
)

private fun isVowel(c: Char) = c in "aeiou"

/** Base form candidates for [word] as [pos], most likely first. */
internal fun baseForms(word: String, pos: PartOfSpeech): List<String> = buildList {
    for ((suffix, replacement) in endings[pos].orEmpty()) {
        if (word.length <= suffix.length + 1 || !word.endsWith(suffix)) continue
        val stem = word.dropLast(suffix.length)
        if (replacement != null) {
            add(stem + replacement)
            continue
        }
        // A consonant-vowel-consonant stem usually lost a silent e (hoping, rated), otherwise
        // the bare stem is likelier (eating, ended).
        val n = stem.length
        val cvc = n >= 2 && !isVowel(stem[n - 1]) && stem[n - 1] !in "wxy" && isVowel(stem[n - 2]) &&
            (n == 2 || !isVowel(stem[n - 3]))
        if (cvc) add(stem + "e")
        add(stem)
        if (!cvc) add(stem + "e")
        if (n >= 3 && stem[n - 1] == stem[n - 2] && !isVowel(stem[n - 1])) add(stem.dropLast(1))
    }
}

/** Adjectives an unknown -ly adverb may derive from (happily, comfortably, basically). */
internal fun adjectiveForms(word: String): List<String> = buildList {
    if (word.length <= 4 || !word.endsWith("ly")) return@buildList
    val stem = word.dropLast(2)
    add(stem)
    if (stem.endsWith("i")) add(stem.dropLast(1) + "y")
    add(word.dropLast(1) + "e")
    if (stem.endsWith("al")) add(stem.dropLast(2))
}

class Dictionary(private val lexicon: Lexicon) {
    /**
     * Finds [raw] as written plus its base forms: WordNet's irregular forms apply to every part
     * of speech, and suffix rules only fill parts of speech the word itself lacks.
     */
    fun lookup(raw: String): Definition {
        val word = normalizeWord(raw)
        if (word.isEmpty()) return Definition(raw, emptyList())
        val groups = ArrayList<SenseGroup>()
        fun add(lemma: String, pos: PartOfSpeech? = null): Boolean {
            val rows = lexicon.senses(lemma).filter { pos == null || it.pos == pos.code }
            val found = rows.groupBy { it.pos }.mapNotNull { (code, list) ->
                val p = PartOfSpeech.entries.firstOrNull { it.code == code } ?: return@mapNotNull null
                if (groups.any { it.pos == p && it.lemma == lemma }) return@mapNotNull null
                SenseGroup(p, lemma, list.map { it.toSense(lemma) })
            }
            groups += found
            return found.isNotEmpty()
        }
        add(word)
        for ((code, lemma) in lexicon.exceptions(word)) {
            PartOfSpeech.entries.firstOrNull { it.code == code }?.let { add(lemma, it) }
        }
        for (pos in PartOfSpeech.entries) {
            if (groups.none { it.pos == pos }) baseForms(word, pos).firstOrNull { it != word && add(it, pos) }
        }
        if (groups.none { it.pos == PartOfSpeech.Adverb || it.pos == PartOfSpeech.Adjective }) {
            adjectiveForms(word).firstOrNull { add(it, PartOfSpeech.Adjective) }
        }
        // WordNet ranks senses by frequency, so the part of speech with more senses usually leads.
        return Definition(word, groups.sortedByDescending { it.senses.size })
    }

    private fun SenseRow.toSense(lemma: String) = Sense(
        definition,
        example.ifBlank { null },
        synonyms.split(", ").filter { it.isNotBlank() && !it.equals(lemma, ignoreCase = true) },
    )
}
