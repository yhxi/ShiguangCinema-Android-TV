package com.lshai.cloudscreen

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TvDisplayPresentationTest {
    @Test fun defaultsMatchV115() {
        for (w in listOf(480, 640, 720, 760, 960, 1280, 1920)) {
            val defaults = TvDisplayOptions()
            assertEquals(TvHomeLayout.forWidth(w), defaults.homeLayout(w))
            assertEquals(40, defaults.gutterDp(w, 40))
            assertEquals(1f, defaults.fontFactor(w, 1.3f), 0f)
        }
    }

    @Test fun displaySettingsBoundedAtSmallWidths() {
        for (w in listOf(480, 640, 720, 960, 1280, 1920)) {
            for (density in -1..1) for (gutter in 0..2) {
                val layout = TvDisplayOptions(density = density, gutter = gutter).homeLayout(w)
                assertTrue(layout.columns in 3..8)
                assertTrue(layout.sideDp * 2 < w / 2)
                assertTrue(layout.posterWidthPx(w, layout.sideDp, 2) > 60)
            }
        }
        assertTrue(TvDisplayOptions(font = 1).fontFactor(640, 1f) <= 1.10f)
        assertTrue(TvDisplayOptions(font = 1).fontFactor(1280, 1.5f) <= 1.06f)
        assertTrue(TvDisplayOptions(font = -1).fontFactor(1280, 1f) < 1f)
    }

    @Test fun categoryAndGutterSelectionsAreMeaningful() {
        assertEquals(4, TvDisplayOptions(density = -1).homeLayout(960).columns)
        assertEquals(6, TvDisplayOptions(density = 1).homeLayout(960).columns)
        assertTrue(TvDisplayOptions(gutter = 2).homeLayout(960).sideDp > TvHomeLayout.forWidth(960).sideDp)
    }

    @Test fun useOnlyExplicitMetadataAndKeepLegacyResults() {
        val rows = parseDouban(JSONObject("""{"items":[{"title":"片名","cover":"x","rating":"8.6","id":"7","year":2025,"type":"movie","summary":"<p>故事简介</p>"},{"title":"旧缓存","rate":"0","year":null,"description":null}]}"""))
        assertEquals(TvRecommendationPreview("片名", "2025 · 电影 · 评分 8.6", "故事简介"),
            tvRecommendationPreview(rows[0], "tv"))
        assertEquals(TvRecommendationPreview("旧缓存", "剧集", ""), tvRecommendationPreview(rows[1], "tv"))
        val missing = tvRecommendationPreview(DoubanItem("Unknown", "", "bad", year = "unknown", summary = "null"), "")
        assertEquals("", missing.meta)
        assertEquals("", missing.summary)
    }
}
