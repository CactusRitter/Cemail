package com.cemail.app.ui.mail

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.ce.kit.ui.glass.PageEnd
import com.ce.kit.ui.glass.PillCardOverlap
import com.ce.kit.ui.glass.PillFadeBottom
import com.ce.kit.ui.glass.PillHiddenBottom
import com.ce.kit.ui.glass.pageEnd
import com.ce.kit.ui.theme.LocalSkin

/*
 * How the reader's card ends. While there is more message below, the page fades out above the bottom pill; coming to
 * the end the fade shortens and the card's bottom edge rises with the last lines until it rests above the pill.
 * Everything follows the scroll position and is read while laying out or drawing, never recomposing.
 */

/** Room added at the end of the message, so that it ends inside the shortened card. */
internal const val PAGE_END_SPACE = 72

/** The page's own margin under that room (CSS px, see HtmlSanitizer.page). */
private const val PAGE_BODY_MARGIN = 12

/** Where a web page is: how far it is scrolled, how far it can be, and the screen pixels per CSS pixel. */
data class PageScroll(val y: Int, val max: Int, val scale: Float)

/** The end of a web page. Until it is known ([page] null) the card reaches under the pill. */
internal fun Density.webEnd(page: PageScroll?): PageEnd {
    val inset = PillHiddenBottom.toPx()
    val fade = PillFadeBottom.toPx()
    val least = PillCardOverlap.toPx()
    if (page == null) return PageEnd(least, fade, 0f)
    val room = (PAGE_END_SPACE + PAGE_BODY_MARGIN) * page.scale
    return pageEnd(page.y.toFloat(), page.max.toFloat(), inset, fade, inset + 8.dp.toPx() - room, least)
}

/**
 * With a hard shadow (Brutalist) the reader's card is a slab like the bottom pill: the same corners and the same drop,
 * down and to the end, along its whole side. The other looks keep their card.
 */
@Composable
internal fun readerCorner(): Dp = if (LocalSkin.current.hardShadow > 0.dp) 28.dp else 24.dp

/** The pill's elevation, which CeKit turns into its deeper hard shadow; none in the other looks (glass would add a shadow). */
@Composable
internal fun readerElevation(): Dp = if (LocalSkin.current.hardShadow > 0.dp) 10.dp else 0.dp

/**
 * Cuts off whatever is drawn outside [shape] (the glass "3D shadow"), so a shortened card ends below as cleanly as it
 * starts above. Used on the card's background and on the whole reader card. A hard shadow is part of its style and is
 * not cut.
 */
@Composable
internal fun Modifier.noShadowOutside(shape: Shape): Modifier = if (LocalSkin.current.hardShadow > 0.dp) this else clip(shape)
