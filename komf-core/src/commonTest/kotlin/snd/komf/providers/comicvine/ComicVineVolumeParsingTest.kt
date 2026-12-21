package snd.komf.providers.comicvine

import kotlinx.serialization.json.Json
import snd.komf.providers.comicvine.model.ComicVineVolume
import kotlin.test.Test
import kotlin.test.assertEquals

class ComicVineVolumeParsingTest {
    private val json = Json { ignoreUnknownKeys = true }

    // ComicVine volume 4571 (Superman: The Man of Steel, 1991) sends concept counts as numbers, others as text
    @Test
    fun `reads concepts whose count is a number or text`() {
        val volume = json.decodeFromString<ComicVineVolume>(
            """
            {
              "id": 4571,
              "name": "Superman: The Man of Steel",
              "api_detail_url": "https://comicvine.gamespot.com/api/volume/4050-4571/",
              "site_detail_url": "https://comicvine.gamespot.com/superman-the-man-of-steel/4050-4571/",
              "concepts": [
                {
                  "id": 43734,
                  "name": "Covers",
                  "api_detail_url": "https://comicvine.gamespot.com/api/concept/4015-43734/",
                  "site_detail_url": "https://comicvine.gamespot.com/covers/4015-43734/",
                  "count": 4
                },
                {
                  "id": 46699,
                  "name": "Worlds",
                  "api_detail_url": "https://comicvine.gamespot.com/api/concept/4015-46699/",
                  "site_detail_url": "https://comicvine.gamespot.com/worlds/4015-46699/",
                  "count": "1"
                }
              ]
            }
            """
        )

        assertEquals(listOf("Covers", "Worlds"), volume.concepts?.map { it.name })
    }
}
