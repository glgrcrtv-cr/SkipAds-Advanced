package com.vindroid.skipads.data.engine

/**
 * Works out which list items make up one ad post. Instagram and Facebook split a post into
 * several items (header, media, action row, caption), so the cover and the exact scroll need
 * their union. Pure logic over item bounds and flags, so it runs in plain JVM tests.
 */
object AdExtent {
    private const val SMALL_FRACTION = 0.30f
    private const val MAX_TAIL_ITEMS = 4

    /** [header] = small item carrying the "Publicidad" label; [media] = "Publicidad Foto/Video de ..." item. */
    data class Item(
        val top: Int,
        val bottom: Int,
        val header: Boolean = false,
        val media: Boolean = false,
        val footer: Boolean = false
    ) {
        val height: Int get() = bottom - top
    }

    sealed interface Outcome {
        /** Items [start]..[end] form the ad; its vertical span is [top]..[bottom]. */
        data class Found(val start: Int, val end: Int, val top: Int, val bottom: Int) : Outcome

        /** Only the header is in the list and the advertiser is known: span built from the remembered height. */
        data class Remembered(val top: Int, val bottom: Int) : Outcome

        /** Only the header is in the list and nothing is remembered: wait for the media. */
        object Pending : Outcome
    }

    /**
     * YouTube puts "Patrocinado" under the ad's picture. When the measured card is most of the screen and
     * the label sits in its lower half, the card is the list itself: the ad ends just below the label
     * (title row plus button). Null when the card already looks like a single item.
     */
    fun footerAdBottom(cardTop: Int, cardBottom: Int, labelTop: Int, labelBottom: Int, screenHeight: Int): Int? {
        if (cardBottom - cardTop <= screenHeight * 0.7f) return null
        if ((labelTop + labelBottom) / 2 <= (cardTop + cardBottom) / 2) return null
        return minOf(cardBottom, labelBottom + (screenHeight * 0.11f).toInt())
    }

    fun compute(items: List<Item>, idx: Int, listHeight: Int, rememberedHeight: Int = 0): Outcome {
        val own = items[idx]
        val small = listHeight * SMALL_FRACTION
        var start = idx
        var end = idx
        while (start > 0 && items[start - 1].height < small && items[start - 1].header) start--
        if (own.height < small && start == idx && !own.media) {
            if (idx + 1 >= items.size) {
                return if (rememberedHeight > 0) Outcome.Remembered(own.top, own.top + rememberedHeight) else Outcome.Pending
            }
            val next = items[idx + 1]
            if (next.height >= small || next.media) end = idx + 1
        }
        var i = end + 1
        var tail = 0
        while (i < items.size && tail < MAX_TAIL_ITEMS) {
            val s = items[i]
            if (s.media || s.footer) {
                end = i
                tail++
                i++
            } else break
        }
        return Outcome.Found(start, end, items[start].top, items[end].bottom)
    }
}
