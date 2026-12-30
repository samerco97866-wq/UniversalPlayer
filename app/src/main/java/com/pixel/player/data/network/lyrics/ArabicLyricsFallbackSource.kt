package com.pixel.player.data.network.lyrics

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import timber.log.Timber
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

/**
 * Additional lyrics fallback source tailored for Arabic and international songs
 * when LRCLIB does not return a match.
 *
 * Queries lyrics.ovh (no API key required) using both the original and Arabic-normalized
 * title/artist strings, and returns results formatted as [LrcLibResponse].
 */
object ArabicLyricsFallbackSource {
    private const val TAG = "ArabicLyricsFallback"
    private const val LYRICS_OVH_BASE = "https://api.lyrics.ovh/v1"

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    private val ARABIC_CHAR_REGEX = Regex("[\\u0600-\\u06FF\\u0750-\\u077F\\u08A0-\\u08FF]")
    private val ARABIC_DIACRITICS_REGEX = Regex("[\\u0610-\\u061A\\u064B-\\u065F\\u0670\\u06D6-\\u06ED\\u0640]")
    private val NOISE_WORDS_REGEX = Regex(
        "(?i)\\b(official\\s*(music\\s*)?video|official\\s*audio|lyric(s)?\\s*video|hd|4k|mp3)\\b|" +
            "(فيديو\\s*كليب|كلمات\\s*أغنية|كلمات\\s*اغنية|كلمات|أغنية|اغنية|الاصلية|الأصلية|حصرية|حصريا|رسمي|نسخة\\s*أصلية|نسخه\\s*اصليه)"
    )
    private val BRACKETS_REGEX = Regex("\\s*[(\\[{][^)\\]}]*[)\\]}]\\s*")
    private val MULTI_SPACE_REGEX = Regex("\\s+")

    fun containsArabic(text: String?): Boolean =
        !text.isNullOrBlank() && ARABIC_CHAR_REGEX.containsMatchIn(text)

    /**
     * Normalizes Arabic characters and removes diacritics, tatweel, brackets,
     * and common video/title noise words so search queries match more reliably.
     */
    fun normalizeArabicQuery(input: String): String =
        input
            .replace(ARABIC_DIACRITICS_REGEX, "")
            .replace(BRACKETS_REGEX, " ")
            .replace(NOISE_WORDS_REGEX, " ")
            .replace('أ', 'ا')
            .replace('إ', 'ا')
            .replace('آ', 'ا')
            .replace('ى', 'ي')
            .replace('ة', 'ه')
            .replace('ؤ', 'و')
            .replace('ئ', 'ي')
            .replace(MULTI_SPACE_REGEX, " ")
            .trim()

    /**
     * Looks up plain lyrics on lyrics.ovh using the given [title] and [artist].
     * Tries the exact pair first, then a normalized Arabic variant if different.
     */
    fun fetchFromLyricsOvh(
        title: String,
        artist: String?,
        album: String? = null,
        durationSeconds: Double = 0.0,
    ): LrcLibResponse? {
        val cleanTitle = title.trim()
        val cleanArtist = artist?.trim().orEmpty()
        if (cleanTitle.isEmpty() || cleanArtist.isEmpty()) return null

        val attempts = buildList {
            add(cleanArtist to cleanTitle)
            val normArtist = normalizeArabicQuery(cleanArtist)
            val normTitle = normalizeArabicQuery(cleanTitle)
            if (normArtist.isNotEmpty() && normTitle.isNotEmpty() && (normArtist != cleanArtist || normTitle != cleanTitle)) {
                add(normArtist to normTitle)
            }
        }

        for ((candidateArtist, candidateTitle) in attempts) {
            val encodedArtist = encodePathSegment(candidateArtist)
            val encodedTitle = encodePathSegment(candidateTitle)
            val url = "$LYRICS_OVH_BASE/$encodedArtist/$encodedTitle"
            try {
                val request = Request.Builder()
                    .url(url)
                    .header("User-Agent", "UniversalPlayer/1.0 (Android)")
                    .get()
                    .build()
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@use
                    val body = response.body?.string().orEmpty()
                    if (body.isBlank()) return@use
                    val lyricsText = JSONObject(body)
                        .optString("lyrics")
                        .replace("\r\n", "\n")
                        .replace("\r", "\n")
                        .trim()
                    if (lyricsText.length >= 20) {
                        return LrcLibResponse(
                            id = (candidateArtist + candidateTitle).hashCode() and 0x7FFFFFFF,
                            name = cleanTitle,
                            artistName = cleanArtist,
                            albumName = album?.trim().orEmpty(),
                            duration = durationSeconds,
                            plainLyrics = lyricsText,
                            syncedLyrics = null,
                        )
                    }
                }
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "lyrics.ovh lookup failed for '$candidateArtist - $candidateTitle'")
            }
        }
        return null
    }

    private fun encodePathSegment(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name()).replace("+", "%20")
}
