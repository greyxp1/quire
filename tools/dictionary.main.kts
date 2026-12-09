// Prints the SQL for Quire's offline dictionary from a WordNet 3.0 dict directory.
// Only single-token lemmas are kept because the reader looks up one word at a time.

import java.io.File
import java.util.zip.CRC32

val src = File(args[0])
val pos = mapOf("noun" to "n", "verb" to "v", "adj" to "a", "adv" to "r")
val single = Regex("^[a-z0-9.']+$")
val whitespace = Regex("\\s+")

fun lines(name: String) = File(src, name).readLines(Charsets.ISO_8859_1).filterNot { it.startsWith("  ") }

fun fields(line: String) = line.trim().split(whitespace)

// The sheet shows one example per sense.
fun parseGloss(gloss: String): Pair<String, String> {
    val parts = gloss.trim().split("; \"")
    val examples = parts.drop(1).map { it.trim().trimEnd(';').trim().trim('"').trim() }
    return parts[0].trim().trimEnd(';').trim() to (examples.firstOrNull { it.isNotEmpty() } ?: "")
}

data class Key(val pos: String, val offset: Int) : Comparable<Key> {
    override fun compareTo(other: Key) = compareValuesBy(this, other, Key::pos, Key::offset)
}

data class Sense(val word: String, val pos: String, val rank: Int, val key: Key)

// A rebuilt dictionary must change the SQLite header, which the app compares to replace its copy.
val crc = CRC32().apply {
    update(File(__FILE__.path).readBytes())
    for (p in pos.keys) for (name in listOf("index.$p", "data.$p")) update(File(src, name).readBytes())
    for (p in pos.keys) update(File(src, "$p.exc").readBytes())
}

val senses = pos.flatMap { (name, p) ->
    lines("index.$name").flatMap { line ->
        val f = fields(line)
        if (!single.matches(f[0])) emptyList()
        else f.takeLast(f[2].toInt()).mapIndexed { rank, offset -> Sense(f[0], p, rank, Key(p, offset.toInt())) }
    }
}

val wanted = senses.mapTo(HashSet()) { it.key }
val synsets = sortedMapOf<Key, List<String>>()
for ((name, p) in pos) for (line in lines("data.$name")) {
    val head = line.substringBefore(" | ")
    val f = fields(head)
    val key = Key(p, f[0].toInt())
    if (key !in wanted) continue
    val count = f[3].toInt(16)
    val lemmas = (0 until count).map { f[4 + it * 2].replace(Regex("\\(\\w+\\)$"), "").replace('_', ' ') }
    val (definition, example) = parseGloss(line.substringAfter(" | ", ""))
    synsets[key] = listOf(definition, example, lemmas.distinct().joinToString(", "))
}

val ids = synsets.keys.withIndex().associate { (i, key) -> key to i + 1 }
val known = senses.mapTo(HashSet()) { it.word to it.pos }
val exceptions = sortedSetOf<List<String>>(compareBy({ it[0] }, { it[1] }, { it[2] }))
for ((name, p) in pos) for (line in lines("$name.exc")) {
    val f = fields(line)
    if (!single.matches(f[0])) continue
    f.drop(1).filter { it != f[0] && (it to p) in known }.forEach { exceptions += listOf(f[0], p, it) }
}

fun sql(value: Any) = if (value is String) "'" + value.replace("'", "''") + "'" else value.toString()

fun insert(table: String, row: List<Any>) = println("INSERT INTO $table VALUES (${row.joinToString(", ", transform = ::sql)});")

println(
    """
    PRAGMA page_size = 4096;
    PRAGMA user_version = ${crc.value and 0x7FFFFFFF};
    BEGIN;
    CREATE TABLE synsets (id INTEGER PRIMARY KEY, definition TEXT NOT NULL, example TEXT NOT NULL, synonyms TEXT NOT NULL);
    CREATE TABLE words (word TEXT NOT NULL, pos TEXT NOT NULL, rank INTEGER NOT NULL, synset INTEGER NOT NULL, PRIMARY KEY (word, pos, rank)) WITHOUT ROWID;
    CREATE TABLE exceptions (form TEXT NOT NULL, pos TEXT NOT NULL, lemma TEXT NOT NULL, PRIMARY KEY (form, pos, lemma)) WITHOUT ROWID;
    """.trimIndent(),
)
synsets.forEach { (key, row) -> insert("synsets", listOf(ids.getValue(key)) + row) }
senses.sortedWith(compareBy({ it.word }, { it.pos }, { it.rank })).forEach { insert("words", listOf(it.word, it.pos, it.rank, ids.getValue(it.key))) }
exceptions.forEach { insert("exceptions", it) }
println("COMMIT;\nVACUUM;")
System.err.println("${known.size} words, ${senses.size} senses, ${synsets.size} synsets, ${exceptions.size} exceptions")
