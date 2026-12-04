package com.caller

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp

// The user 2026-12-04: no "…" in Recents, every name and number shown in full, and every row still the same size. A line
// too long for its space gets a smaller text size, just enough to fit on one line; its line height stays, so the row does
// not change height. Only a text too long even at [minFontSize] goes on to a second line, so nothing is ever hidden.

/** The largest size from [base] down to [min] at which the text is at most [maxWidth] wide; [widthAt] measures it. */
internal fun fittedFontSize(base: Float, min: Float, maxWidth: Float, widthAt: (Float) -> Float): Float {
    val full = widthAt(base)
    if (full <= maxWidth) return base
    // Text width grows with its size, so start from the proportional size and step down until it fits.
    var size = (base * maxWidth / full).coerceIn(min, base)
    while (size > min && widthAt(size) > maxWidth) size = (size - 0.25f).coerceAtLeast(min)
    return size
}

/** One line of text, made smaller to fit instead of cut off with "…". */
@Composable
internal fun FitText(
    text: String,
    style: TextStyle,
    minFontSize: TextUnit,
    color: Color,
    modifier: Modifier = Modifier,
    fontWeight: FontWeight? = null
) {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val resolved = if (fontWeight != null) style.copy(fontWeight = fontWeight) else style
    BoxWithConstraints(modifier) {
        val maxWidth = constraints.maxWidth
        val (size, fitsOnOneLine) = remember(text, resolved, maxWidth, density) {
            if (!constraints.hasBoundedWidth) return@remember resolved.fontSize.value to true
            fun widthAt(sp: Float) = measurer.measure(
                AnnotatedString(text),
                resolved.copy(fontSize = sp.sp),
                softWrap = false,
                maxLines = 1,
                density = density
            ).size.width.toFloat()
            val fitted = fittedFontSize(resolved.fontSize.value, minFontSize.value, maxWidth.toFloat(), ::widthAt)
            fitted to (widthAt(fitted) <= maxWidth)
        }
        Text(
            text = text,
            style = resolved.copy(fontSize = size.sp),
            color = color,
            softWrap = !fitsOnOneLine,
            maxLines = if (fitsOnOneLine) 1 else Int.MAX_VALUE
        )
    }
}
