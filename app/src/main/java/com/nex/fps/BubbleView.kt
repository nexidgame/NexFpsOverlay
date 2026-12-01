package com.nex.fps

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.TypedValue
import android.view.View

/**
 * Bubble tombol mengambang (mode tekan-tahan pada tombol Mulai).
 * Merah gaming + polos = siaga; hijau gaming + ikon Play futuristik = sedang merekam.
 * Ukuran mengikuti lingkaran pada metrik HUD (52 dp).
 */
class BubbleView(context: Context) : View(context) {

    companion object {
        const val SIZE_DP = 52f                       // sama dengan lingkaran metrik HUD
        private const val RED = 0xFFFF1E3C.toInt()    // merah gaming
        private const val GREEN = 0xFF00E676.toInt()  // hijau gaming
    }

    private var recording = false

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = RED }
    private val icon = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL_AND_STROKE
        color = Color.WHITE
        strokeJoin = Paint.Join.MITER
        strokeMiter = 6f
        strokeWidth = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 0.6f, resources.displayMetrics)
    }
    private val bladePath = Path()
    private val barPath = Path()

    fun setRecording(on: Boolean) {
        if (recording == on) return
        recording = on
        fill.color = if (on) GREEN else RED
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val px = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, SIZE_DP, resources.displayMetrics).toInt()
        setMeasuredDimension(px, px)
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val cx = w / 2f
        val cy = height / 2f
        c.drawCircle(cx, cy, w / 2f, fill)
        if (!recording) return

        // Ikon Play bergaya tajam ala ROG / Red Magic: kepala panah bersudut dengan takik di belakang
        // dan satu bilah miring di sisi kiri.
        val ox = cx + 0.035f * w
        bladePath.reset()
        bladePath.moveTo(ox - 0.14f * w, cy - 0.25f * w)
        bladePath.lineTo(ox + 0.27f * w, cy)
        bladePath.lineTo(ox - 0.14f * w, cy + 0.25f * w)
        bladePath.lineTo(ox - 0.04f * w, cy)
        bladePath.close()
        c.drawPath(bladePath, icon)

        barPath.reset()
        barPath.moveTo(ox - 0.27f * w, cy - 0.25f * w)
        barPath.lineTo(ox - 0.20f * w, cy - 0.25f * w)
        barPath.lineTo(ox - 0.20f * w, cy + 0.25f * w)
        barPath.lineTo(ox - 0.27f * w, cy + 0.25f * w)
        barPath.close()
        c.drawPath(barPath, icon)
    }
}
