package io.ymusic.ui.sponsorblock

import io.ymusic.remoteconfig.ApiService
import kmphttp.KmpHttpClient
import kmphttp.RequestBuilder
import kmphttp.utf8String
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import okio.ByteString.Companion.encodeUtf8
import okio.use

/** The skip-segment fetch seam; [ServiceSponsorBlockApi] in the app. Times are seconds. */
interface SponsorBlockApi {
    suspend fun getSkipSegments(videoId: String): GetSkipSegmentsResponse
}

data class GetSkipSegmentsResponse(
    val segments: List<SponsorBlockSegment>,
)

data class SponsorBlockSegment(
    val startTime: Double,
    val endTime: Double,
    val category: String,
    val videoDuration: Double,
)

/** Over the YMusic service's `/v1/sponsorblock/segments`. */
class ServiceSponsorBlockApi(private val api: ApiService) : SponsorBlockApi {
    override suspend fun getSkipSegments(videoId: String): GetSkipSegmentsResponse =
        GetSkipSegmentsResponse(
            api.getSkipSegments(videoId).map {
                SponsorBlockSegment(it.startTime, it.endTime, it.category, it.videoDuration)
            },
        )
}

/**
 * Direct SponsorBlock API used by the Android, desktop and iOS shells. This ports the YTXTube
 * `/api/skipSegments/<sha256-prefix>` lookup while keeping YMusic's shared HTTP client, cache,
 * SQLite segment cache and per-video whitelist. SponsorBlock community data is CC BY-NC-SA 4.0.
 */
class DirectSponsorBlockApi(private val client: KmpHttpClient) : SponsorBlockApi {
    override suspend fun getSkipSegments(videoId: String): GetSkipSegmentsResponse = withContext(Dispatchers.IO) {
        require(videoId.isNotBlank()) { "videoId must not be blank" }
        val prefix = videoId.encodeUtf8().sha256().hex().take(4)
        val categories = SPONSOR_BLOCK_CATEGORIES.joinToString("%2C", prefix = "%5B", postfix = "%5D") { "%22$it%22" }
        val url = "https://sponsor.ajay.app/api/skipSegments/$prefix?categories=$categories&actionType=skip"
        val request = RequestBuilder()
            .url(url)
            .header("User-Agent", "YMusic/4 SponsorBlock")
            .get()
            .build()

        client.execute(request).use { response ->
            if (response.code == 404) return@withContext GetSkipSegmentsResponse(emptyList())
            check(response.isSuccessful) { "SponsorBlock HTTP ${response.code}" }
            val root = Json.parseToJsonElement(response.body.utf8String()).jsonArray
            val video = root.firstOrNull { item ->
                item.jsonObject["videoID"]?.jsonPrimitive?.contentOrNull == videoId
            }?.jsonObject ?: return@withContext GetSkipSegmentsResponse(emptyList())
            val duration = video["videoDuration"]?.jsonPrimitive?.doubleOrNull ?: 0.0
            val segments = video["segments"]?.jsonArray.orEmpty().mapNotNull { item ->
                val segment = item.jsonObject
                val category = segment["category"]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it in SPONSOR_BLOCK_CATEGORIES } ?: return@mapNotNull null
                val range = segment["segment"]?.jsonArray ?: return@mapNotNull null
                if (range.size < 2) return@mapNotNull null
                val start = range[0].jsonPrimitive.doubleOrNull ?: return@mapNotNull null
                val end = range[1].jsonPrimitive.doubleOrNull ?: return@mapNotNull null
                if (!start.isFinite() || !end.isFinite() || end - start < 1.0 || start < 0.0) {
                    return@mapNotNull null
                }
                SponsorBlockSegment(start, end, category, duration)
            }.sortedBy { it.startTime }
            GetSkipSegmentsResponse(segments)
        }
    }

    private companion object {
        val SPONSOR_BLOCK_CATEGORIES = setOf(
            "sponsor", "selfpromo", "interaction", "intro", "outro", "preview", "music_offtopic", "filler",
        )
    }
}
