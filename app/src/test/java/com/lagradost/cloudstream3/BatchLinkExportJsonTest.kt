package com.lagradost.cloudstream3

import com.lagradost.cloudstream3.ui.result.BatchLinkExtractorSession
import com.lagradost.cloudstream3.ui.result.ExtractedEpisodeLinks
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.VideoWatchState
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.Qualities
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BatchLinkExportJsonTest {

    private fun fakeEpisode(season: Int, ep: Int, title: String?): ResultEpisode {
        return ResultEpisode(
            headerName = "Solo Leveling",
            name = title,
            poster = null,
            episode = ep,
            seasonIndex = season,
            season = season,
            data = "ep-$season-$ep",
            apiName = "TestSource",
            id = season * 1000 + ep,
            index = ep - 1,
            position = 0L,
            duration = 0L,
            score = null,
            description = null,
            isFiller = false,
            tvType = TvType.Anime,
            parentId = 1,
            videoWatchState = VideoWatchState.None
        )
    }

    @Test
    fun `exports json matching demo schema with quality buckets and unresolved episodes`() {
        val session = BatchLinkExtractorSession()
        val ep1 = fakeEpisode(1, 1, "I'm Used to It")
        val ep2 = fakeEpisode(1, 2, "If I Had One More Chance")
        val ep9 = fakeEpisode(1, 9, "You've Been Hiding Your Skills")

        val results = listOf(
            ExtractedEpisodeLinks(
                episode = ep1,
                links = listOf(
                    ExtractorLink("Src", "Server 1080", "https://cdn.example.com/ep1/1080.mp4", quality = Qualities.P1080.value),
                    ExtractorLink("Src", "Server 720", "https://cdn.example.com/ep1/720/index.m3u8", quality = Qualities.P720.value),
                    ExtractorLink("Src", "Server 480", "https://cdn.example.com/ep1/480/index.m3u8", quality = Qualities.P480.value)
                )
            ),
            ExtractedEpisodeLinks(
                episode = ep2,
                links = listOf(
                    ExtractorLink("Src", "Auto", "https://cdn.example.com/ep2/stream.m3u8", quality = Qualities.Unknown.value)
                )
            ),
            ExtractedEpisodeLinks(
                episode = ep9,
                links = emptyList()
            )
        )

        val jsonText = session.buildExportJson("Solo Leveling", results)
        assertFalse(jsonText.contains("\\/"))

        val root = Json.parseToJsonElement(jsonText).jsonObject
        assertEquals("Solo Leveling", root["title"]!!.jsonPrimitive.content)

        val seasons = root["seasons"]!!.jsonArray
        assertEquals(1, seasons.size)

        val season1 = seasons[0].jsonObject
        assertEquals("Solo Leveling", season1["name"]!!.jsonPrimitive.content)
        assertEquals(1, season1["seasonNumber"]!!.jsonPrimitive.content.toInt())

        val episodes = season1["episodes"]!!.jsonArray
        assertEquals(3, episodes.size)

        val jEp1 = episodes[0].jsonObject
        assertEquals(1, jEp1["episodeNumber"]!!.jsonPrimitive.content.toInt())
        assertEquals("I'm Used to It", jEp1["title"]!!.jsonPrimitive.content)
        assertEquals("https://cdn.example.com/ep1/720/index.m3u8", jEp1["link"]!!.jsonPrimitive.content)
        assertEquals("https://cdn.example.com/ep1/480/index.m3u8", jEp1["link480"]!!.jsonPrimitive.content)
        assertEquals("https://cdn.example.com/ep1/720/index.m3u8", jEp1["link720"]!!.jsonPrimitive.content)
        assertEquals("https://cdn.example.com/ep1/1080.mp4", jEp1["link1080"]!!.jsonPrimitive.content)
        assertFalse(jEp1.containsKey("link4k"))

        val q1 = jEp1["qualityLinks"]!!.jsonObject
        assertEquals("https://cdn.example.com/ep1/720/index.m3u8", q1["default"]!!.jsonPrimitive.content)
        assertEquals("https://cdn.example.com/ep1/480/index.m3u8", q1["p480"]!!.jsonPrimitive.content)
        assertEquals("https://cdn.example.com/ep1/720/index.m3u8", q1["p720"]!!.jsonPrimitive.content)
        assertEquals("https://cdn.example.com/ep1/1080.mp4", q1["p1080"]!!.jsonPrimitive.content)
        assertEquals("", q1["p4k"]!!.jsonPrimitive.content)

        // Unknown quality (400) must NOT be misclassified as 480p
        val jEp2 = episodes[1].jsonObject
        assertEquals("https://cdn.example.com/ep2/stream.m3u8", jEp2["link"]!!.jsonPrimitive.content)
        assertFalse(jEp2.containsKey("link480"))
        val q2 = jEp2["qualityLinks"]!!.jsonObject
        assertEquals("https://cdn.example.com/ep2/stream.m3u8", q2["default"]!!.jsonPrimitive.content)
        assertEquals("", q2["p480"]!!.jsonPrimitive.content)

        // Unresolved episode matches demo empty fields
        val jEp9 = episodes[2].jsonObject
        assertEquals(9, jEp9["episodeNumber"]!!.jsonPrimitive.content.toInt())
        assertEquals("", jEp9["link"]!!.jsonPrimitive.content)
        assertFalse(jEp9.containsKey("link480"))
        assertFalse(jEp9.containsKey("link720"))
        assertFalse(jEp9.containsKey("link1080"))
        val q9 = jEp9["qualityLinks"]!!.jsonObject
        assertTrue(listOf("default", "p480", "p720", "p1080", "p4k").all { q9[it]!!.jsonPrimitive.content == "" })
    }
}
