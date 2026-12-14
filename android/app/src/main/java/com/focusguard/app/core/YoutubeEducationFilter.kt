package com.focusguard.app.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

data class ScannedChannel(
    val id: String,
    val handle: String,
    val name: String,
    val description: String,
    val isEducational: Boolean,
    val matchedReason: String
)

data class ImportChannelsResult(
    val sourceLabel: String,
    val channels: List<ScannedChannel>
)

data class AccessibilityNodeSnapshot(
    val viewId: String,
    val text: String,
    val contentDesc: String,
    val isChannelRowContext: Boolean = false
)

object YoutubeScanSession {
    private const val SESSION_TTL_MS = 5 * 60_000L

    private val lock = Any()
    private var expiresAtMs: Long = 0L
    @Volatile
    private var targetPackage: String = ""
    private val capturedOrdered = mutableListOf<String>()
    private val capturedLower = hashSetOf<String>()

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    private val _capturedChannels = MutableStateFlow<List<String>>(emptyList())
    val capturedChannels: StateFlow<List<String>> = _capturedChannels.asStateFlow()

    fun start(nowMs: Long = System.currentTimeMillis()) {
        start("", nowMs)
    }

    fun start(targetPkg: String, nowMs: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            capturedOrdered.clear()
            capturedLower.clear()
            targetPackage = targetPkg.trim()
            expiresAtMs = nowMs + SESSION_TTL_MS
            _capturedChannels.value = emptyList()
            _isScanning.value = true
        }
    }

    fun matchesPackage(pkg: String): Boolean {
        val clean = pkg.trim()
        if (clean.isEmpty()) return false
        val target = targetPackage
        if (target.isNotEmpty() && clean.equals(target, ignoreCase = true)) return true
        return AppCatalog.isYoutubeApp(clean)
    }

    fun stop() {
        synchronized(lock) {
            expiresAtMs = 0L
            _isScanning.value = false
        }
    }

    fun clear() {
        synchronized(lock) {
            capturedOrdered.clear()
            capturedLower.clear()
            targetPackage = ""
            expiresAtMs = 0L
            _capturedChannels.value = emptyList()
            _isScanning.value = false
        }
    }

    fun isActive(nowMs: Long = System.currentTimeMillis()): Boolean {
        synchronized(lock) {
            if (!_isScanning.value) return false
            if (nowMs >= expiresAtMs) {
                _isScanning.value = false
                return false
            }
            return true
        }
    }

    fun recordCaptured(names: List<String>): Int {
        if (names.isEmpty()) return 0
        synchronized(lock) {
            var added = 0
            for (raw in names) {
                val clean = raw.trim()
                if (clean.isEmpty()) continue
                val key = clean.lowercase(Locale.US)
                if (capturedLower.add(key)) {
                    capturedOrdered.add(clean)
                    added++
                }
            }
            if (added > 0) {
                _capturedChannels.value = capturedOrdered.toList()
            }
            return added
        }
    }
}

object YoutubeEducationFilter {

    private val STRONG_EDU_KEYWORDS = listOf(
        "academy", "school", "college", "university", "institute", "pathshala", "shikho",
        "udvash", "10 minute school", "10ms", "apars", "physics wallah", "apna college",
        "khan academy", "3blue1brown", "veritasium", "kurzgesagt", "crashcourse", "crash course",
        "freecodecamp", "ted-ed", "nptel", "neso academy", "mit opencourseware", "stanford",
        "harvard", "tutorial", "tutorials", "lecture", "lectures", "course", "courses",
        "physics", "chemistry", "mathematics", "maths", "biology", "calculus", "algebra",
        "programming", "coding", "computer science", "algorithm", "data science", "machine learning",
        "engineering", "medical", "anatomy", "ielts", "hsc", "ssc", "admission", "buet",
        "quran", "tafsir", "hadith", "sunnah", "dawah", "islamic", "fiqh", "shaykh", "sheikh",
        "mufti", "ustadh", "dr. zakir", "zakir naik", "nouman ali", "ahmadullah", "mizanur rahman",
        "abu taw haa", "ali dawah", "alafasy"
    )

    private val GENERAL_EDU_KEYWORDS = listOf(
        "education", "educational", "learn", "learning", "study", "lesson", "lessons",
        "class", "classes", "exam", "exams", "science", "scientific", "math", "code",
        "developer", "software", "web dev", "linux", "cyber", "tech", "technology",
        "medicine", "doctor", "history", "economics", "finance", "geography", "philosophy",
        "psychology", "english", "grammar", "vocabulary", "spoken", "language", "arabic",
        "scholar", "explained", "documentary", "knowledge", "research", "campus", "acs",
        "gate", "gre", "sat", "podcast", "skill", "career", "productivity", "ai "
    )

    private val DISTRACTION_KEYWORDS = listOf(
        "gaming", "gamer", "esports", "gameplay", "playthrough", "pubg", "free fire", "valorant",
        "vlog", "vlogs", "vlogger", "prank", "pranks", "comedy", "funny", "meme", "memes",
        "roast", "reaction", "reacts", "natok", "drama", "cinema", "movie", "movies", "film",
        "trailer", "trailers", "music video", "official music", "lyrics", "songs", "records",
        "entertainment", "shorts", "tiktok", "celebrity", "gossip", "football", "cricket",
        "highlights", "wwe", "anime", "cartoon", "asmr", "mukbang", "food review", "troll"
    )

    private val YOUTUBE_UI_STOPWORDS = setOf(
        "home", "shorts", "subscriptions", "you", "library", "create", "notifications", "search",
        "cast", "account", "all", "today", "videos", "continue watching", "unwatched", "live",
        "posts", "manage", "most relevant", "new activity", "a-z", "a–z", "settings", "navigate up",
        "more options", "filter", "sort", "cancel", "done", "ok", "subscribed", "unsubscribe",
        "subscribe", "personalized", "none", "notification settings", "back", "close", "share",
        "download", "save", "report", "all subscriptions", "channels", "explore", "trending",
        "music", "gaming", "news", "movies", "youtube", "more", "action menu", "play", "pause",
        "history", "playlists", "watch later", "liked videos", "your videos", "downloads"
    )

    private val CHANNEL_VIEW_ID_HINTS = listOf(
        "channel_title", "channel_name", "author", "channel_list_item"
    )

    private val DURATION_RE = Regex("^\\d+:\\d{2}(?::\\d{2})?$")
    private val NOISE_META_RE = Regex(
        "(?:\\bsubscribers?\\b|\\bviews?\\b|\\bvideos?\\b|\\bago\\b|\\bwatching\\b|\\blive now\\b|\\bnew video|\\bnotification|\\bmembers? only)",
        RegexOption.IGNORE_CASE
    )
    private val PURE_NUM_SYM_RE = Regex("^[\\d.,\\s•·|/+%-]+$")
    private val DESC_STATUS_SUFFIX_RE = Regex(
        ",\\s*(?:new content available|has new content|subscribed|live|verified|channel|notification.*|unsubscribe.*)$",
        RegexOption.IGNORE_CASE
    )
    private val SUB_DESC_CUE_RE = Regex(
        ",\\s*(?:new content available|has new content|subscribed)\\b",
        RegexOption.IGNORE_CASE
    )

    fun extractChannelsFromAccessibilityNodes(nodes: List<AccessibilityNodeSnapshot>): List<String> {
        if (nodes.isEmpty()) return emptyList()

        val looksLikeAllSubsScreen = nodes.any { n ->
            val combined = "${n.text} ${n.contentDesc}".lowercase(Locale.US)
            combined.contains("most relevant") ||
                combined.contains("new activity") ||
                combined.contains("all subscriptions") ||
                combined.contains("notification settings") ||
                combined == "a-z" ||
                combined == "a–z" ||
                combined.contains("unsubscribe")
        }

        val out = mutableListOf<String>()
        val seen = hashSetOf<String>()

        fun emit(raw: String) {
            val cleaned = cleanAccessibilityChannelName(raw) ?: return
            if (seen.add(cleaned.lowercase(Locale.US))) {
                out.add(cleaned)
            }
        }

        // Pass 1: High-confidence viewIds, subscription avatar descriptions, and row-context items
        for (n in nodes) {
            val lowerId = n.viewId.lowercase(Locale.US)
            if (CHANNEL_VIEW_ID_HINTS.any { lowerId.contains(it) }) {
                if (n.text.isNotBlank()) emit(n.text)
                else if (n.contentDesc.isNotBlank()) emit(n.contentDesc)
                continue
            }
            if (n.contentDesc.isNotBlank() && SUB_DESC_CUE_RE.containsMatchIn(n.contentDesc)) {
                emit(n.contentDesc)
                continue
            }
            if (n.isChannelRowContext) {
                if (n.text.isNotBlank()) emit(n.text)
                else if (n.contentDesc.isNotBlank()) emit(n.contentDesc)
            }
        }

        // Pass 2: Fallback on the All Subscriptions list if YouTube obfuscated viewIds
        if (out.isEmpty() && looksLikeAllSubsScreen) {
            for (n in nodes) {
                val candidate = n.text.ifBlank { n.contentDesc }.trim()
                if (candidate.length in 2..45) {
                    emit(candidate)
                }
            }
        }

        return out
    }

    private fun cleanAccessibilityChannelName(raw: String): String? {
        var s = raw.trim().replace(Regex("\\s+"), " ")
        if (s.isEmpty()) return null
        s = DESC_STATUS_SUFFIX_RE.replace(s, "").trim()
        // Strip leading "Go to channel " or trailing " channel"
        s = s.removePrefix("Go to channel ").removePrefix("go to channel ").trim()
        if (s.length !in 2..55) return null
        val lower = s.lowercase(Locale.US)
        if (lower in YOUTUBE_UI_STOPWORDS) return null
        if (DURATION_RE.matches(s)) return null
        if (PURE_NUM_SYM_RE.matches(s)) return null
        if (NOISE_META_RE.containsMatchIn(s)) return null
        if (lower.startsWith("http://") || lower.startsWith("https://")) return null
        return s
    }

    fun classifyChannel(
        id: String,
        handle: String,
        name: String,
        description: String
    ): ScannedChannel {
        val cleanName = name.trim().ifBlank { handle.trim().ifBlank { id.trim() } }
        val titleAndHandle = "${cleanName.lowercase(Locale.US)} ${handle.lowercase(Locale.US)}"
        val fullText = "$titleAndHandle ${description.lowercase(Locale.US)}"

        val strongEduTitle = STRONG_EDU_KEYWORDS.firstOrNull { containsKeyword(titleAndHandle, it) }
        val strongEduAny = strongEduTitle ?: STRONG_EDU_KEYWORDS.firstOrNull { containsKeyword(fullText, it) }
        val generalEdu = GENERAL_EDU_KEYWORDS.firstOrNull { containsKeyword(fullText, it) }
        val distraction = DISTRACTION_KEYWORDS.firstOrNull { containsKeyword(fullText, it) }

        val (isEdu, reason) = when {
            strongEduTitle != null -> true to strongEduTitle
            distraction != null -> false to "Excluded: $distraction"
            strongEduAny != null -> true to strongEduAny
            generalEdu != null -> true to generalEdu
            else -> false to ""
        }

        return ScannedChannel(
            id = id.trim(),
            handle = handle.trim().lowercase(Locale.US),
            name = cleanName,
            description = description.trim().take(200),
            isEducational = isEdu,
            matchedReason = reason
        )
    }

    fun parseScannedChannelsJson(rawJson: String): List<ScannedChannel> {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) return emptyList()
        val arr = JSONArray(trimmed)
        val seen = LinkedHashSet<String>()
        val out = mutableListOf<ScannedChannel>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val id = obj.optString("id", "").trim()
            val handle = obj.optString("handle", "").trim()
            val name = obj.optString("name", "").trim()
            val desc = obj.optString("description", "").trim()
            val key = (id.ifEmpty { handle.ifEmpty { name } }).lowercase(Locale.US)
            if (key.isEmpty() || !seen.add(key)) continue
            out.add(classifyChannel(id, handle, name, desc))
        }
        return out.sortedWith(compareByDescending<ScannedChannel> { it.isEducational }.thenBy { it.name.lowercase(Locale.US) })
    }

    fun parseImportFile(content: String): ImportChannelsResult {
        val trimmed = content.trim().removePrefix("\uFEFF")
        require(trimmed.isNotEmpty()) { "Selected file is empty." }

        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            val channels = parseBackupJson(trimmed)
            require(channels.isNotEmpty()) { "No YouTube channels found in this JSON file." }
            return ImportChannelsResult("FocusGuard Backup JSON", channels)
        }

        val csvChannels = parseTakeoutCsv(trimmed)
        require(csvChannels.isNotEmpty()) { "No channels found. Select a FocusGuard backup .json or Google Takeout subscriptions.csv." }
        return ImportChannelsResult("YouTube Subscriptions CSV", csvChannels)
    }

    private fun parseBackupJson(trimmed: String): List<ScannedChannel> {
        val arr: JSONArray = if (trimmed.startsWith("[")) {
            JSONArray(trimmed)
        } else {
            val root = JSONObject(trimmed)
            val yt = root.optJSONObject("youtube")
            yt?.optJSONArray("whitelistedChannels")
                ?: root.optJSONArray("whitelistedChannels")
                ?: root.optJSONArray("channels")
                ?: JSONArray()
        }
        val seen = LinkedHashSet<String>()
        val out = mutableListOf<ScannedChannel>()
        for (i in 0 until arr.length()) {
            val item = arr.opt(i) ?: continue
            var id = ""
            var handle = ""
            var name = ""
            var desc = ""
            if (item is JSONObject) {
                id = item.optString("id", "").trim()
                handle = item.optString("handle", "").trim()
                name = item.optString("name", "").trim()
                desc = item.optString("description", "").trim()
            } else if (item is String) {
                name = item.trim()
            }
            val display = name.ifEmpty { handle.ifEmpty { id } }
            val key = display.lowercase(Locale.US)
            if (key.isEmpty() || !seen.add(key)) continue
            out.add(
                ScannedChannel(
                    id = id,
                    handle = handle.lowercase(Locale.US),
                    name = display,
                    description = desc.take(200),
                    isEducational = true,
                    matchedReason = "FocusGuard Backup"
                )
            )
        }
        return out.sortedBy { it.name.lowercase(Locale.US) }
    }

    private fun parseTakeoutCsv(text: String): List<ScannedChannel> {
        val lines = text.split(Regex("\\r?\\n")).filter { it.isNotBlank() }
        if (lines.isEmpty()) return emptyList()

        val header = parseCsvRow(lines.first()).map { it.trim().lowercase(Locale.US) }
        val hasHeader = header.any { it.contains("channel") || it.contains("title") || it.contains("name") }
        val idIdx = header.indexOfFirst { it.contains("id") }.let { if (it >= 0) it else 0 }
        val titleIdx = header.indexOfFirst { it.contains("title") || it.contains("name") }
            .let { if (it >= 0) it else if (header.size >= 3) 2 else 0 }

        val startRow = if (hasHeader) 1 else 0
        val seen = LinkedHashSet<String>()
        val out = mutableListOf<ScannedChannel>()

        for (i in startRow until lines.size) {
            val cols = parseCsvRow(lines[i])
            if (cols.isEmpty()) continue
            val rawTitle = cols.getOrElse(titleIdx) { cols.last() }.trim()
            val rawId = if (cols.size > idIdx && idIdx != titleIdx) cols[idIdx].trim() else ""
            if (rawTitle.isEmpty()) continue
            val key = (rawId.ifEmpty { rawTitle }).lowercase(Locale.US)
            if (!seen.add(key)) continue
            out.add(classifyChannel(rawId, "", rawTitle, ""))
        }
        return out.sortedWith(compareByDescending<ScannedChannel> { it.isEducational }.thenBy { it.name.lowercase(Locale.US) })
    }

    private fun parseCsvRow(line: String): List<String> {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < line.length) {
            val ch = line[i]
            if (inQuotes) {
                if (ch == '"') {
                    if (i + 1 < line.length && line[i + 1] == '"') {
                        cur.append('"')
                        i++
                    } else {
                        inQuotes = false
                    }
                } else {
                    cur.append(ch)
                }
            } else {
                when (ch) {
                    '"' -> inQuotes = true
                    ',' -> {
                        out.add(cur.toString())
                        cur.setLength(0)
                    }
                    else -> cur.append(ch)
                }
            }
            i++
        }
        out.add(cur.toString())
        return out
    }

    private fun containsKeyword(haystack: String, keyword: String): Boolean {
        val k = keyword.trim().lowercase(Locale.US)
        if (k.isEmpty()) return false
        if (k.length <= 4 && k.all { it.isLetterOrDigit() }) {
            return Regex("(?<![a-z0-9])${Regex.escape(k)}(?![a-z0-9])").containsMatchIn(haystack)
        }
        return haystack.contains(k)
    }
}
