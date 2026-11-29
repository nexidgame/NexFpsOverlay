package com.nex.fps

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.util.TypedValue
import android.view.View
import android.view.WindowManager
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * Tampilan overlay yang digambar langsung di Canvas (ringan, tanpa layout bertingkat).
 * Tiga gaya: STYLE_TEXT (satu baris teks), STYLE_GAUGE (panel dengan lingkaran seperti gambar),
 * dan STYLE_BAR (bar panjang di tepi atas: GPU, CPU, RAM, PWR, suhu, FPS, dan grafik frametime).
 */
class OverlayView(context: Context) : View(context) {

    private var showFps = true
    private var showCpu = true
    private var showGpu = true
    private var showRam = true
    private var showPwr = false
    private var showTemp = false
    private var showBat = false
    private var showGraph = false
    private var mode = OverlayConfig.STYLE_GAUGE
    private var scale = 1f          // hanya dipakai gaya bar (pratinjau diperkecil agar muat)
    private var snap = Snapshot()

    private fun dp(v: Float): Float = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
    private fun sp(v: Float): Float = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)

    private val bold: Typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xE6202733L.toInt() }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = dp(6f)
        color = 0x44FFFFFF
    }
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = dp(6f)
    }
    private val headerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = bold
        textSize = sp(18f)
        textAlign = Paint.Align.CENTER
    }
    private val centerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = bold
        textSize = sp(13f)
        textAlign = Paint.Align.CENTER
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xE6FFFFFFL.toInt()
        textSize = sp(10f)
        textAlign = Paint.Align.CENTER
    }
    private val tLabel = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFB8C2D6L.toInt()
        textSize = sp(11f)
    }
    private val tValue = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = bold
        textSize = sp(13f)
    }
    private val rect = RectF()

    // ---- gaya bar panjang ---------------------------------------------------
    // Semua ukuran bar diukur dari screenshot HUD GameHub (layar 2408 px) dan dihitung dalam
    // "px acuan"; di layar lain diskalakan menurut sisi terpanjang layar.
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.MONOSPACE
        style = Paint.Style.FILL_AND_STROKE
    }
    private val barBg = Paint(Paint.ANTI_ALIAS_FLAG)
    private val barBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val barSep = Paint(Paint.ANTI_ALIAS_FLAG)
    private val graphPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val graphPath = Path()
    private var previewMode = false   // true = pratinjau di aplikasi (tanpa alpha jendela 0,8)
    private val refK: Float by lazy {
        // Sisi terpanjang layar fisik (bukan area aplikasi), agar skala sama di mode apa pun.
        val dm = resources.displayMetrics
        val b = try {
            (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).maximumWindowMetrics.bounds
        } catch (e: Exception) {
            null
        }
        val longSide = if (b != null) max(b.width(), b.height()) else max(dm.widthPixels, dm.heightPixels)
        longSide / 2408f
    }

    // ---- data ------------------------------------------------------------

    fun configure(
        fps: Boolean, cpu: Boolean, gpu: Boolean, ram: Boolean, styleMode: Int,
        pwr: Boolean = false, temp: Boolean = false, bat: Boolean = false, graph: Boolean = false
    ) {
        if (fps == showFps && cpu == showCpu && gpu == showGpu && ram == showRam && styleMode == mode &&
            pwr == showPwr && temp == showTemp && bat == showBat && graph == showGraph
        ) return
        showFps = fps
        showCpu = cpu
        showGpu = gpu
        showRam = ram
        showPwr = pwr
        showTemp = temp
        showBat = bat
        showGraph = graph
        mode = styleMode
        requestLayout()
        invalidate()
    }

    /** Overlay asli: perkecil bar bila lebih lebar dari layar (mis. mode portrait). */
    fun limitWidth(maxPx: Int) {
        val target = if (mode == OverlayConfig.STYLE_BAR && maxPx > 0) {
            min(1f, maxPx.toFloat() / barSize(1f)[0]).coerceAtLeast(0.3f)
        } else 1f
        if (target != scale) {
            scale = target
            requestLayout()
            invalidate()
        }
    }

    /** Pratinjau di aplikasi: perkecil gaya bar bila lebih lebar dari ruang yang tersedia. */
    fun fitWidth(maxPx: Int) {
        previewMode = true
        val target = if (mode == OverlayConfig.STYLE_BAR && maxPx > 0) {
            min(1f, maxPx.toFloat() / barSize(1f)[0]).coerceAtLeast(0.3f)
        } else 1f
        if (target != scale) {
            scale = target
            requestLayout()
            invalidate()
        }
    }

    fun update(s: Snapshot) {
        snap = s
        invalidate()   // ukuran bergantung konfigurasi saja, tidak pada nilai
    }

    // ---- warna & teks ----------------------------------------------------

    private fun levelColor(pct: Int): Int = when {
        pct < 0 -> 0xFFB0BAC9L.toInt()
        pct < 40 -> 0xFF4ADE80L.toInt()    // hijau
        pct < 70 -> 0xFFFACC15L.toInt()    // kuning
        pct < 90 -> 0xFFFB923CL.toInt()    // oranye
        else -> 0xFFF87171L.toInt()        // merah
    }

    private fun fpsColor(fps: Int): Int = when {
        fps < 0 -> 0xFFB0BAC9L.toInt()
        fps >= 55 -> 0xFF4ADE80L.toInt()
        fps >= 30 -> 0xFFFACC15L.toInt()
        fps >= 20 -> 0xFFFB923CL.toInt()
        else -> 0xFFF87171L.toInt()
    }

    private fun pctText(p: Int) = if (p < 0) "--%" else "$p%"
    private fun fpsText() = if (snap.fps < 0) "--" else snap.fps.toString()
    private fun mhzText(m: Int) = if (m < 0) "--" else m.toString()
    private fun ramText(mb: Int): String = when {
        mb < 0 -> "--"
        mb >= 1024 -> String.format(Locale.US, "%.1f GB", mb / 1024f)
        else -> "$mb MB"
    }

    private fun headerText(): String =
        if (snap.resP > 0) "${fpsText()} FPS \u00B7 ${snap.resP}p" else "${fpsText()} FPS"

    // ---- ukuran ----------------------------------------------------------

    private class Item(val label: String, val value: String, val color: Int, val wide: Boolean)
    private class Ring(val pct: Int, val center: String, val label: String)

    private fun textItems(): List<Item> {
        val l = ArrayList<Item>()
        if (showFps) l.add(Item("FPS", fpsText(), fpsColor(snap.fps), false))
        if (showCpu) l.add(Item("CPU", pctText(snap.cpuPct), levelColor(snap.cpuPct), true))
        if (showGpu) l.add(Item("GPU", pctText(snap.gpuPct), levelColor(snap.gpuPct), true))
        if (showRam) l.add(Item("RAM", pctText(snap.ramPct), levelColor(snap.ramPct), true))
        return l
    }

    private fun rings(): List<Ring> {
        val l = ArrayList<Ring>()
        if (showCpu) l.add(Ring(snap.cpuPct, pctText(snap.cpuPct), "CPU ${mhzText(snap.cpuMhz)} MHz"))
        if (showGpu) l.add(Ring(snap.gpuPct, pctText(snap.gpuPct), "GPU ${mhzText(snap.gpuMhz)} MHz"))
        if (showRam) l.add(Ring(snap.ramPct, pctText(snap.ramPct), "RAM ${ramText(snap.ramUsedMb)}"))
        return l
    }

    private fun ringCount(): Int = (if (showCpu) 1 else 0) + (if (showGpu) 1 else 0) + (if (showRam) 1 else 0)
    private fun valueSlot(wide: Boolean): Float = tValue.measureText(if (wide) "100%" else "000")

    private fun textSize(): IntArray {
        val items = textItems()
        if (items.isEmpty()) return intArrayOf(1, 1)
        val pad = dp(10f)
        val gap = dp(10f)
        val inner = dp(4f)
        var w = pad * 2
        for ((i, item) in items.withIndex()) {
            if (i > 0) w += gap
            w += tLabel.measureText(item.label) + inner + valueSlot(item.wide)
        }
        val h = pad * 2 + max(tLabel.fontSpacing, tValue.fontSpacing)
        return intArrayOf(ceil(w.toDouble()).toInt(), ceil(h.toDouble()).toInt())
    }

    private fun gaugeSize(): IntArray {
        val n = ringCount()
        if (!showFps && n == 0) return intArrayOf(1, 1)
        val pad = dp(12f)
        val slot = dp(76f)
        val gap = dp(4f)
        val ring = dp(52f)
        val headerH = dp(24f)
        val headerGap = dp(6f)
        val labelGap = dp(4f)
        val labelH = dp(13f)
        val rowW = if (n > 0) n * slot + (n - 1) * gap else 0f
        val headerW = if (showFps) headerPaint.measureText("000 FPS \u00B7 0000p") else 0f
        val w = pad * 2 + max(rowW, headerW)
        var h = pad * 2
        if (showFps) h += headerH
        if (showFps && n > 0) h += headerGap
        if (n > 0) h += ring + labelGap + labelH
        return intArrayOf(ceil(w.toDouble()).toInt(), ceil(h.toDouble()).toInt())
    }

    // ---- gaya bar: tata letak persis HUD GameHub ---------------------------------
    // Slot nilai: persen 4 karakter, FPS 3 karakter, suhu 6,8 karakter, PWR mengikuti panjang teks.

    private class BarItem(val label: String, val value: String, val slot: Float, val labelColor: Int, val valueColor: Int, val id: Int)

    /** Warna persis seperti di HUD GameHub (diukur dari screenshot). Jendela bar memakai alpha 1,0. */
    private fun tc(r: Int, g: Int, b: Int): Int = Color.rgb(r, g, b)

    private fun tempText(c: Float) = if (c < 0f) "--" else String.format(Locale.US, "%.1f\u00B0C", c)

    private fun barItems(): List<BarItem> {
        val value = tc(197, 197, 197)
        val l = ArrayList<BarItem>()
        if (showGpu) l.add(BarItem("GPU", pctText(snap.gpuPct), 4f, tc(95, 219, 95), value, 0))
        if (showCpu) l.add(BarItem("CPU", pctText(snap.cpuPct), 4f, tc(217, 158, 16), value, 1))
        if (showRam) l.add(BarItem("RAM", pctText(snap.ramPct), 4f, tc(73, 174, 221), value, 2))
        if (showPwr) {
            val purple = tc(174, 106, 220)
            if (snap.charging) {
                l.add(BarItem("PWR", "CHG", 3f, purple, tc(41, 191, 48), 3))
            } else {
                val t = if (snap.powerW < 0f) "--W" else String.format(Locale.US, "%.1fW", snap.powerW)
                l.add(BarItem("PWR", t, t.length.toFloat(), purple, value, 3))
            }
        }
        if (showTemp) l.add(BarItem("CPU", tempText(snap.tempC), 6.89f, tc(214, 74, 74), value, 4))
        if (showBat) l.add(BarItem("Battery", tempText(snap.batTempC), 6.83f, tc(214, 74, 74), value, 5))
        if (showFps) l.add(BarItem("FPS", fpsText(), 3f, tc(223, 222, 78), value, 6))
        return l
    }

    // Offset garis pemisah per item (px acuan, dihitung dari ujung slot nilai), urutan: GPU, CPU, RAM, PWR, CPU suhu, Battery, FPS.
    private val sepOffsets = floatArrayOf(6.2f, 6.2f, 8.2f, 7.8f, 5.7f, 7.0f, 9.1f)
    private val padLeft = 25.0f      // jarak kiri bar ke huruf pertama
    private val padRight = 21.9f     // jarak grafik ke tepi kanan bar
    private val pwrExtraGap = 2.0f   // jarak tambahan setelah PWR (seperti GameHub)
    private val graphGap = 2.0f      // jarak tambahan sebelum grafik
    private val graphWidth = 184f
    private val valueShift = 2.5f    // nilai angka digeser sedikit ke kanan dari labelnya
    private val valueSpacing = -1.0f // GameHub merenggangkan angka 1 px lebih rapat dari label

    private fun barSize(sc: Float): IntArray {
        val items = barItems()
        if (items.isEmpty() && !showGraph) return intArrayOf(1, 1)
        val k = refK * sc
        barPaint.textSize = 28.5f * k
        val cw = barPaint.measureText("0")
        val gap = 17.2f * k
        var w = (padLeft + padRight) * k
        for ((i, item) in items.withIndex()) {
            if (i > 0) w += gap
            if (item.id == 3 && (i < items.size - 1 || showGraph)) w += pwrExtraGap * k
            w += (item.label.length + 1 + item.slot) * cw
        }
        if (showGraph) {
            if (items.isNotEmpty()) w += gap + graphGap * k
            w += graphWidth * k
        }
        return intArrayOf(ceil(w.toDouble()).toInt(), ceil((58f * k).toDouble()).toInt())
    }

    private fun drawBarStyle(c: Canvas) {
        val items = barItems()
        if (items.isEmpty() && !showGraph) return
        val w = width.toFloat()
        val h = height.toFloat()
        val k = refK * scale
        barPaint.textSize = 28.5f * k
        barPaint.strokeWidth = 0.6f * k
        val cw = barPaint.measureText("0")
        val gap = 17.2f * k
        val radius = 15f * k

        barBg.color = Color.argb(0xD6, 10, 10, 13)
        c.drawRoundRect(0f, 0f, w, h, radius, radius, barBg)
        val bw = max(1f, 2f * k)
        barBorder.strokeWidth = bw
        barBorder.color = 0x2EFFFFFF
        c.drawRoundRect(bw / 2f, bw / 2f, w - bw / 2f, h - bw / 2f, radius - bw / 2f, radius - bw / 2f, barBorder)

        barSep.color = 0x3AFFFFFF
        val sepW = max(1f, 1.6f * k)
        val sepTop = 14f * k
        val sepBottom = 43f * k
        val base = 38f * k
        var x = padLeft * k
        for ((i, item) in items.withIndex()) {
            val itemW = (item.label.length + 1 + item.slot) * cw
            barPaint.letterSpacing = 0f
            barPaint.color = item.labelColor
            c.drawText(item.label, x, base, barPaint)
            // Angka: sedikit lebih rapat antar-karakter dan lebih ke kanan, seperti HUD GameHub.
            barPaint.letterSpacing = valueSpacing / 28.5f
            barPaint.color = item.valueColor
            c.drawText(item.value, x + (item.label.length + 1) * cw + valueShift * k, base, barPaint)
            barPaint.letterSpacing = 0f
            val sepX = x + itemW + sepOffsets[item.id.coerceIn(0, 6)] * k
            val last = i == items.size - 1
            if (!last || showGraph) {
                c.drawRect(sepX - sepW / 2f, sepTop, sepX + sepW / 2f, sepBottom, barSep)
            }
            x += itemW + gap
            if (item.id == 3) x += pwrExtraGap * k
        }
        if (showGraph) drawGraph(c, x + graphGap * k, graphWidth * k, k)
    }

    /** Grafik FPS: skala 0..60 (0..120 bila ada nilai di atas 60), data terbaru di kanan. */
    private fun drawGraph(c: Canvas, left: Float, gw: Float, k: Float) {
        graphPaint.strokeWidth = max(1f, 4f * k)
        graphPaint.color = tc(8, 218, 9)
        val top = 19f * k
        val bottom = 54.5f * k
        val slots = 60
        val data = snap.graph
        val maxV = if (data.any { it > 60f }) 120f else 60f
        val step = gw / (slots - 1)
        graphPath.reset()
        if (data.isEmpty()) {
            graphPath.moveTo(left, bottom)
            graphPath.lineTo(left + gw, bottom)
        } else {
            val n = min(data.size, slots)
            val first = data.size - n
            for (idx in 0 until slots) {
                // Riwayat yang belum penuh diisi nilai terlama agar garis tetap melintang penuh.
                val src = idx - (slots - n)
                val v = data[first + (if (src < 0) 0 else src)].coerceIn(0f, maxV)
                val px = left + idx * step
                val py = bottom - (bottom - top) * (v / maxV)
                if (idx == 0) graphPath.moveTo(px, py) else graphPath.lineTo(px, py)
            }
        }
        c.drawPath(graphPath, graphPaint)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val s = when (mode) {
            OverlayConfig.STYLE_TEXT -> textSize()
            OverlayConfig.STYLE_BAR -> barSize(scale)
            else -> gaugeSize()
        }
        // Ukuran dikembalikan apa adanya. resolveSize() membuat Android mengira bar muat di lebar
        // dialog standar (~880 px) sehingga jendela overlay terpotong.
        setMeasuredDimension(s[0], s[1])
    }

    // ---- gambar ----------------------------------------------------------

    override fun onDraw(canvas: Canvas) {
        when (mode) {
            OverlayConfig.STYLE_TEXT -> drawTextStyle(canvas)
            OverlayConfig.STYLE_BAR -> drawBarStyle(canvas)
            else -> drawGaugeStyle(canvas)
        }
    }

    private fun baselineFor(centerY: Float, p: Paint): Float {
        val fm = p.fontMetrics
        return centerY - (fm.ascent + fm.descent) / 2f
    }

    private fun drawTextStyle(c: Canvas) {
        val items = textItems()
        if (items.isEmpty()) return
        val w = width.toFloat()
        val h = height.toFloat()
        c.drawRoundRect(0f, 0f, w, h, dp(12f), dp(12f), bgPaint)
        val inner = dp(4f)
        val baseLabel = baselineFor(h / 2f, tLabel)
        val baseValue = baselineFor(h / 2f, tValue)

        // Ukuran panel tetap (berdasarkan slot terlebar). Sisa ruang dibagi rata
        // di tepi kiri, di antara item, dan tepi kanan, jadi teks tampil seimbang.
        var contentW = 0f
        for (item in items) {
            contentW += tLabel.measureText(item.label) + inner + tValue.measureText(item.value)
        }
        val space = max(dp(4f), (w - contentW) / (items.size + 1))
        var x = space

        for (item in items) {
            c.drawText(item.label, x, baseLabel, tLabel)
            x += tLabel.measureText(item.label) + inner
            tValue.color = item.color
            c.drawText(item.value, x, baseValue, tValue)
            x += tValue.measureText(item.value) + space
        }
    }

    private fun drawGaugeStyle(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        c.drawRoundRect(0f, 0f, w, h, dp(16f), dp(16f), bgPaint)

        val pad = dp(12f)
        val slot = dp(76f)
        val gap = dp(4f)
        val ring = dp(52f)
        val stroke = dp(6f)
        val headerH = dp(24f)
        val headerGap = dp(6f)
        val labelGap = dp(4f)

        var y = pad
        val list = rings()
        if (showFps) {
            c.drawText(headerText(), w / 2f, baselineFor(y + headerH / 2f, headerPaint), headerPaint)
            y += headerH
            if (list.isNotEmpty()) y += headerGap
        }
        if (list.isEmpty()) return

        val rowW = list.size * slot + (list.size - 1) * gap
        var x = (w - rowW) / 2f
        for (r in list) {
            val cx = x + slot / 2f
            val cy = y + ring / 2f
            val half = ring / 2f - stroke / 2f
            rect.set(cx - half, cy - half, cx + half, cy + half)
            c.drawArc(rect, 0f, 360f, false, trackPaint)
            if (r.pct > 0) {
                arcPaint.color = levelColor(r.pct)
                c.drawArc(rect, -90f, 360f * r.pct / 100f, false, arcPaint)
            }
            c.drawText(r.center, cx, baselineFor(cy, centerPaint), centerPaint)
            val labelTop = y + ring + labelGap
            c.drawText(r.label, cx, labelTop - labelPaint.fontMetrics.ascent, labelPaint)
            x += slot + gap
        }
    }
}
