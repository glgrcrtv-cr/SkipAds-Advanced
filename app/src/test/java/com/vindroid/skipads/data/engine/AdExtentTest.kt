package com.vindroid.skipads.data.engine

import com.vindroid.skipads.data.engine.AdExtent.Item
import com.vindroid.skipads.data.engine.AdExtent.Outcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AdExtentTest {
    private val listHeight = 1453

    private fun header(top: Int) = Item(top, top + 117, header = true)
    private fun media(top: Int, h: Int = 720) = Item(top, top + h, media = true)
    private fun actions(top: Int) = Item(top, top + 70, footer = true)
    private fun caption(top: Int) = Item(top, top + 100, footer = true)
    private fun plainHeader(top: Int) = Item(top, top + 117)

    @Test fun youtubeContainerCardEndsUnderTheFooterLabel() {
        // Log: tarjeta 0 287 720 1600, "Patrocinado" at y 1329-1366, button down to 1490.
        assertEquals(1536, AdExtent.footerAdBottom(287, 1600, 1329, 1366, 1552))
    }

    @Test fun singleItemCardIsNotTrimmed() {
        assertEquals(null, AdExtent.footerAdBottom(287, 900, 800, 840, 1552))
        assertEquals(null, AdExtent.footerAdBottom(48, 1501, 60, 100, 1552))
    }

    @Test fun headerAtBottomWithoutBodyWaits() {
        // Log: tarjeta 0 1169 720 1305 with nothing after it.
        val r = AdExtent.compute(listOf(Item(1169, 1286, header = true)), 0, listHeight)
        assertTrue(r is Outcome.Pending)
    }

    @Test fun headerAtBottomUsesRememberedHeight() {
        val r = AdExtent.compute(listOf(Item(1169, 1286, header = true)), 0, listHeight, rememberedHeight = 950)
        assertEquals(Outcome.Remembered(1169, 2119), r)
    }

    @Test fun headerMediaAndFooterFormOnePost() {
        val items = listOf(header(88), media(205), actions(925), caption(995), plainHeader(1095))
        val r = AdExtent.compute(items, 0, listHeight) as Outcome.Found
        assertEquals(0, r.start)
        assertEquals(3, r.end)
        assertEquals(88, r.top)
        assertEquals(1095, r.bottom)
    }

    @Test fun mediaTriggerReachesBackToHeader() {
        val items = listOf(header(88), media(205), actions(925))
        val r = AdExtent.compute(items, 1, listHeight) as Outcome.Found
        assertEquals(0, r.start)
        assertEquals(2, r.end)
    }

    @Test fun nextAdHeaderIsNotPartOfThisAd() {
        val items = listOf(header(88), media(205), actions(925), caption(995), header(1095))
        val r = AdExtent.compute(items, 0, listHeight) as Outcome.Found
        assertEquals(3, r.end)
    }

    @Test fun headerFollowedByTallUnlabelledBodyIncludesIt() {
        // Facebook: the media item has no "Publicidad" description.
        val items = listOf(header(100), Item(217, 917))
        val r = AdExtent.compute(items, 0, listHeight) as Outcome.Found
        assertEquals(1, r.end)
        assertEquals(917, r.bottom)
    }

    @Test fun fullPageCardStaysAsIs() {
        val r = AdExtent.compute(listOf(Item(48, 1501, header = true)), 0, listHeight) as Outcome.Found
        assertEquals(48, r.top)
        assertEquals(1501, r.bottom)
    }

    @Test fun tailIsCapped() {
        val items = listOf(header(88), media(205)) + (0 until 8).map { actions(925 + it * 70) }
        val r = AdExtent.compute(items, 0, listHeight) as Outcome.Found
        assertEquals(5, r.end)
    }

    @Test fun headerWithSmallNeighbourStaysHeaderOnly() {
        val items = listOf(header(88), plainHeader(205))
        val r = AdExtent.compute(items, 0, listHeight) as Outcome.Found
        assertEquals(0, r.end)
    }
}
