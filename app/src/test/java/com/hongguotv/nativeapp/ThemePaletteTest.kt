// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/** 主题注册表、自动白天/夜间映射与 WCAG AA 对比度的回归测试。 */
class ThemePaletteTest {
    private fun localTime(hour: Int): Long =
        LocalDate.now(ZoneId.systemDefault()).atTime(hour, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    @Test fun autoUsesConfiguredDayAndNightThemes() {
        assertEquals("teal", ThemeCatalog.effective(ThemeCatalog.AUTO_KEY, "teal", "dark", localTime(12)).key)
        assertEquals("dark", ThemeCatalog.effective(ThemeCatalog.AUTO_KEY, "teal", "dark", localTime(23)).key)
        assertEquals("light", ThemeCatalog.effective(ThemeCatalog.AUTO_KEY, "light", "eye", localTime(12)).key)
        assertEquals("eye", ThemeCatalog.effective(ThemeCatalog.AUTO_KEY, "light", "eye", localTime(23)).key)
        assertEquals("teal", ThemeCatalog.effective("teal", "light", "dark", localTime(12)).key)
        assertTrue(Daylight.isDay(localTime(12)))
        assertFalse(Daylight.isDay(localTime(23)))
    }

    @Test fun registryHasUniqueKeysAndFallbacks() {
        assertEquals(ThemeCatalog.themes.size, ThemeCatalog.themes.map { it.key }.toSet().size)
        assertEquals(ThemeCatalog.AUTO_KEY, ThemeCatalog.options.first().key)
        assertEquals("自动主题", ThemeCatalog.options.first().label)
        assertEquals(ThemeCatalog.themes.size + 1, ThemeCatalog.options.size)
        assertEquals(ThemeCatalog.options.size, ThemeCatalog.options.map { it.label }.toSet().size)
        assertFalse(ThemeCatalog.themes.any { it.key == ThemeCatalog.AUTO_KEY })
        assertEquals("dark", ThemeCatalog.fromKey("auto").key)
        assertEquals("dark", ThemeCatalog.fromKey(null).key)
        assertEquals("light", ThemeCatalog.dayFromKey("auto").key)
        assertEquals("eye", ThemeCatalog.nightFromKey("auto").key)
        assertSame(DarkTheme, ThemeCatalog.fromKey("dark"))
        assertSame(OceanTheme, ThemeCatalog.fromKey("ocean"))
        assertSame(ThemeCatalog.themes, ThemeCatalog.themes)
        assertSame(ThemeCatalog.options, ThemeCatalog.options)
    }

    @Test fun everyPaletteMeetsWcagAa() {
        ThemeCatalog.themes.forEach { theme ->
            val p = theme.palette
            listOf(p.text, p.muted, p.accent).forEach { fg ->
                listOf(p.background, p.surface, p.raised).forEach { bg ->
                    assertTrue("$theme foreground contrast below 4.5:1 on $bg", p.contrast(fg, bg) >= 4.5)
                }
            }
            assertTrue("$theme focus ring contrast below 3:1", p.contrast(p.focus, p.raised) >= 3.0)
            assertEquals("$theme light classification", theme.key in setOf("light", "paper"), p.isLight)
        }
    }

    @Test fun applierUpdatesAllStyleColorsAndNotifiesOnce() {
        ThemeApplier.apply("dark", "light", "eye")
        var notified = 0
        val listener = ThemeApplier.Listener { notified++ }
        ThemeApplier.addListener(listener)
        assertTrue(ThemeApplier.apply("ocean", "light", "eye"))
        assertFalse(ThemeApplier.apply("ocean", "light", "eye"))
        assertEquals(1, notified)
        val p = ThemeCatalog.fromKey("ocean").palette
        assertEquals(p.background, TvStyle.background)
        assertEquals(p.surface, TvStyle.surface)
        assertEquals(p.raised, TvStyle.raised)
        assertEquals(p.accent, TvStyle.accent)
        assertEquals(p.text, TvStyle.text)
        assertEquals(p.muted, TvStyle.muted)
        assertEquals(p.outline, TvStyle.outline)
        assertEquals(p.focus, TvStyle.focus)
        assertFalse(ThemeApplier.isLight)
        ThemeApplier.apply("light", "light", "eye")
        assertTrue(ThemeApplier.isLight)
    }
}
