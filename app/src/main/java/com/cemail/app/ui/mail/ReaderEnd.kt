package com.cemail.app.ui.mail

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.ce.kit.ui.theme.LocalSkin
import kotlin.math.roundToInt

/*
 * How the reader's card ends. While there is more message below, the page fades out above the bottom pill; coming to
 * the end the fade shortens and the card's bottom edge rises with the last lines until it rests above the pill.
 * Everything follows the scroll position and is read while laying out or drawing, never recomposing.
 */

/** The strip of the card covered by the bottom pill (64dp tall) and the 8dp above it. */
internal val PAGE_HIDDEN_BOTTOM = 72.dp

/** Length of the fade above that strip while there is more below. */
internal val PAGE_FADE_BOTTOM = 28.dp

/** Room added at the end of the message, so that it ends inside the shortened card. */
internal const val PAGE_END_SPACE = 72

/** The page's own margin under that room (CSS px, see HtmlSanitizer.page). */
private const val PAGE_BODY_MARGIN = 12

/** Where a web page is: how far it is scrolled, how far it can be, and the screen pixels per CSS pixel. */
data class PageScroll(val y: Int, val max: Int, val scale: Float)

/**
 * [trim]: how much shorter the card is at the bottom. [fade]: length of the fade. [lift]: how far the page is moved up
 * (only pages shrunk to fit the width, whose end room shrinks with them). All in screen pixels.
 */
data class PageEnd(val trim: Float, val fade: Float, val lift: Float)

/** [inset]: the strip under the pill; [fade]: the full fade; [shortfall]: end room the page lacks. */
internal fun pageEnd(scroll: Float, max: Float, inset: Float, fade: Float, shortfall: Float = 0f): PageEnd {
    val range = max.coerceAtLeast(0f)
    val left = (range - scroll).coerceAtLeast(0f)
    val missing = if (range > 0f) shortfall.coerceAtLeast(0f) else 0f
    // The lift grows over a stretch long enough for the page to keep following the finger smoothly.
    val lift = if (missing == 0f) 0f else {
        val stretch = maxOf(missing * 3, minOf(range, inset * 4))
        missing * (1f - left / stretch).coerceIn(0f, 1f)
    }
    val toGo = left + missing - lift
    return PageEnd((inset - toGo).coerceIn(0f, inset), fade * (toGo / inset).coerceIn(0f, 1f), lift)
}

/** The end of a web page. Until it is known ([page] null) the card is whole. */
internal fun Density.webEnd(page: PageScroll?): PageEnd {
    val inset = PAGE_HIDDEN_BOTTOM.toPx()
    val fade = PAGE_FADE_BOTTOM.toPx()
    if (page == null) return PageEnd(0f, fade, 0f)
    val room = (PAGE_END_SPACE + PAGE_BODY_MARGIN) * page.scale
    return pageEnd(page.y.toFloat(), page.max.toFloat(), inset, fade, inset + 8.dp.toPx() - room)
}

/** Makes a card's background or frame [trim] pixels shorter than the room it has. */
internal fun Modifier.trimBottom(trim: Density.() -> Float): Modifier = layout { measurable, constraints ->
    val height = (constraints.maxHeight - trim().roundToInt()).coerceAtLeast(0)
    val placed = measurable.measure(constraints.copy(minHeight = height, maxHeight = height))
    layout(placed.width, constraints.maxHeight) { placed.place(0, 0) }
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

/** [base] drawn [trim] pixels short of the bottom. */
private class Trimmed(val base: Shape, val trim: Float) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline =
        base.createOutline(Size(size.width, (size.height - trim).coerceAtLeast(0f)), layoutDirection, density)
}

/** Clips the message to the shortened card and fades it out above the bottom pill. */
internal fun Modifier.endingAbovePill(shape: Shape, end: Density.() -> PageEnd): Modifier = graphicsLayer {
    compositingStrategy = CompositingStrategy.Offscreen
    this.shape = Trimmed(shape, end().trim)
    clip = true
}.drawWithContent {
    drawContent()
    val h = size.height
    val hold = (PAGE_HIDDEN_BOTTOM.toPx() / h).coerceIn(0f, 1f)
    val ramp = ((PAGE_HIDDEN_BOTTOM.toPx() + end().fade) / h).coerceIn(hold, 1f)
    drawRect(
        Brush.verticalGradient(0f to Color.Black, 1f - ramp to Color.Black, 1f - hold to Color.Transparent, 1f to Color.Transparent),
        blendMode = BlendMode.DstIn,
    )
}
