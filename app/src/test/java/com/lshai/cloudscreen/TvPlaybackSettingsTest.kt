package com.lshai.cloudscreen

import org.junit.Assert.*
import org.junit.Test

class TvPlaybackSettingsTest {
    @Test fun providerIdentityIsStableButRemakesAndSourcesAreSeparate() {
        val key = tvPlaybackWorkKey("电影", "2020", "剧情", "https://source", "123", "ep1")
        assertNotNull(key)
        assertEquals(key, tvPlaybackWorkKey("电影", "2020", "剧情", "https://source", "123", "ep2"))
        assertNotEquals(key, tvPlaybackWorkKey("电影", "2021", "剧情", "https://source", "123", "ep1"))
        assertNotEquals(key, tvPlaybackWorkKey("电影", "2020", "剧情", "https://other", "123", "ep1"))
        assertNotEquals(key, tvPlaybackWorkKey("另一部", "2020", "剧情", "https://source", "123", "ep1"))
    }

    @Test fun noProviderIdentityUsesExactMediaInsteadOfGuessing() {
        assertNotEquals(tvPlaybackWorkKey("同名", "", "", "", "", "ep1"),
            tvPlaybackWorkKey("同名", "", "", "", "", "ep2"))
        assertNull(tvPlaybackWorkKey("同名", "", "", "", "", ""))
    }

    @Test fun subtitleMatchingUsesStableNormalizedLanguageAndLabel() {
        assertEquals(tvTrackChoice(" ZH ", " 简体中文 "), tvTrackChoice("zh", "简体中文"))
        assertNotEquals(tvTrackChoice("zh", "简体中文"), tvTrackChoice("zh", "繁體中文"))
        assertEquals(TvSubtitleChoice(), tvTrackChoice("und", " "))
    }
}
