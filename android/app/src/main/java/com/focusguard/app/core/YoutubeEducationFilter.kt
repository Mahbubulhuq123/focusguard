package com.focusguard.app.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

enum class WatchEducationVerdict {
    EDUCATIONAL,
    DISTRACTION,
    AMBIGUOUS
}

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

    private val WATCH_DISTRACTION_KEYWORDS = DISTRACTION_KEYWORDS + listOf(
        "teaser", "official video", "official audio", "lyrical", "song", "gaan", "gaana", "reels",
        "ipl", "bpl", "fifa", "goals", "ufc", "boxing", "street food", "recipe", "cooking",
        "unboxing", "minecraft", "gta", "bgmi", "fortnite", "roblox", "episode", "season",
        "podcast", "challenge", "24 hours", "100 days", "try not to laugh", "stand up", "standup",
        "skit", "parody", "whatsapp status", "love story", "romantic", "breakup", "horror", "ghost",
        "motovlog", "travel vlog", "shopping", "haul", "makeup", "fashion", "pranking", "roasting",
        "biryani", "phone review", "gadget review", "movie review", "car review"
    )

    // Strict, unambiguous watch keywords ONLY (excludes loose words like "class", "school", "college",
    // "history", "english", "podcast", "how to ", "tech", "skill", "career", "doctor", "explained", "learn", "study").
    private val STRICT_WATCH_EDU_KEYWORDS = listOf(
        "python", "javascript", "typescript", "kotlin", "java", "c++", "c#", "rust", "golang",
        "sql", "html", "css", "react", "nextjs", "next.js", "nodejs", "node.js", "flutter",
        "android studio", "jetpack compose", "docker", "kubernetes", "linux", "git", "github",
        "dsa", "leetcode", "codeforces", "competitive programming", "data structure",
        "data structures", "algorithm", "algorithms", "system design", "backend", "frontend",
        "full stack", "fullstack", "web development", "app development", "machine learning",
        "deep learning", "artificial intelligence", "neural network", "llm", "rest api",
        "mongodb", "postgresql", "postgres", "firebase", "aws", "cloud computing",
        "cybersecurity", "ethical hacking", "operating system", "compiler",
        "microservices", "devops", "coding", "programming", "software engineering",
        "crash course", "crashcourse", "full course", "bootcamp", "tutorial", "tutorials",
        "coding interview", "system design interview", "spring boot", "django", "fastapi",
        "tailwind", "powershell", "regex", "object oriented", "recursion", "dynamic programming",
        "binary search", "graph theory", "coroutines",
        "lecture", "lectures", "physics", "chemistry", "biology", "mathematics", "maths",
        "calculus", "algebra", "geometry", "trigonometry", "statistics", "probability",
        "thermodynamics", "organic chemistry", "electromagnetism", "anatomy", "physiology",
        "pathology", "pharmacology", "syllabus", "past paper", "one shot", "oneshot", "mcq",
        "ielts", "hsc", "ssc", "buet", "admission", "neet", "jee", "upsc", "bcs", "gre", "sat", "gate",
        "khan academy", "3blue1brown", "10 minute school", "10ms", "udvash", "shikho", "apars",
        "physics wallah", "apna college", "freecodecamp", "neso academy", "nptel",
        "mit opencourseware", "ted-ed", "veritasium", "kurzgesagt",
        "quran", "tafsir", "tafseer", "hadith", "hadeeth", "fiqh", "seerah", "aqeedah", "khutbah",
        "islamic lecture", "zakir naik", "nouman ali", "ahmadullah", "mizanur rahman", "abu taw haa",
        "লেকচার", "টিউটোরিয়াল", "প্রোগ্রামিং", "কোডিং", "পদার্থবিজ্ঞান", "রসায়ন", "গণিত",
        "জীববিজ্ঞান", "ব্যাকরণ", "সাজেশন", "ভর্তি পরীক্ষা", "তাফসির", "হাদিস", "কুরআন"
    )

    private val ASCII_WORD_RE = Regex("^[a-z0-9 ]+$")
    private val VIDEO_RENDERER_ID_RE = Regex("\"videoRenderer\"\\s*:\\s*\\{\\s*\"videoId\"\\s*:\\s*\"([A-Za-z0-9_-]{11})\"")
    private val WATCH_TITLE_JSON_RE = Regex("\"title\"\\s*:\\s*\"([^\"]{2,160})\"")
    private val WATCH_AUTHOR_JSON_RE = Regex("\"author\"\\s*:\\s*\"([^\"]{2,80})\"")

    private val WATCH_ACTION_STOPWORDS = setOf(
        "subscribe", "subscribed", "unsubscribe", "like", "dislike", "share", "remix",
        "download", "save", "join", "clip", "thanks", "report", "more", "show more",
        "description", "transcript", "comments", "live chat", "super thanks", "stop ads"
    )

    private val WATCH_META_LINE_RE = Regex(
        "^(?:[\\d.,]+\\s*[kmb]?\\s*(?:views?|subscribers?|likes?|comments?)|\\d+\\s*(?:second|minute|hour|day|week|month|year)s?\\s+ago|premiered\\b|streamed\\b|live\\b)",
        RegexOption.IGNORE_CASE
    )
    private val VIDEO_ID_JSON_RE = Regex("\"videoId\"\\s*:\\s*\"([A-Za-z0-9_-]{11})\"")
    private val CATEGORY_JSON_RE = Regex("\"category\"\\s*:\\s*\"([^\"]+)\"")
    private val OG_TITLE_META_RE = Regex("<meta\\s+property=[\"']og:title[\"']\\s+content=[\"']([^\"']{1,120})[\"']", RegexOption.IGNORE_CASE)
    private val VANITY_HANDLE_RE = Regex("\"(?:vanityChannelUrl|canonicalBaseUrl)\"\\s*:\\s*\"(?:https?:\\\\?/\\\\?/www\\.youtube\\.com)?\\\\?/(@[A-Za-z0-9._-]+)\"", RegexOption.IGNORE_CASE)
    private val CHANNEL_TITLE_META_RE = Regex("\"channelMetadataRenderer\"\\s*:\\s*\\{\\s*\"title\"\\s*:\\s*\"([^\"]{1,120})\"")
    private val HANDLE_ONLY_RE = Regex("^@[A-Za-z0-9._-]{2,60}$")
    private val HANDLE_IN_TEXT_RE = Regex("(@[A-Za-z0-9._-]{2,60})")
    private val CHANNEL_ID_RE = Regex("^UC[\\w-]{22}$")
    private val DISPLAY_AND_HANDLE_RE = Regex("^(.+?)\\s*\\((@[^()\\s]+)\\)$")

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
            if (HANDLE_ONLY_RE.matches(cleaned) && out.isNotEmpty() && !out.last().startsWith("@") && !out.last().contains("(@")) {
                out[out.lastIndex] = formatChannelEntry(out.last(), cleaned)
                seen.add(cleaned.lowercase(Locale.US))
                return
            }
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
            val normHandle = normalizeHandle(handle)
            val key = display.lowercase(Locale.US)
            if (key.isEmpty() || !seen.add(key)) continue
            out.add(
                ScannedChannel(
                    id = id,
                    handle = normHandle,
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

    fun formatChannelEntry(name: String, handle: String = "", id: String = ""): String {
        val cleanName = name.trim().replace(Regex("\\s+"), " ")
        val cleanHandle = normalizeHandle(handle)
        if (cleanName.isNotEmpty() && cleanHandle.isNotEmpty()) {
            if (cleanName.equals(cleanHandle, ignoreCase = true)) return cleanHandle
            if (cleanName.contains("($cleanHandle)", ignoreCase = true)) return cleanName
            return "$cleanName ($cleanHandle)"
        }
        return cleanName.ifEmpty { cleanHandle.ifEmpty { id.trim() } }
    }

    internal fun parseChannelDisplayFromHtml(html: String, fallbackInput: String): String {
        val rawTitle = OG_TITLE_META_RE.find(html)?.groupValues?.get(1)
            ?: CHANNEL_TITLE_META_RE.find(html)?.groupValues?.get(1)
            ?: ""
        val decodedTitle = decodeHtmlAndJsonTitle(rawTitle)
            .takeUnless { it.equals("YouTube", ignoreCase = true) }
            .orEmpty()
        val parsedHandle = VANITY_HANDLE_RE.find(html)?.groupValues?.get(1)
            ?: HANDLE_IN_TEXT_RE.find(fallbackInput)?.groupValues?.get(1)
            ?: ""
        if (decodedTitle.isEmpty() && parsedHandle.isEmpty()) return fallbackInput.trim()
        return formatChannelEntry(decodedTitle, parsedHandle, fallbackInput)
    }

    fun resolveChannelDisplayLabel(rawInput: String): String {
        val clean = rawInput.trim().replace(Regex("\\s+"), " ")
        if (clean.isEmpty()) return ""
        if (DISPLAY_AND_HANDLE_RE.matches(clean)) return clean

        val lower = clean.lowercase(Locale.US)
        val isUrl = lower.contains("youtube.com/") || lower.contains("youtu.be/")
        val isHandle = HANDLE_ONLY_RE.matches(clean)
        val isChannelId = CHANNEL_ID_RE.matches(clean)
        if (!isUrl && !isHandle && !isChannelId) return clean

        val targetUrl = when {
            isHandle -> "https://www.youtube.com/$clean"
            isChannelId -> "https://www.youtube.com/channel/$clean"
            lower.startsWith("http://") || lower.startsWith("https://") -> clean
            else -> "https://$clean"
        }
        val fetched = runCatching {
            val html = fetchYoutubeSnippet(targetUrl, maxBytes = 256 * 1024, stopRegex = VANITY_HANDLE_RE)
            if (html != null) parseChannelDisplayFromHtml(html, clean) else null
        }.getOrNull()
        if (!fetched.isNullOrBlank()) return fetched

        // Offline fallback: strip full URL down to clean @handle if present
        val fallbackHandle = HANDLE_IN_TEXT_RE.find(clean)?.groupValues?.get(1)
        return if (isUrl && !fallbackHandle.isNullOrBlank()) normalizeHandle(fallbackHandle) else clean
    }

    private fun normalizeHandle(raw: String): String {
        val trimmed = raw.trim().lowercase(Locale.US)
        if (trimmed.isEmpty()) return ""
        val withAt = if (trimmed.startsWith("@")) trimmed else "@$trimmed"
        return if (HANDLE_ONLY_RE.matches(withAt)) withAt else ""
    }

    private fun decodeHtmlAndJsonTitle(raw: String): String =
        raw.replace("\\u0026", "&")
            .replace("&amp;", "&")
            .replace("&#39;", "'")
            .replace("&quot;", "\"")
            .replace("\\\"", "\"")
            .trim()

    fun isAllowedYoutubeCategory(category: String, pageText: String = ""): Boolean {
        val clean = category.trim()
            .replace("\\u0026", "&")
            .replace("&amp;", "&")
            .lowercase(Locale.US)
        if (clean == "education") return true
        if (clean == "science & technology") {
            val meta = pageText.trim().lowercase(Locale.US)
            if (meta.isEmpty()) return true
            if (WATCH_DISTRACTION_KEYWORDS.any { containsStrictWord(meta, it) }) return false
            return STRICT_WATCH_EDU_KEYWORDS.any { containsStrictWord(meta, it) } ||
                containsStrictWord(meta, "science") ||
                containsStrictWord(meta, "engineering") ||
                containsStrictWord(meta, "computer")
        }
        return false
    }

    fun classifyWatchTexts(contentTexts: List<String>): WatchEducationVerdict {
        val meaningful = filterMeaningfulWatchTexts(contentTexts)
        if (meaningful.isEmpty()) return WatchEducationVerdict.AMBIGUOUS
        val haystack = meaningful.joinToString(" ").lowercase(Locale.US)

        // Distraction keywords ALWAYS block first — never overridden by loose words like "school" or "class".
        if (WATCH_DISTRACTION_KEYWORDS.any { containsStrictWord(haystack, it) }) {
            return WatchEducationVerdict.DISTRACTION
        }
        if (STRICT_WATCH_EDU_KEYWORDS.any { containsStrictWord(haystack, it) }) {
            return WatchEducationVerdict.EDUCATIONAL
        }
        return WatchEducationVerdict.AMBIGUOUS
    }

    fun buildWatchSearchQuery(contentTexts: List<String>): String {
        val meaningful = filterMeaningfulWatchTexts(contentTexts)
        if (meaningful.isEmpty()) return ""
        val picked = mutableListOf<String>()
        val seen = hashSetOf<String>()
        for (item in meaningful) {
            val clean = item.replace(Regex("\\s+"), " ").trim()
            if (clean.length < 2) continue
            if (seen.add(clean.lowercase(Locale.US))) {
                picked.add(clean)
                if (picked.size >= 3) break
            }
        }
        return picked.joinToString(" ").take(120).trim()
    }

    fun verifyVideoCategoryOnline(query: String): Boolean? {
        val clean = query.trim()
        if (clean.length < 3) return null
        return runCatching {
            val encoded = URLEncoder.encode(clean, "UTF-8")
            val searchHtml = fetchYoutubeSnippet(
                "https://www.youtube.com/results?search_query=$encoded",
                maxBytes = 650 * 1024,
                stopRegex = VIDEO_RENDERER_ID_RE
            ) ?: return@runCatching null
            val vidMatch = VIDEO_RENDERER_ID_RE.find(searchHtml)
                ?: VIDEO_ID_JSON_RE.find(searchHtml)
                ?: return@runCatching null
            val videoId = vidMatch.groupValues[1]
            val watchHtml = fetchYoutubeSnippet(
                "https://www.youtube.com/watch?v=$videoId",
                maxBytes = 750 * 1024,
                stopRegex = CATEGORY_JSON_RE
            ) ?: return@runCatching null
            val catMatch = CATEGORY_JSON_RE.find(watchHtml) ?: return@runCatching null
            val titlePart = WATCH_TITLE_JSON_RE.find(watchHtml)?.groupValues?.get(1).orEmpty()
            val authorPart = WATCH_AUTHOR_JSON_RE.find(watchHtml)?.groupValues?.get(1).orEmpty()
            isAllowedYoutubeCategory(catMatch.groupValues[1], "$titlePart $authorPart $clean")
        }.getOrNull()
    }

    private fun filterMeaningfulWatchTexts(contentTexts: List<String>): List<String> {
        val out = mutableListOf<String>()
        for (raw in contentTexts) {
            val s = raw.trim().replace(Regex("\\s+"), " ")
            if (s.length < 2) continue
            val lower = s.lowercase(Locale.US)
            if (lower in WATCH_ACTION_STOPWORDS) continue
            if (lower in YOUTUBE_UI_STOPWORDS) continue
            if (DomainAndYoutubeMatcher.isPlayerControlOnlyText(s)) continue
            if (DURATION_RE.matches(s) || PURE_NUM_SYM_RE.matches(s)) continue
            if (WATCH_META_LINE_RE.containsMatchIn(s)) continue
            out.add(s)
        }
        return out
    }

    private fun fetchYoutubeSnippet(urlStr: String, maxBytes: Int, stopRegex: Regex): String? {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 3000
            readTimeout = 3000
            instanceFollowRedirects = true
            setRequestProperty(
                "User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
            )
            setRequestProperty("Accept-Language", "en-US,en;q=0.9")
        }
        return try {
            if (conn.responseCode !in 200..299) return null
            val sb = StringBuilder()
            BufferedInputStream(conn.inputStream).use { input ->
                val buf = ByteArray(8192)
                var total = 0
                while (total < maxBytes) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                    sb.append(String(buf, 0, n, Charsets.UTF_8))
                    if (stopRegex.containsMatchIn(sb)) break
                }
            }
            sb.toString()
        } finally {
            conn.disconnect()
        }
    }

    private fun containsStrictWord(haystack: String, keyword: String): Boolean {
        val k = keyword.trim().lowercase(Locale.US)
        if (k.isEmpty()) return false
        if (ASCII_WORD_RE.matches(k)) {
            return Regex("(?<![a-z0-9])${Regex.escape(k)}(?![a-z0-9])").containsMatchIn(haystack)
        }
        return haystack.contains(k)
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
