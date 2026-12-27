package io.nekohasekai.sagernet.utils

import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.ktx.USER_AGENT
import io.nekohasekai.sagernet.ktx.app
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import libcore.Libcore
import moe.matsuri.nb4a.utils.Util
import org.json.JSONObject
import java.util.Locale

data class LandingIpInfo(
    val ip: String,
    val country: String,
    val countryCode: String,
    val countryFlag: String,
    val city: String,
    val region: String,
    val isp: String,
    val org: String,
    val asn: String,
    val durationMs: Long,
    val queryTimestamp: Long = System.currentTimeMillis(),
) {
    /** "🇰🇷 KR 1.2.3.4" (blank parts are skipped, e.g. when only the IP is known). */
    val shortText: String
        get() = listOf(countryFlag, countryCode, ip).filter { it.isNotBlank() }.joinToString(" ")

    /** Has more than a bare IP / CDN colo, i.e. a real ISP lookup answered. */
    val isDetailed: Boolean
        get() = isp.isNotBlank() && isp != CLOUDFLARE_EDGE

    companion object {
        const val CLOUDFLARE_EDGE = "Cloudflare Edge"
    }
}

/**
 * Looks up the egress ("landing") IP of the current connection and caches it.
 *
 * Requests go through the local mixed (SOCKS5) inbound, so they follow the normal routing rules
 * and normally leave through the selected node. Several public services are asked in parallel;
 * the first answer is shown at once and replaced if a more detailed one arrives shortly after.
 */
object LandingIpManager {

    private const val CACHE_TTL_MS = 60_000L
    private const val OVERALL_DEADLINE_MS = 2_800L
    private const val DETAIL_GRACE_MS = 600L

    @Volatile
    private var currentCache: LandingIpInfo? = null

    @Volatile
    var cachedProfileId: Long = -1L
        private set

    @Volatile
    private var isQuerying: Boolean = false

    fun clearCache() {
        currentCache = null
        cachedProfileId = -1L
    }

    fun getCachedInfo(): LandingIpInfo? = currentCache

    fun isCurrentlyQuerying(): Boolean = isQuerying

    fun countryCodeToFlagEmoji(countryCode: String?): String {
        if (countryCode == null || countryCode.length != 2) return "🌐"
        val code = countryCode.uppercase()
        if (!code[0].isLetter() || !code[1].isLetter()) return "🌐"
        val firstChar = Character.codePointAt(code, 0) - 0x41 + 0x1F1E6
        val secondChar = Character.codePointAt(code, 1) - 0x41 + 0x1F1E6
        return String(Character.toChars(firstChar)) + String(Character.toChars(secondChar))
    }

    private fun localizeCountry(countryCode: String, fallbackName: String): String {
        if (countryCode.length != 2) return fallbackName
        return runCatching {
            Locale("", countryCode.uppercase()).getDisplayCountry(Locale.getDefault())
                .takeIf { it.isNotBlank() }
        }.getOrNull() ?: fallbackName
    }

    // ---------------------------------------------------------------- profile name -> region

    private class RegionRule(
        val code: String,
        val names: List<String>,
        val aliases: List<String> = emptyList(),
    ) {
        // 2-letter aliases only count as a whole token ("hk-01", "US 2"), never inside a word
        private val aliasRegexes = aliases.map { Regex("(?<![a-z])${Regex.escape(it)}(?![a-z])") }

        fun matches(lowerName: String): Boolean =
            names.any { lowerName.contains(it) } || aliasRegexes.any { it.containsMatchIn(lowerName) }
    }

    private val regionRules = listOf(
        RegionRule("HK", listOf("香港", "hong kong", "hongkong"), listOf("hk")),
        RegionRule("JP", listOf("日本", "japan", "东京", "大阪", "tokyo", "osaka"), listOf("jp")),
        RegionRule("US", listOf("美国", "united states", "洛杉矶", "硅谷", "los angeles", "san jose"), listOf("us", "usa")),
        RegionRule("TW", listOf("台湾", "taiwan", "台北"), listOf("tw")),
        RegionRule("SG", listOf("新加坡", "singapore", "狮城"), listOf("sg")),
        RegionRule("KR", listOf("韩国", "korea", "首尔", "seoul"), listOf("kr")),
        RegionRule("GB", listOf("英国", "united kingdom", "伦敦", "london"), listOf("uk", "gb")),
        RegionRule("DE", listOf("德国", "germany", "法兰克福", "frankfurt"), listOf("de")),
        RegionRule("FR", listOf("法国", "france", "巴黎", "paris"), listOf("fr")),
        RegionRule("CA", listOf("加拿大", "canada"), listOf("ca")),
        RegionRule("AU", listOf("澳大利亚", "australia", "悉尼", "sydney"), listOf("au")),
        RegionRule("RU", listOf("俄罗斯", "russia", "莫斯科", "moscow"), listOf("ru")),
        RegionRule("TR", listOf("土耳其", "turkey"), listOf("tr")),
        RegionRule("AR", listOf("阿根廷", "argentina"), listOf("ar")),
        RegionRule("IN", listOf("印度", "india"), listOf("in")),
        RegionRule("CN", listOf("中国", "china"), listOf("cn")),
    )

    /** Flag + country code guessed from a node name; ("🌐", "") when nothing recognisable. */
    fun parseProfileRegion(name: String): Pair<String, String> {
        if (name.isBlank()) return "🌐" to ""
        // a flag emoji in the name wins (two regional indicator symbols)
        var i = 0
        while (i < name.length) {
            val cp1 = name.codePointAt(i)
            val n1 = Character.charCount(cp1)
            if (cp1 in 0x1F1E6..0x1F1FF && i + n1 < name.length) {
                val cp2 = name.codePointAt(i + n1)
                if (cp2 in 0x1F1E6..0x1F1FF) {
                    val code = "${(cp1 - 0x1F1E6 + 'A'.code).toChar()}${(cp2 - 0x1F1E6 + 'A'.code).toChar()}"
                    return (String(Character.toChars(cp1)) + String(Character.toChars(cp2))) to code
                }
            }
            i += n1
        }
        val lower = name.lowercase()
        regionRules.firstOrNull { it.matches(lower) }?.let {
            return countryCodeToFlagEmoji(it.code) to it.code
        }
        return "🌐" to ""
    }

    /** Shown when no lookup succeeded: guessed region from the node name + a retry hint. */
    fun getProfileFallbackDisplay(profileId: Long): String {
        val name = runCatching { ProfileManager.getProfile(profileId)?.displayName() }
            .getOrNull().orEmpty()
        val (flag, code) = parseProfileRegion(name)
        return app.getString(
            R.string.landing_ip_fallback,
            flag,
            code.ifBlank { app.getString(R.string.landing_ip_node_exit) }
        )
    }

    // ---------------------------------------------------------------- lookups

    private fun createHttpClient(): libcore.HTTPClient {
        return Libcore.newHttpClient().apply {
            modernTLS()
            trySocks5(
                DataStore.mixedPort,
                DataStore.mixedInboundUser,
                DataStore.mixedInboundPass
            )
        }
    }

    private inline fun <T> withClient(block: (libcore.HTTPClient) -> T?): T? {
        var client: libcore.HTTPClient? = null
        return try {
            val created = createHttpClient()
            client = created
            block(created)
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { client?.close() }
        }
    }

    private fun libcore.HTTPClient.fetchString(url: String, ua: String): String {
        val resp = newRequest().apply {
            setURL(url)
            setUserAgent(ua)
        }.execute()
        return Util.getStringBox(resp.contentString)
    }

    private fun fetchIpWhoIs(ua: String, startTime: Long): LandingIpInfo? = withClient { client ->
        val json = JSONObject(client.fetchString("https://ipwho.is/", ua))
        if (!json.optBoolean("success", false)) return@withClient null
        val ip = json.optString("ip").trim()
        if (ip.isBlank()) return@withClient null
        val countryCode = json.optString("country_code").uppercase()
        val conn = json.optJSONObject("connection")
        val org = conn?.optString("org").orEmpty()
        val asnNum = conn?.optInt("asn", 0) ?: 0
        LandingIpInfo(
            ip = ip,
            country = localizeCountry(countryCode, json.optString("country")),
            countryCode = countryCode,
            countryFlag = countryCodeToFlagEmoji(countryCode),
            city = json.optString("city"),
            region = json.optString("region"),
            isp = conn?.optString("isp").orEmpty(),
            org = org,
            asn = if (asnNum > 0) "AS$asnNum $org".trim() else org,
            durationMs = System.currentTimeMillis() - startTime,
        )
    }

    private fun fetchIpSb(ua: String, startTime: Long): LandingIpInfo? = withClient { client ->
        val json = JSONObject(client.fetchString("https://api.ip.sb/geoip", ua))
        val ip = json.optString("ip").trim()
        if (ip.isBlank()) return@withClient null
        val countryCode = json.optString("country_code").uppercase()
        val asnOrg = json.optString("asn_organization")
        val asnNum = json.optInt("asn", 0)
        LandingIpInfo(
            ip = ip,
            country = localizeCountry(countryCode, json.optString("country")),
            countryCode = countryCode,
            countryFlag = countryCodeToFlagEmoji(countryCode),
            city = json.optString("city"),
            region = json.optString("region"),
            isp = json.optString("isp"),
            org = json.optString("organization"),
            asn = if (asnNum > 0) "AS$asnNum $asnOrg".trim() else asnOrg,
            durationMs = System.currentTimeMillis() - startTime,
        )
    }

    private fun fetchIpApi(ua: String, startTime: Long): LandingIpInfo? = withClient { client ->
        val json = JSONObject(
            client.fetchString(
                "http://ip-api.com/json/?fields=status,message,country,countryCode,regionName,city,isp,org,as,query",
                ua
            )
        )
        if (json.optString("status") != "success") return@withClient null
        val ip = json.optString("query").trim()
        if (ip.isBlank()) return@withClient null
        val countryCode = json.optString("countryCode").uppercase()
        LandingIpInfo(
            ip = ip,
            country = localizeCountry(countryCode, json.optString("country")),
            countryCode = countryCode,
            countryFlag = countryCodeToFlagEmoji(countryCode),
            city = json.optString("city"),
            region = json.optString("regionName"),
            isp = json.optString("isp"),
            org = json.optString("org"),
            asn = json.optString("as"),
            durationMs = System.currentTimeMillis() - startTime,
        )
    }

    private fun fetchCloudflare(ua: String, startTime: Long): LandingIpInfo? = withClient { client ->
        var cfIp = ""
        var cfLoc = ""
        var cfColo = ""
        for (line in client.fetchString("https://cloudflare.com/cdn-cgi/trace", ua).lines()) {
            val t = line.trim()
            when {
                t.startsWith("ip=") -> cfIp = t.substring(3).trim()
                t.startsWith("loc=") -> cfLoc = t.substring(4).trim().uppercase()
                t.startsWith("colo=") -> cfColo = t.substring(5).trim().uppercase()
            }
        }
        if (cfIp.isBlank() || cfLoc.isBlank()) return@withClient null
        LandingIpInfo(
            ip = cfIp,
            country = localizeCountry(cfLoc, cfLoc),
            countryCode = cfLoc,
            countryFlag = countryCodeToFlagEmoji(cfLoc),
            city = if (cfColo.isNotBlank()) "Cloudflare ($cfColo)" else "",
            region = "",
            isp = LandingIpInfo.CLOUDFLARE_EDGE,
            org = "Cloudflare Anycast",
            asn = if (cfColo.isNotBlank()) "Cloudflare $cfColo" else "Cloudflare",
            durationMs = System.currentTimeMillis() - startTime,
        )
    }

    private fun fetchIpify(ua: String, startTime: Long): LandingIpInfo? = withClient { client ->
        val ip = JSONObject(client.fetchString("https://api.ipify.org?format=json", ua))
            .optString("ip").trim()
        if (ip.isBlank()) return@withClient null
        LandingIpInfo(
            ip = ip,
            country = "",
            countryCode = "",
            countryFlag = "🌐",
            city = "",
            region = "",
            isp = "",
            org = "",
            asn = "",
            durationMs = System.currentTimeMillis() - startTime,
        )
    }

    // ---------------------------------------------------------------- query

    /**
     * Queries several services in parallel and returns as soon as there is a good answer; slower
     * lookups that are still running are simply ignored when they finish.
     *
     * [onUpdate] is called for every improvement (first answer, then a more detailed one).
     */
    suspend fun queryLandingIp(
        profileId: Long,
        forceRefresh: Boolean = false,
        onUpdate: ((LandingIpInfo) -> Unit)? = null,
    ): Result<LandingIpInfo> = withContext(Dispatchers.IO) {
        if (!DataStore.serviceState.connected) {
            return@withContext Result.failure(IllegalStateException("VPN not connected"))
        }

        if (forceRefresh) {
            clearCache()
        } else {
            val cache = currentCache
            if (cache != null && cachedProfileId == profileId &&
                System.currentTimeMillis() - cache.queryTimestamp < CACHE_TTL_MS
            ) {
                return@withContext Result.success(cache)
            }
            if (isQuerying) {
                cache?.let { return@withContext Result.success(it) }
            }
        }

        isQuerying = true
        val startTime = System.currentTimeMillis()
        val ua = USER_AGENT
        val results = Channel<LandingIpInfo>(Channel.UNLIMITED)
        // detached scope: blocking HTTP calls cannot be interrupted, so do not wait for them
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        try {
            val fetchers = listOf<(String, Long) -> LandingIpInfo?>(
                { u, t -> fetchCloudflare(u, t) },
                { u, t -> fetchIpify(u, t) },
                { u, t -> fetchIpWhoIs(u, t) },
                { u, t -> fetchIpSb(u, t) },
                { u, t -> fetchIpApi(u, t) },
            )
            fetchers.forEach { fetch ->
                scope.launch {
                    fetch(ua, startTime)?.let { results.trySend(it) }
                }
            }

            var best: LandingIpInfo? = null
            var deadline = startTime + OVERALL_DEADLINE_MS
            var graceApplied = false
            while (true) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0) break
                val received = withTimeoutOrNull(remaining) {
                    results.receiveCatching().getOrNull()
                } ?: break

                val current = best
                if (current == null || (!current.isDetailed && received.isDetailed)) {
                    best = received
                    currentCache = received
                    cachedProfileId = profileId
                    onUpdate?.invoke(received)
                }
                if (best!!.isDetailed) break
                if (!graceApplied) {
                    // a bare IP / CDN answer is in: give a detailed lookup a moment to catch up
                    graceApplied = true
                    deadline = minOf(deadline, System.currentTimeMillis() + DETAIL_GRACE_MS)
                }
            }

            best?.let { Result.success(it) }
                ?: Result.failure(Exception("landing IP lookup failed"))
        } catch (e: Throwable) {
            Result.failure(e)
        } finally {
            isQuerying = false
            results.close()
            scope.cancel()
        }
    }
}
