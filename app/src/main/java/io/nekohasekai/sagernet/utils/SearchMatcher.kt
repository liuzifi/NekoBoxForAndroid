package io.nekohasekai.sagernet.utils

import android.icu.text.Transliterator
import android.os.Build
import androidx.annotation.RequiresApi
import java.nio.charset.Charset
import java.text.Normalizer
import java.util.Locale

/**
 * Search matching helper.
 *
 * A text matches a query when:
 *  - the text itself contains the query (case-insensitive), or
 *  - the query is made of latin letters/digits and matches the text's
 *    Chinese pinyin initials (简拼) or full pinyin.
 */
object SearchMatcher {

    private const val CACHE_SIZE = 1024

    private data class PinyinKey(val initials: String, val full: String)

    private val pinyinCache = object : LinkedHashMap<String, PinyinKey>(CACHE_SIZE, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, PinyinKey>?): Boolean {
            return size > CACHE_SIZE
        }
    }

    @JvmStatic
    fun matches(text: String, query: String): Boolean {
        val lowerQuery = query.trim().lowercase(Locale.ROOT)
        if (lowerQuery.isEmpty()) return true
        if (text.lowercase(Locale.ROOT).contains(lowerQuery)) return true

        val compactQuery = StringBuilder()
        for (c in lowerQuery) {
            when {
                c in 'a'..'z' || c in '0'..'9' -> compactQuery.append(c)
                c.isWhitespace() || c == '-' || c == '_' -> Unit
                else -> return false
            }
        }
        if (compactQuery.isEmpty()) return false

        val key = pinyinOf(text)
        val compact = compactQuery.toString()
        return key.initials.contains(compact) || key.full.contains(compact)
    }

    @JvmStatic
    fun pinyinInitials(text: String): String = pinyinOf(text).initials

    private fun pinyinOf(text: String): PinyinKey {
        synchronized(pinyinCache) {
            pinyinCache[text]?.let { return it }
        }
        val key = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            IcuPinyin.build(text) ?: GbPinyin.build(text)
        } else {
            GbPinyin.build(text)
        }
        synchronized(pinyinCache) {
            pinyinCache[text] = key
        }
        return key
    }

    /**
     * Fallback for Android < 10: the first-level (3755) GB2312 Hanzi are ordered by pinyin,
     * so a small boundary table is enough to get the pinyin initial of a character.
     */
    private object GbPinyin {
        private val secPosValueList = intArrayOf(
            1601, 1637, 1833, 2078, 2274, 2302, 2433, 2594, 2787,
            3106, 3212, 3472, 3635, 3722, 3730, 3858, 4027, 4086,
            4390, 4558, 4684, 4925, 5249, 5590
        )
        private val firstLetter = charArrayOf(
            'a', 'b', 'c', 'd', 'e', 'f', 'g', 'h', 'j', 'k', 'l', 'm',
            'n', 'o', 'p', 'q', 'r', 's', 't', 'w', 'x', 'y', 'z'
        )
        private val gbCharset: Charset? = try {
            Charset.forName("GB2312")
        } catch (_: Throwable) {
            null
        }

        fun build(text: String): PinyinKey {
            val builder = StringBuilder(text.length)
            val charset = gbCharset
            for (ch in text) {
                val lower = ch.lowercaseChar()
                if (lower in 'a'..'z' || ch in '0'..'9') {
                    builder.append(lower)
                    continue
                }
                if (charset == null || ch.code < 0x80) continue
                val bytes = try {
                    ch.toString().toByteArray(charset)
                } catch (_: Throwable) {
                    continue
                }
                if (bytes.size != 2) continue
                val high = bytes[0].toInt() and 0xFF
                val low = bytes[1].toInt() and 0xFF
                if (high < 0xB0 || high > 0xD7 || low < 0xA1 || low > 0xFE) continue
                val secPosValue = (high - 0xA0) * 100 + (low - 0xA0)
                for (i in secPosValueList.indices.reversed()) {
                    if (secPosValue >= secPosValueList[i]) {
                        builder.append(firstLetter[i])
                        break
                    }
                }
            }
            val initials = builder.toString()
            return PinyinKey(initials, initials)
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private object IcuPinyin {
        private val transliterator: Transliterator? = try {
            Transliterator.getInstance("Han-Latin")
        } catch (_: Throwable) {
            null
        }
        private val charCache = HashMap<Char, String>()

        fun build(text: String): PinyinKey? {
            val transliterator = transliterator ?: return null
            val initials = StringBuilder(text.length)
            val full = StringBuilder(text.length * 3)
            for (ch in text) {
                val lower = ch.lowercaseChar()
                if (ch.code < 0x80) {
                    if (lower in 'a'..'z' || ch in '0'..'9') {
                        initials.append(lower)
                        full.append(lower)
                    }
                    continue
                }
                if (!isCjk(ch)) continue
                val syllable = syllableOf(transliterator, ch)
                if (syllable.isNotEmpty()) {
                    initials.append(syllable[0])
                    full.append(syllable)
                }
            }
            return PinyinKey(initials.toString(), full.toString())
        }

        private fun isCjk(ch: Char): Boolean {
            val code = ch.code
            return code in 0x4E00..0x9FFF || code in 0x3400..0x4DBF || code in 0xF900..0xFAFF
        }

        private fun syllableOf(transliterator: Transliterator, ch: Char): String {
            synchronized(charCache) {
                charCache[ch]?.let { return it }
            }
            val raw = try {
                transliterator.transliterate(ch.toString())
            } catch (_: Throwable) {
                ""
            }
            val normalized = Normalizer.normalize(raw, Normalizer.Form.NFD)
                .lowercase(Locale.ROOT)
                .filter { it in 'a'..'z' }
            synchronized(charCache) {
                charCache[ch] = normalized
            }
            return normalized
        }
    }
}
