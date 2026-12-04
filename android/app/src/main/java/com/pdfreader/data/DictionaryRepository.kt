package com.pdfreader.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.text.Normalizer
import java.util.Locale

data class DictionarySense(
    val definition: String,
    val example: String? = null
)

enum class DictionarySource {
    OFFLINE,
    CACHE,
    ONLINE
}

data class DictionaryEntry(
    val query: String,
    val lemma: String,
    val language: String,
    val partOfSpeech: String?,
    val phonetic: String?,
    val inflectionNote: String?,
    val senses: List<DictionarySense>,
    val source: DictionarySource
)

sealed class DictionaryLookupResult {
    data class Found(val entry: DictionaryEntry) : DictionaryLookupResult()
    data class NotFound(val word: String, val triedLanguages: List<String>) : DictionaryLookupResult()
    data class NoConnection(val word: String) : DictionaryLookupResult()
}

/**
 * Hybrid Kindle-style dictionary engine:
 *   1. On-demand offline SQLite pack (< 5ms, 100% offline, inflection-aware via forms table)
 *   2. Local SQLite lookup cache (composite PK word + language, zero Room/kapt dependency)
 *   3. Clean online JSON APIs:
 *      - PT: Dicionário Aberto + PT Wiktionary (with automatic verb/plural lemma resolution)
 *      - EN: Free Dictionary API + EN Wiktionary REST (with automatic inflection lemma resolution)
 */
class DictionaryRepository(private val context: Context) {

    val offlineManager = DictionaryOfflineManager(context)
    private val cacheDb by lazy { CacheDbHelper(context.applicationContext) }

    suspend fun lookup(
        rawWord: String,
        preferredLanguage: String = SettingsStore.DICT_LANG_AUTO,
        contextHint: String = ""
    ): DictionaryLookupResult = withContext(Dispatchers.IO) {
        val word = normalizeWord(rawWord)
        if (word.isBlank()) {
            return@withContext DictionaryLookupResult.NotFound(rawWord.trim(), emptyList())
        }

        val languages = resolveLanguageOrder(word, preferredLanguage, contextHint)

        // 1. Check offline packs & local cache first (instant, zero network needed)
        for (lang in languages) {
            offlineManager.lookupOffline(word, lang)?.let {
                return@withContext DictionaryLookupResult.Found(it)
            }
            getCached(word, lang)?.let {
                return@withContext DictionaryLookupResult.Found(it)
            }
        }

        // 2. Fallback to online APIs
        if (!isNetworkAvailable()) {
            return@withContext DictionaryLookupResult.NoConnection(word)
        }

        for (lang in languages) {
            val online = when (lang) {
                SettingsStore.DICT_LANG_PT -> fetchPortuguese(word)
                else -> fetchEnglish(word)
            }
            if (online != null && online.senses.isNotEmpty()) {
                saveCache(online)
                return@withContext DictionaryLookupResult.Found(online)
            }
        }

        DictionaryLookupResult.NotFound(word, languages)
    }

    fun isNetworkAvailable(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun resolveLanguageOrder(word: String, preferred: String, contextHint: String): List<String> {
        return when (preferred.lowercase()) {
            SettingsStore.DICT_LANG_PT -> listOf(SettingsStore.DICT_LANG_PT)
            SettingsStore.DICT_LANG_EN -> listOf(SettingsStore.DICT_LANG_EN)
            else -> {
                val primary = detectLanguage(word, contextHint)
                val secondary = if (primary == SettingsStore.DICT_LANG_PT) {
                    SettingsStore.DICT_LANG_EN
                } else {
                    SettingsStore.DICT_LANG_PT
                }
                listOf(primary, secondary)
            }
        }
    }

    private fun detectLanguage(word: String, contextHint: String): String {
        // Strong Portuguese diacritic signal
        if (word.any { it in "ãõçáéíóúâêôàü" }) {
            return SettingsStore.DICT_LANG_PT
        }
        if (contextHint.isNotBlank()) {
            val tokens = contextHint.lowercase()
                .split(Regex("[^a-zà-ÿ]+"))
                .filter { it.length >= 2 }
            var ptScore = 0
            var enScore = 0
            for (t in tokens) {
                if (t in PT_STOPWORDS) ptScore++
                if (t in EN_STOPWORDS) enScore++
            }
            if (ptScore > enScore) return SettingsStore.DICT_LANG_PT
            if (enScore > ptScore) return SettingsStore.DICT_LANG_EN
        }
        return if (Locale.getDefault().language.equals("pt", ignoreCase = true)) {
            SettingsStore.DICT_LANG_PT
        } else {
            SettingsStore.DICT_LANG_EN
        }
    }

    // ──────────────────────── Portuguese online sources ────────────────────────

    private fun fetchPortuguese(word: String, depth: Int = 0): DictionaryEntry? {
        // 1. Try Dicionário Aberto first (crisp native Portuguese definitions)
        fetchFromDicionarioAberto(word)?.let { return it }

        // 2. Try PT Wiktionary (handles inflections/conjugations + broad vocabulary)
        val extract = fetchPtWiktionaryExtract(word) ?: return null
        val ptSection = extractPortugueseSection(extract) ?: return null

        // Check if this entry is an inflection (e.g. "terceira pessoa ... do verbo correr")
        if (depth == 0) {
            val (inflectionNote, lemma) = extractPtInflectionLemma(ptSection)
            if (lemma != null && !lemma.equals(word, ignoreCase = true)) {
                val baseEntry = fetchPortuguese(lemma, depth = 1)
                if (baseEntry != null && baseEntry.senses.isNotEmpty()) {
                    return baseEntry.copy(
                        query = word,
                        lemma = baseEntry.lemma,
                        inflectionNote = inflectionNote
                    )
                }
            }
        }

        return parsePtWiktionaryEntry(word, ptSection)
    }

    private fun fetchFromDicionarioAberto(word: String): DictionaryEntry? {
        val url = "https://api.dicionario-aberto.net/word/${Uri.encode(word)}"
        val body = httpGet(url) ?: return null
        return try {
            val arr = JSONArray(body)
            if (arr.length() == 0) return null

            val senses = mutableListOf<DictionarySense>()
            var pos: String? = null
            var lemma = word

            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                if (i == 0) {
                    lemma = obj.optString("word", word).ifBlank { word }
                }
                val xml = obj.optString("xml", "")
                if (xml.isBlank()) continue

                if (pos == null) {
                    pos = Regex("<gramGrp>(.*?)</gramGrp>", RegexOption.DOT_MATCHES_ALL)
                        .find(xml)?.groupValues?.getOrNull(1)
                        ?.let { expandPortugueseGramGrp(cleanupXml(it)) }
                }

                val defMatches = Regex("<def>(.*?)</def>", RegexOption.DOT_MATCHES_ALL).findAll(xml)
                for (match in defMatches) {
                    val rawDefBlock = match.groupValues.getOrNull(1) ?: continue
                    val lines = rawDefBlock.split("\n")
                    for (line in lines) {
                        val cleaned = cleanupXml(line)
                        if (cleaned.length < 4) continue
                        // Split inline _example_ if present
                        val exMatch = Regex("_([^_]{4,140})_").find(cleaned)
                        val example = exMatch?.groupValues?.getOrNull(1)?.trim()
                        val defText = if (exMatch != null) {
                            cleaned.replace(exMatch.value, "")
                                .trim()
                                .trimEnd(':', ';', ' ')
                                .ifBlank { cleaned.replace("_", "") }
                        } else {
                            cleaned.replace("_", "")
                        }
                        if (defText.isNotBlank()) {
                            senses.add(DictionarySense(defText, example))
                        }
                        if (senses.size >= MAX_SENSES) break
                    }
                    if (senses.size >= MAX_SENSES) break
                }
                if (senses.size >= MAX_SENSES) break
            }

            if (senses.isEmpty()) return null
            DictionaryEntry(
                query = word,
                lemma = lemma,
                language = SettingsStore.DICT_LANG_PT,
                partOfSpeech = pos,
                phonetic = null,
                inflectionNote = null,
                senses = senses,
                source = DictionarySource.ONLINE
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchPtWiktionaryExtract(word: String): String? {
        val url = "https://pt.wiktionary.org/w/api.php?action=query&prop=extracts&explaintext=1&redirects=1&format=json&titles=${Uri.encode(word)}"
        val body = httpGet(url) ?: return null
        return try {
            val pages = JSONObject(body).optJSONObject("query")?.optJSONObject("pages") ?: return null
            val keys = pages.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (key == "-1") continue
                val extract = pages.optJSONObject(key)?.optString("extract", "")
                if (!extract.isNullOrBlank()) return extract
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun extractPortugueseSection(extract: String): String? {
        val startIdx = extract.indexOf("= Português =")
        if (startIdx < 0) return null
        val afterStart = extract.substring(startIdx + "= Português =".length)
        // Next top-level language header starts with "\n= " (single =)
        val nextLangMatch = Regex("\n= [^=\n]+ =").find(afterStart)
        return if (nextLangMatch != null) {
            afterStart.substring(0, nextLangMatch.range.first)
        } else {
            afterStart
        }
    }

    private fun extractPtInflectionLemma(ptSection: String): Pair<String?, String?> {
        val patterns = listOf(
            Regex("""([^\n]*?\bdo verbo\s+([a-zà-ÿ-]+))""", RegexOption.IGNORE_CASE),
            Regex("""([^\n]*?\bplural de\s+([a-zà-ÿ-]+))""", RegexOption.IGNORE_CASE),
            Regex("""([^\n]*?\bfeminino(?:\s+plural)?\s+de\s+([a-zà-ÿ-]+))""", RegexOption.IGNORE_CASE),
            Regex("""([^\n]*?\bflexão de\s+([a-zà-ÿ-]+))""", RegexOption.IGNORE_CASE),
            Regex("""([^\n]*?\bdiminutivo de\s+([a-zà-ÿ-]+))""", RegexOption.IGNORE_CASE),
            Regex("""([^\n]*?\baumentativo de\s+([a-zà-ÿ-]+))""", RegexOption.IGNORE_CASE),
            Regex("""([^\n]*?\bsuperlativo(?:\s+absoluto\s+sintético)?\s+de\s+([a-zà-ÿ-]+))""", RegexOption.IGNORE_CASE)
        )
        for (regex in patterns) {
            val m = regex.find(ptSection) ?: continue
            val note = m.groupValues.getOrNull(1)?.trim()?.trimEnd('.', ';')
            val lemma = m.groupValues.getOrNull(2)?.trim()?.lowercase()
            if (!lemma.isNullOrBlank() && lemma.length >= 2) {
                return note to lemma
            }
        }
        return null to null
    }

    private fun parsePtWiktionaryEntry(word: String, ptSection: String): DictionaryEntry? {
        val posHeaders = listOf("Substantivo", "Verbo", "Adjetivo", "Advérbio", "Pronome", "Preposição", "Conjunção", "Interjeição", "Forma verbal", "Forma de substantivo", "Forma de adjetivo")
        var pos: String? = null
        val senses = mutableListOf<DictionarySense>()

        val lines = ptSection.lines()
        var inDefinitionSection = false
        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("==")) {
                val heading = line.trim('=').trim()
                val matchedPos = posHeaders.firstOrNull { heading.equals(it, ignoreCase = true) }
                if (matchedPos != null) {
                    if (pos == null) pos = matchedPos.lowercase()
                    inDefinitionSection = true
                } else if (line.startsWith("===") && heading.equals("Etimologia", ignoreCase = true)) {
                    inDefinitionSection = false
                } else {
                    inDefinitionSection = false
                }
                continue
            }
            if (!inDefinitionSection) continue
            // Skip syllabification lines like "cor.rer, intransitivo" or "ca.sa, feminino"
            if (line.contains('.') && line.substringBefore(',').replace(".", "").equals(word, ignoreCase = true)) {
                continue
            }
            if (line.length < 4 || line.endsWith(":")) continue
            senses.add(DictionarySense(line, null))
            if (senses.size >= MAX_SENSES) break
        }

        if (senses.isEmpty()) return null
        return DictionaryEntry(
            query = word,
            lemma = word,
            language = SettingsStore.DICT_LANG_PT,
            partOfSpeech = pos,
            phonetic = null,
            inflectionNote = null,
            senses = senses,
            source = DictionarySource.ONLINE
        )
    }

    // ──────────────────────── English online sources ────────────────────────

    private fun fetchEnglish(word: String, depth: Int = 0): DictionaryEntry? {
        // 1. Try Free Dictionary API first (clean JSON with phonetics & examples)
        fetchFromFreeDictionaryApi(word)?.let { return it }

        // 2. Fallback to EN Wiktionary REST API (broad coverage + inflections like "went" -> "go")
        return fetchFromEnWiktionary(word, depth)
    }

    private fun fetchFromFreeDictionaryApi(word: String): DictionaryEntry? {
        val url = "https://api.dictionaryapi.dev/api/v2/entries/en/${Uri.encode(word)}"
        val body = httpGet(url) ?: return null
        return try {
            val arr = JSONArray(body)
            if (arr.length() == 0) return null
            val first = arr.optJSONObject(0) ?: return null
            val lemma = first.optString("word", word).ifBlank { word }

            var phonetic = first.optString("phonetic", "").takeIf { it.isNotBlank() }
            if (phonetic == null) {
                val phonetics = first.optJSONArray("phonetics")
                if (phonetics != null) {
                    for (i in 0 until phonetics.length()) {
                        val text = phonetics.optJSONObject(i)?.optString("text", "")
                        if (!text.isNullOrBlank()) {
                            phonetic = text
                            break
                        }
                    }
                }
            }

            var pos: String? = null
            val senses = mutableListOf<DictionarySense>()
            val meanings = first.optJSONArray("meanings")
            if (meanings != null) {
                for (i in 0 until meanings.length()) {
                    val meaning = meanings.optJSONObject(i) ?: continue
                    if (pos == null) {
                        pos = meaning.optString("partOfSpeech", "").takeIf { it.isNotBlank() }
                    }
                    val defs = meaning.optJSONArray("definitions") ?: continue
                    for (j in 0 until defs.length()) {
                        val d = defs.optJSONObject(j) ?: continue
                        val defText = d.optString("definition", "").trim()
                        val example = d.optString("example", "").trim().takeIf { it.isNotBlank() }
                        if (defText.isNotBlank()) {
                            senses.add(DictionarySense(defText, example))
                        }
                        if (senses.size >= MAX_SENSES) break
                    }
                    if (senses.size >= MAX_SENSES) break
                }
            }

            if (senses.isEmpty()) return null
            DictionaryEntry(
                query = word,
                lemma = lemma,
                language = SettingsStore.DICT_LANG_EN,
                partOfSpeech = pos,
                phonetic = phonetic,
                inflectionNote = null,
                senses = senses,
                source = DictionarySource.ONLINE
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchFromEnWiktionary(word: String, depth: Int): DictionaryEntry? {
        val url = "https://en.wiktionary.org/api/rest_v1/page/definition/${Uri.encode(word)}"
        val body = httpGet(url) ?: return null
        return try {
            val root = JSONObject(body)
            val enArray = root.optJSONArray("en") ?: return null
            if (enArray.length() == 0) return null

            var pos: String? = null
            val senses = mutableListOf<DictionarySense>()
            var inflectionNote: String? = null
            var inflectionLemma: String? = null

            for (i in 0 until enArray.length()) {
                val block = enArray.optJSONObject(i) ?: continue
                if (pos == null) {
                    pos = block.optString("partOfSpeech", "").lowercase().takeIf { it.isNotBlank() }
                }
                val defs = block.optJSONArray("definitions") ?: continue
                for (j in 0 until defs.length()) {
                    val d = defs.optJSONObject(j) ?: continue
                    val rawHtml = d.optString("definition", "")
                    val clean = stripHtml(rawHtml)
                    if (clean.isBlank()) continue

                    if (depth == 0 && inflectionLemma == null) {
                        val m = EN_INFLECTION_REGEX.find(clean)
                        if (m != null) {
                            inflectionNote = clean.trimEnd('.')
                            inflectionLemma = m.groupValues.getOrNull(1)?.lowercase()
                        }
                    }

                    val exArr = d.optJSONArray("examples")
                    val example = if (exArr != null && exArr.length() > 0) {
                        stripHtml(exArr.optString(0, "")).takeIf { it.isNotBlank() }
                    } else null

                    senses.add(DictionarySense(clean, example))
                    if (senses.size >= MAX_SENSES) break
                }
                if (senses.size >= MAX_SENSES) break
            }

            // Follow English inflection to base lemma (e.g., "went" -> "go")
            if (depth == 0 && !inflectionLemma.isNullOrBlank() && !inflectionLemma.equals(word, ignoreCase = true)) {
                val baseEntry = fetchEnglish(inflectionLemma, depth = 1)
                if (baseEntry != null && baseEntry.senses.isNotEmpty()) {
                    return baseEntry.copy(
                        query = word,
                        lemma = baseEntry.lemma,
                        inflectionNote = inflectionNote
                    )
                }
            }

            if (senses.isEmpty()) return null
            DictionaryEntry(
                query = word,
                lemma = word,
                language = SettingsStore.DICT_LANG_EN,
                partOfSpeech = pos,
                phonetic = null,
                inflectionNote = null,
                senses = senses,
                source = DictionarySource.ONLINE
            )
        } catch (_: Exception) {
            null
        }
    }

    // ──────────────────────── Local SQLite Cache ────────────────────────

    private fun getCached(word: String, lang: String): DictionaryEntry? {
        return try {
            val db = cacheDb.readableDatabase
            db.query(
                TABLE_CACHE,
                arrayOf("lemma", "pos", "phonetic", "inflection_note", "definitions_json"),
                "word = ? AND language = ?",
                arrayOf(word, lang),
                null, null, null, "1"
            ).use { c ->
                if (!c.moveToFirst()) return null
                val lemma = c.getString(0) ?: word
                val pos = c.getString(1)
                val phonetic = c.getString(2)
                val note = c.getString(3)
                val senses = deserializeSenses(c.getString(4) ?: "[]")
                if (senses.isEmpty()) return null
                DictionaryEntry(
                    query = word,
                    lemma = lemma,
                    language = lang,
                    partOfSpeech = pos,
                    phonetic = phonetic,
                    inflectionNote = note,
                    senses = senses,
                    source = DictionarySource.CACHE
                )
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun saveCache(entry: DictionaryEntry) {
        try {
            val db = cacheDb.writableDatabase
            val values = ContentValues().apply {
                put("word", entry.query)
                put("language", entry.language)
                put("lemma", entry.lemma)
                put("pos", entry.partOfSpeech)
                put("phonetic", entry.phonetic)
                put("inflection_note", entry.inflectionNote)
                put("definitions_json", serializeSenses(entry.senses))
                put("timestamp", System.currentTimeMillis())
            }
            db.insertWithOnConflict(TABLE_CACHE, null, values, SQLiteDatabase.CONFLICT_REPLACE)
        } catch (_: Exception) {}
    }

    private fun serializeSenses(senses: List<DictionarySense>): String {
        val arr = JSONArray()
        for (s in senses) {
            arr.put(JSONObject().apply {
                put("def", s.definition)
                if (!s.example.isNullOrBlank()) put("ex", s.example)
            })
        }
        return arr.toString()
    }

    private fun deserializeSenses(json: String): List<DictionarySense> {
        val list = mutableListOf<DictionarySense>()
        try {
            val arr = JSONArray(json)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val def = obj.optString("def", "").trim()
                val ex = obj.optString("ex", "").trim().takeIf { it.isNotBlank() }
                if (def.isNotBlank()) list.add(DictionarySense(def, ex))
            }
        } catch (_: Exception) {}
        return list
    }

    // ──────────────────────── Helpers ────────────────────────

    private fun httpGet(urlStr: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 7000
                readTimeout = 7000
                requestMethod = "GET"
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "TinkerPdfReader/1.0 (Android)")
                setRequestProperty("Accept", "application/json")
            }
            if (conn.responseCode !in 200..299) return null
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (_: IOException) {
            null
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun cleanupXml(text: String): String {
        return text
            .replace(Regex("<[^>]+>"), " ")
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun stripHtml(html: String): String = cleanupXml(html)

    private fun expandPortugueseGramGrp(raw: String): String {
        return when (raw.trim().lowercase()) {
            "f." -> "substantivo feminino"
            "m." -> "substantivo masculino"
            "m. e f.", "f. e m." -> "substantivo"
            "adj." -> "adjetivo"
            "adv." -> "advérbio"
            "v. t.", "v. i.", "v. p.", "v. t. e i.", "v." -> "verbo"
            "pron." -> "pronome"
            "prep." -> "preposição"
            "conj." -> "conjunção"
            "interj." -> "interjeição"
            else -> raw.trim()
        }
    }

    private class CacheDbHelper(context: Context) :
        SQLiteOpenHelper(context, "dictionary_cache.db", null, 1) {

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE $TABLE_CACHE (
                    word TEXT NOT NULL,
                    language TEXT NOT NULL,
                    lemma TEXT NOT NULL,
                    pos TEXT,
                    phonetic TEXT,
                    inflection_note TEXT,
                    definitions_json TEXT NOT NULL,
                    timestamp INTEGER NOT NULL,
                    PRIMARY KEY (word, language)
                )
                """.trimIndent()
            )
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            db.execSQL("DROP TABLE IF EXISTS $TABLE_CACHE")
            onCreate(db)
        }
    }

    companion object {
        private const val TABLE_CACHE = "dictionary_cache"
        private const val MAX_SENSES = 5

        private val EN_INFLECTION_REGEX = Regex(
            """(?:plural|past(?: tense)?|simple past(?: and past participle)?|past participle|present participle|third-person singular simple present|comparative|superlative|inflection|alternative form)\s+of\s+([a-zA-Z'-]{2,})""",
            RegexOption.IGNORE_CASE
        )

        private val PT_STOPWORDS = setOf(
            "de", "da", "do", "das", "dos", "que", "não", "nao", "para", "com", "uma", "um",
            "por", "mais", "como", "mas", "foi", "são", "sao", "está", "esta", "isso", "ele",
            "ela", "seu", "sua", "dos", "nos", "pela", "pelo", "entre", "sobre", "também"
        )

        private val EN_STOPWORDS = setOf(
            "the", "and", "that", "have", "for", "not", "with", "you", "this", "but", "his",
            "from", "they", "were", "been", "their", "would", "there", "which", "about", "into"
        )

        fun normalizeWord(raw: String): String {
            return raw
                .replace("\uFB00", "ff")
                .replace("\uFB01", "fi")
                .replace("\uFB02", "fl")
                .replace("\uFB03", "ffi")
                .replace("\uFB04", "ffl")
                .replace("\u00AD", "")
                .trim()
                .trim { !it.isLetter() }
                .lowercase(Locale.ROOT)
        }

        fun isSingleWord(raw: String): Boolean {
            val cleaned = normalizeWord(raw)
            if (cleaned.length !in 2..40) return false
            if (cleaned.any { it.isWhitespace() }) return false
            return cleaned.any { it.isLetter() }
        }

        fun stripAccents(input: String): String {
            val nfd = Normalizer.normalize(input, Normalizer.Form.NFD)
            return nfd.replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
        }
    }
}
