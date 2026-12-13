package com.focusguard.app.core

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

    /**
     * Injected into the in-app YouTube WebView on https://www.youtube.com/feed/channels.
     * Mirrors extension/yt-subs-parser.js + extension/background.js pagination using the WebView's own session.
     */
    val WEBVIEW_SCAN_JS: String = """
        (async function() {
          const bridge = window.FocusGuardScanner;
          if (!bridge) return;
          try {
            const readText = (f) => {
              if (!f) return '';
              if (typeof f === 'string') return f.trim();
              if (typeof f.simpleText === 'string') return f.simpleText.trim();
              if (Array.isArray(f.runs)) return f.runs.map(r => (r && r.text) || '').join('').trim();
              return '';
            };
            const CHANNEL_KEYS = new Set(['expandedShelfContentsRenderer','gridRenderer','itemSectionRenderer','appendContinuationItemsAction']);
            const getToken = (n) => {
              const t1 = n && n.continuationItemRenderer && n.continuationItemRenderer.continuationEndpoint && n.continuationItemRenderer.continuationEndpoint.continuationCommand && n.continuationItemRenderer.continuationEndpoint.continuationCommand.token;
              if (typeof t1 === 'string' && t1) return t1;
              const t2 = n && n.nextContinuationData && n.nextContinuationData.continuation;
              if (typeof t2 === 'string' && t2) return t2;
              const t3 = n && n.reloadContinuationData && n.reloadContinuationData.continuation;
              if (typeof t3 === 'string' && t3) return t3;
              return '';
            };
            const collect = (root) => {
              const channels = [];
              const seen = new Set();
              let prefTok = '', fallTok = '';
              const walk = (node, inList) => {
                if (!node || typeof node !== 'object') return;
                if (Array.isArray(node)) {
                  const hasCh = inList || node.some(x => x && typeof x === 'object' && (x.channelRenderer || x.compactChannelRenderer));
                  for (const item of node) walk(item, hasCh);
                  return;
                }
                const cr = node.channelRenderer || node.compactChannelRenderer;
                if (cr && typeof cr === 'object') {
                  const id = typeof cr.channelId === 'string' ? cr.channelId.trim() : '';
                  const name = readText(cr.title) || readText(cr.displayName);
                  const canon = String((cr.navigationEndpoint && cr.navigationEndpoint.browseEndpoint && cr.navigationEndpoint.browseEndpoint.canonicalBaseUrl) || '');
                  const hm = canon.match(/@[A-Za-z0-9._-]+/);
                  const handle = hm ? hm[0].toLowerCase() : '';
                  const description = readText(cr.descriptionSnippet).slice(0, 200);
                  const key = id || handle || name;
                  if (key && !seen.has(key)) {
                    seen.add(key);
                    channels.push({ id, handle, name: name || handle || id, description });
                  }
                }
                const tok = getToken(node);
                if (tok) {
                  if (inList && !prefTok) prefTok = tok;
                  else if (!fallTok) fallTok = tok;
                }
                for (const k of Object.keys(node)) {
                  const v = node[k];
                  if (v && typeof v === 'object') walk(v, inList || CHANNEL_KEYS.has(k));
                }
              };
              walk(root, false);
              return { channels, continuation: prefTok || fallTok };
            };
            const extractJson = (html, marker) => {
              const idx = html.indexOf(marker);
              if (idx === -1) return null;
              const start = html.indexOf('{', idx + marker.length);
              if (start === -1) return null;
              let depth = 0, inStr = false, esc = false;
              for (let i = start; i < html.length; i++) {
                const c = html[i];
                if (inStr) {
                  if (esc) esc = false;
                  else if (c === '\\') esc = true;
                  else if (c === '"') inStr = false;
                  continue;
                }
                if (c === '"') inStr = true;
                else if (c === '{') depth++;
                else if (c === '}') {
                  depth--;
                  if (depth === 0) {
                    try { return JSON.parse(html.slice(start, i + 1)); } catch { return null; }
                  }
                }
              }
              return null;
            };
            const getCookie = (name) => {
              const parts = (document.cookie || '').split(';');
              for (const p of parts) {
                const idx = p.indexOf('=');
                if (idx > 0 && p.slice(0, idx).trim() === name) return p.slice(idx + 1).trim();
              }
              return '';
            };
            const buildAuth = async (origin) => {
              const sap = getCookie('__Secure-3PAPISID') || getCookie('SAPISID');
              if (!sap || !crypto || !crypto.subtle) return '';
              const ts = Math.floor(Date.now() / 1000);
              const bytes = new TextEncoder().encode(ts + ' ' + sap + ' ' + origin);
              const digest = await crypto.subtle.digest('SHA-1', bytes);
              const hex = Array.from(new Uint8Array(digest)).map(b => b.toString(16).padStart(2, '0')).join('');
              return 'SAPISIDHASH ' + ts + '_' + hex;
            };

            const ytcfgData = (window.ytcfg && window.ytcfg.data_) || {};
            const loggedInFlag = ytcfgData.LOGGED_IN;
            const hasCookie = Boolean(getCookie('__Secure-3PAPISID') || getCookie('SAPISID'));
            if (loggedInFlag === false && !hasCookie) {
              bridge.onScanError('Please sign in to your YouTube account above first, then tap Scan Subscriptions.');
              return;
            }

            let initialData = window.ytInitialData || null;
            let apiKey = ytcfgData.INNERTUBE_API_KEY || '';
            let clientVersion = ytcfgData.INNERTUBE_CLIENT_VERSION || '2.20260101.00.00';
            let sessionIndex = String(ytcfgData.SESSION_INDEX || '0');
            let visitorData = ytcfgData.VISITOR_DATA || '';
            const origin = location.origin || 'https://www.youtube.com';

            if (!location.pathname.includes('/feed/channels') || !initialData) {
              const r = await fetch(origin + '/feed/channels', { credentials: 'include' });
              if (!r.ok) throw new Error('YouTube returned HTTP ' + r.status);
              const html = await r.text();
              if (/"LOGGED_IN":false/.test(html) && !hasCookie) {
                bridge.onScanError('Please sign in to your YouTube account above first, then tap Scan Subscriptions.');
                return;
              }
              initialData = extractJson(html, 'var ytInitialData = ') || extractJson(html, 'window["ytInitialData"] = ');
              const km = html.match(/"INNERTUBE_API_KEY":"([^"]+)"/);
              const vm = html.match(/"INNERTUBE_CLIENT_VERSION":"([^"]+)"/);
              const sm = html.match(/"SESSION_INDEX":"([^"]+)"/);
              const vis = html.match(/"VISITOR_DATA":"([^"]+)"/);
              if (km) apiKey = km[1];
              if (vm) clientVersion = vm[1];
              if (sm) sessionIndex = sm[1];
              if (vis) visitorData = vis[1];
            }

            const all = new Map();
            let continuation = '';
            if (initialData) {
              const first = collect(initialData);
              for (const ch of first.channels) all.set(ch.id || ch.handle || ch.name, ch);
              continuation = first.continuation;
              bridge.onScanProgress(all.size);
            }

            const authHeader = await buildAuth(origin);
            let pages = 1;
            const seenTokens = new Set();
            while (continuation && apiKey && authHeader && pages < 25 && !seenTokens.has(continuation)) {
              seenTokens.add(continuation);
              pages++;
              const headers = {
                'Content-Type': 'application/json',
                'Authorization': authHeader,
                'X-Goog-AuthUser': sessionIndex,
                'X-Origin': origin
              };
              if (visitorData) headers['X-Goog-Visitor-Id'] = visitorData;
              const resp = await fetch(origin + '/youtubei/v1/browse?key=' + encodeURIComponent(apiKey), {
                method: 'POST',
                credentials: 'include',
                headers,
                body: JSON.stringify({
                  context: { client: { clientName: 'WEB', clientVersion } },
                  continuation
                })
              });
              if (!resp.ok) break;
              const pageJson = await resp.json();
              const next = collect(pageJson);
              for (const ch of next.channels) all.set(ch.id || ch.handle || ch.name, ch);
              bridge.onScanProgress(all.size);
              if (next.channels.length === 0) break;
              continuation = next.continuation;
            }

            // DOM fallback if YouTube served a different layout
            if (all.size === 0) {
              const nodes = document.querySelectorAll('ytd-channel-renderer, ytm-compact-channel-renderer');
              nodes.forEach((el) => {
                const titleEl = el.querySelector('#text.ytd-channel-name, #channel-title, h4, .compact-media-item-headline');
                const descEl = el.querySelector('#description, .compact-media-item-stats');
                const linkEl = el.querySelector('a[href*="/@"], a[href*="/channel/"]');
                const name = (titleEl && titleEl.textContent || '').trim();
                const href = (linkEl && linkEl.getAttribute('href') || '').trim();
                const hm = href.match(/@[A-Za-z0-9._-]+/);
                const idm = href.match(/UC[A-Za-z0-9_-]{20,}/);
                const id = idm ? idm[0] : '';
                const handle = hm ? hm[0].toLowerCase() : '';
                const description = (descEl && descEl.textContent || '').trim().slice(0, 200);
                if (name) all.set(id || handle || name, { id, handle, name, description });
              });
            }

            if (all.size === 0) {
              bridge.onScanError('No subscribed channels found. Make sure you are signed into YouTube on the Subscriptions page above.');
              return;
            }
            bridge.onScanComplete(JSON.stringify(Array.from(all.values())));
          } catch (err) {
            bridge.onScanError((err && err.message) ? String(err.message) : 'Subscription scan failed.');
          }
        })();
    """.trimIndent()
}
