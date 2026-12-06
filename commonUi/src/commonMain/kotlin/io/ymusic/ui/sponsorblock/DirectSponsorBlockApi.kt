package io.ymusic.ui.sponsorblock

import kmpcommon.io.buffer
import kmpcommon.log.Logger
import kmphttp.HttpStatusException
import kmphttp.KmpHttpClient
import kmphttp.RequestBuilder
import kmphttp.asyncSource
import kmphttp.json.JsonReader
import kmphttp.toHttpUrl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import okio.ByteString.Companion.encodeUtf8
import okio.use
import projectcommon.json.arrayOrNull
import projectcommon.json.objects
import projectcommon.json.stringOrNull

/**
 * Segments straight from sponsor.ajay.app, over the privacy API: only the first 4 hex characters of
 * the video id's SHA-256 leave the device. Every category is asked for; the service filters by setting.
 */
class DirectSponsorBlockApi(
    private val client: KmpHttpClient,
    private val userAgent: String,
) : SponsorBlockApi {

    override suspend fun getSkipSegments(videoId: String): GetSkipSegmentsResponse {
        val prefix = videoId.encodeUtf8().sha256().hex().take(PREFIX_LENGTH)
        val categories = SponsorBlockCategory.entries.joinToString(",", "[", "]") { "\"${it.key}\"" }
        val url = "$BASE/$prefix".toHttpUrl().newBuilder()
            .addQueryParameter("categories", categories)
            .addQueryParameter("actionType", "skip")
            .build()
        val request = RequestBuilder().url(url).header("User-Agent", userAgent).get().build()
        return withContext(Dispatchers.IO) {
            client.execute(request).use { response ->
                when {
                    response.code == 404 -> GetSkipSegmentsResponse(emptyList())
                    !response.isSuccessful -> throw HttpStatusException(response.code)
                    else -> {
                        val videos = JsonReader(response.body.asyncSource().buffer()).readArray()
                        GetSkipSegmentsResponse(merge(parse(videos, videoId)))
                    }
                }
            }
        }
    }

    private fun parse(videos: JsonArray, videoId: String): List<SponsorBlockSegment> {
        val video = videos.filterIsInstance<JsonObject>().firstOrNull { it.stringOrNull("videoID") == videoId }
            ?: return emptyList()
        return video.objects("segments").mapNotNull { seg ->
            val category = seg.stringOrNull("category") ?: return@mapNotNull null
            val range = seg.arrayOrNull("segment") ?: return@mapNotNull null
            val start = (range.getOrNull(0) as? JsonPrimitive)?.doubleOrNull ?: return@mapNotNull null
            val end = (range.getOrNull(1) as? JsonPrimitive)?.doubleOrNull ?: return@mapNotNull null
            val duration = (seg["videoDuration"] as? JsonPrimitive)?.doubleOrNull ?: 0.0
            if (end <= start) null else SponsorBlockSegment(start, end, category, duration)
        }
    }

    /** Overlapping segments become one, so the player never skips into the middle of another. */
    private fun merge(segments: List<SponsorBlockSegment>): List<SponsorBlockSegment> {
        val out = mutableListOf<SponsorBlockSegment>()
        for (s in segments.sortedBy { it.startTime }) {
            val last = out.lastOrNull()
            if (last != null && s.startTime <= last.endTime) {
                if (s.endTime > last.endTime) out[out.lastIndex] = last.copy(endTime = s.endTime)
            } else {
                out += s
            }
        }
        return out
    }

    private companion object {
        const val BASE = "https://sponsor.ajay.app/api/skipSegments"
        const val PREFIX_LENGTH = 4
    }
}

/** [primary] first; [fallback] when it is missing or fails, so a build without a YMusic service still skips. */
class FallbackSponsorBlockApi(
    private val primary: SponsorBlockApi?,
    private val fallback: SponsorBlockApi,
    logger: Logger? = null,
) : SponsorBlockApi {
    private val log = logger?.fork("sponsor-block")

    override suspend fun getSkipSegments(videoId: String): GetSkipSegmentsResponse {
        if (primary == null) return fallback.getSkipSegments(videoId)
        return try {
            primary.getSkipSegments(videoId)
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (e: Exception) {
            log?.log(Logger.Level.WARN, "service segments failed, asking sponsor.ajay.app", e)
            fallback.getSkipSegments(videoId)
        }
    }
}
