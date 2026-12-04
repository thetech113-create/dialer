package com.caller

import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit
import java.nio.ByteBuffer
import kotlin.math.ceil
import kotlin.math.floor

// Optical centring of the letter in a Recents circle (the user 2026-12-04). Compose centres the text's line box, so the
// visible letter sat about 2.5 px low on the user's phone, and a letter like R, heavy at its upright stroke and upper
// loop, looked off even when its outline was centred. The letter is measured once in the typeface and size it is drawn
// with, and placed so its outline centre, pulled half way towards where its ink is (by at most 3.5% of the text size),
// lands on the circle's centre. Its shape and size do not change.

/** Where a letter's visible outline and its ink are centred, in px from the point its baseline starts at. */
internal data class GlyphCentres(val outlineX: Float, val outlineY: Float, val inkX: Float, val inkY: Float)

/** The point of a letter, on one axis, to put on the circle's centre: its outline centre, moved half way to its ink centre, at most [limit]. */
internal fun opticalAnchor(outlineCentre: Float, inkCentre: Float, limit: Float): Float =
    outlineCentre + (0.5f * (inkCentre - outlineCentre)).coerceIn(-limit, limit)

/** The opacity-weighted centre of an 8-bit alpha image, in px from its top left corner; null when nothing is drawn. */
internal fun inkCentre(alpha: ByteArray, width: Int, height: Int, rowBytes: Int): Pair<Float, Float>? {
    var total = 0.0
    var sumX = 0.0
    var sumY = 0.0
    for (y in 0 until height) {
        val row = y * rowBytes
        for (x in 0 until width) {
            val a = alpha[row + x].toInt() and 0xFF
            if (a != 0) {
                total += a
                sumX += a * (x + 0.5)
                sumY += a * (y + 0.5)
            }
        }
    }
    return if (total == 0.0) null else Pair((sumX / total).toFloat(), (sumY / total).toFloat())
}

/** Each letter is measured once per typeface and size, not on every scroll. */
private object InitialGlyphCache {
    private val measured = HashMap<String, GlyphCentres?>()

    fun get(text: String, paint: Paint): GlyphCentres? {
        val key = "$text|${paint.textSize}|${System.identityHashCode(paint.typeface)}"
        return synchronized(measured) { measured.getOrPut(key) { measure(text, Paint(paint)) } }
    }

    private fun measure(text: String, paint: Paint): GlyphCentres? {
        val path = Path()
        paint.getTextPath(text, 0, text.length, 0f, 0f, path)
        val outline = RectF()
        @Suppress("DEPRECATION")
        path.computeBounds(outline, true)
        if (outline.isEmpty) return null
        val left = floor(outline.left).toInt() - 2
        val top = floor(outline.top).toInt() - 2
        val width = ceil(outline.right).toInt() + 2 - left
        val height = ceil(outline.bottom).toInt() + 2 - top
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ALPHA_8)
        paint.color = android.graphics.Color.BLACK
        android.graphics.Canvas(bitmap).drawText(text, -left.toFloat(), -top.toFloat(), paint)
        val rowBytes = bitmap.rowBytes
        val alpha = ByteArray(rowBytes * height)
        bitmap.copyPixelsToBuffer(ByteBuffer.wrap(alpha))
        bitmap.recycle()
        val ink = inkCentre(alpha, width, height, rowBytes) ?: return null
        return GlyphCentres(outline.centerX(), outline.centerY(), ink.first + left, ink.second + top)
    }
}

/** A bold [letter], optically centred in the space it is given (the circle). */
@Composable
internal fun OpticallyCentredInitial(letter: Char, fontSize: TextUnit, color: Color, modifier: Modifier = Modifier) {
    val text = letter.toString()
    // The same typeface Compose gives bold text, so the letter looks exactly as before.
    val resolver = LocalFontFamilyResolver.current
    val typeface = remember(resolver) {
        resolver.resolve(FontFamily.Default, FontWeight.Bold).value as? Typeface ?: Typeface.DEFAULT_BOLD
    }
    val textPx = with(LocalDensity.current) { fontSize.toPx() }
    val paint = remember(typeface, textPx) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.typeface = typeface
            textSize = textPx
        }
    }
    val glyph = remember(text, paint) { InitialGlyphCache.get(text, paint) }
    Canvas(modifier.fillMaxSize().semantics { this.text = AnnotatedString(text) }) {
        val limit = 0.035f * textPx
        val anchorX = glyph?.let { opticalAnchor(it.outlineX, it.inkX, limit) } ?: (paint.measureText(text) / 2f)
        val anchorY = glyph?.let { opticalAnchor(it.outlineY, it.inkY, limit) }
            ?: paint.fontMetrics.let { (it.ascent + it.descent) / 2f }
        paint.color = color.toArgb()
        drawIntoCanvas { it.nativeCanvas.drawText(text, center.x - anchorX, center.y - anchorY, paint) }
    }
}
