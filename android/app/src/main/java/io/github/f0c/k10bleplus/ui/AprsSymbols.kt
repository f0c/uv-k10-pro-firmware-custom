package io.github.f0c.k10bleplus.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import io.github.f0c.k10bleplus.R

/** The usual pictures of the APRS symbols, 16 by 6 in a sheet for each table (github.com/hessu/aprs-symbols). */
object AprsSymbols {
    private const val CELL = 48
    private val sheets = arrayOfNulls<Bitmap>(2)
    private val made = HashMap<String, BitmapDrawable>()

    /** null: the station gave no symbol. A letter or digit for the table is drawn over the picture. */
    fun icon(c: Context, table: String?, code: String?): BitmapDrawable? {
        val t = table?.firstOrNull() ?: return null
        val at = (code?.firstOrNull() ?: return null).code - 33
        if (at !in 0 until 94) return null
        val side = (28 * c.resources.displayMetrics.density).toInt()         // another one on the other screen of a foldable
        return made.getOrPut("$t${code[0]}$side") {
            val k = if (t == '/') 0 else 1
            val s = sheets[k] ?: BitmapFactory.decodeResource(c.resources, if (k == 0) R.drawable.aprs_symbols_primary else R.drawable.aprs_symbols_alternate, BitmapFactory.Options().apply { inScaled = false }).also { sheets[k] = it }
            val b = Bitmap.createScaledBitmap(Bitmap.createBitmap(s, at % 16 * CELL, at / 16 * CELL, CELL, CELL), side, side, true).copy(Bitmap.Config.ARGB_8888, true)
            if (t.isLetterOrDigit()) {
                val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; textSize = side * .5f; typeface = Typeface.DEFAULT_BOLD }
                val y = side / 2f - (p.ascent() + p.descent()) / 2
                Canvas(b).run {
                    p.style = Paint.Style.STROKE; p.strokeWidth = side * .1f; p.color = Color.BLACK; drawText("$t", side / 2f, y, p)
                    p.style = Paint.Style.FILL; p.color = Color.WHITE; drawText("$t", side / 2f, y, p)
                }
            }
            BitmapDrawable(c.resources, b)
        }
    }
}
