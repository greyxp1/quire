package dev.grey.quire.dictionary

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.text.Normalizer
import java.util.Locale

enum class PartOfSpeech(val code: String) {
    Noun("n"),
    Verb("v"),
    Adjective("a"),
    Adverb("r"),
}

data class Sense(val definition: String, val example: String?, val synonyms: List<String>)

/** Senses of [lemma] as one part of speech. [lemma] differs from the looked-up word for inflections. */
data class SenseGroup(val pos: PartOfSpeech, val lemma: String, val senses: List<Sense>)

data class Definition(val word: String, val groups: List<SenseGroup>)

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

private const val SENSES_SQL =
    "SELECT w.pos, s.definition, s.example, s.synonyms FROM words w JOIN synsets s ON s.id = w.synset WHERE w.word = ? ORDER BY w.pos, w.rank"
private const val EXCEPTIONS_SQL = "SELECT pos, lemma FROM exceptions WHERE form = ?"

/** Looks words up in dictionary.db through [query], which runs SQL with one argument and returns each row's columns. */
class Dictionary(private val query: (sql: String, arg: String) -> List<List<String>>) {
    /**
     * Finds [raw] as written plus its base forms: WordNet's irregular forms apply to every part
     * of speech, and suffix rules only fill parts of speech the word itself lacks.
     */
    fun lookup(raw: String): Definition {
        val word = normalizeWord(raw)
        if (word.isEmpty()) return Definition(raw, emptyList())
        val groups = ArrayList<SenseGroup>()
        fun add(lemma: String, pos: PartOfSpeech? = null): Boolean {
            val rows = query(SENSES_SQL, lemma).filter { pos == null || it[0] == pos.code }
            val found = rows.groupBy { it[0] }.mapNotNull { (code, list) ->
                val p = PartOfSpeech.entries.firstOrNull { it.code == code } ?: return@mapNotNull null
                if (groups.any { it.pos == p && it.lemma == lemma }) return@mapNotNull null
                SenseGroup(
                    p,
                    lemma,
                    list.map { (_, definition, example, synonyms) ->
                        Sense(definition, example.ifBlank { null }, synonyms.split(", ").filter { it.isNotBlank() && !it.equals(lemma, ignoreCase = true) })
                    },
                )
            }
            groups += found
            return found.isNotEmpty()
        }
        add(word)
        for ((code, lemma) in query(EXCEPTIONS_SQL, word)) {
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
}

private const val ASSET = "dictionary.db"

// The SQLite header holds the builder's content version (user_version), so a changed header
// means the bundled dictionary was rebuilt.
private const val HEADER_BYTES = 100

/** Opens the bundled read-only dictionary, first copying it out of the APK when that copy is missing or outdated. */
fun openDictionary(context: Context): Dictionary {
    val file = File(context.noBackupFilesDir, ASSET)
    fun header(input: InputStream) = ByteArray(HEADER_BYTES).also(DataInputStream(input)::readFully)
    val bundled = context.assets.open(ASSET).use(::header)
    val current = file.takeIf { it.length() >= HEADER_BYTES }?.inputStream()?.use(::header)
    if (!bundled.contentEquals(current)) {
        val temp = File(file.path + ".tmp")
        context.assets.open(ASSET).use { input -> temp.outputStream().use(input::copyTo) }
        check(temp.renameTo(file)) { "Could not install the dictionary" }
    }
    val db = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS)
    return Dictionary { sql, arg ->
        db.rawQuery(sql, arrayOf(arg)).use { c ->
            List(c.count) {
                c.moveToNext()
                List(c.columnCount, c::getString)
            }
        }
    }
}
