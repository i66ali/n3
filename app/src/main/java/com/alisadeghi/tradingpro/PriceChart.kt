package com.alisadeghi.tradingpro

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

private data class PriceRange(val low: Double, val high: Double)

private fun chartPriceRange(
    candles: List<MarketCandle>, result: IndicatorResult?, start: Int, visible: Int,
    showLinReg: Boolean, showZones: Boolean, showSR: Boolean, showTrails: Boolean,
    showBollinger: Boolean, showVolumeProfile: Boolean, signal: SignalRecord? = null,
    priceMarker: Double? = null, drawings: List<ChartDrawing> = emptyList()
): PriceRange {
    if (candles.isEmpty()) return PriceRange(0.0, 1.0)
    val from = start.coerceIn(0, candles.lastIndex)
    val end = (from + visible).coerceIn(from + 1, candles.size)
    val view = candles.subList(from, end)
    var lo = view.minOf { it.low }
    var hi = view.maxOf { it.high }
    result?.let { r ->
        if (showLinReg) {
            for (i in from until min(end, r.linregCandles.size)) {
                r.linregCandles[i]?.let { lo = min(lo, it.low); hi = max(hi, it.high) }
                r.signalLine.getOrNull(i)?.let { if (it.isFinite()) { lo = min(lo, it); hi = max(hi, it) } }
            }
        }
        if (showTrails) {
            for (i in from until min(end, r.buyTrail.size)) {
                val b = r.buyTrail[i]; val s = r.sellTrail[i]
                if (b.isFinite()) { lo = min(lo, b); hi = max(hi, b) }
                if (s.isFinite()) { lo = min(lo, s); hi = max(hi, s) }
            }
        }
        if (showBollinger) {
            for (i in from until min(end, r.bbUpper.size)) {
                val u = r.bbUpper[i]; val l = r.bbLower[i]
                if (u.isFinite()) hi = max(hi, u)
                if (l.isFinite()) lo = min(lo, l)
            }
        }
        if (showSR) r.srLevels.forEach { (_, p) ->
            if (p.isFinite() && p in lo * 0.7..hi * 1.3) { lo = min(lo, p); hi = max(hi, p) }
        }
        if (showZones) (r.zonesUpper + r.zonesLower).forEach { (idx, a, b) ->
            if (idx >= from && idx < end) { lo = min(lo, min(a, b)); hi = max(hi, max(a, b)) }
        }
        if (showVolumeProfile) {
            val vp = r.volumeProfile
            if (vp.valLow.isFinite()) lo = min(lo, vp.valLow)
            if (vp.vah.isFinite()) hi = max(hi, vp.vah)
            if (vp.poc.isFinite()) { lo = min(lo, vp.poc); hi = max(hi, vp.poc) }
        }
    }
    signal?.let { sig ->
        lo = min(lo, min(sig.entry, min(sig.stopLoss, sig.takeProfit)))
        hi = max(hi, max(sig.entry, max(sig.stopLoss, sig.takeProfit)))
    }
    priceMarker?.takeIf { it.isFinite() && it > 0.0 }?.let { marker ->
        lo = min(lo, marker)
        hi = max(hi, marker)
    }
    drawings.filter { !it.vertical && it.value.isFinite() && it.value > 0.0 }.forEach { drawing ->
        lo = min(lo, drawing.value)
        hi = max(hi, drawing.value)
    }
    if (!lo.isFinite() || !hi.isFinite() || hi <= lo) {
        val center = view.lastOrNull()?.close ?: 1.0
        return PriceRange(center * 0.99, center * 1.01)
    }
    val pad = (hi - lo) * 0.07
    return PriceRange(lo - pad, hi + pad)
}

/**
 * Main chart renderer: candles, LinReg, UT Bot trails/signals, Bollinger Bands,
 * Volume Profile (POC/VAH/VAL), divergence labels, S/R, zones, drawings and signal levels.
 * Gestures follow the reference chart: pinch zoom, horizontal pan and price-axis pan/scale.
 */
@Composable
fun PriceChart(
    candles: List<MarketCandle>,
    result: IndicatorResult?,
    settings: IndicatorSettings,
    digits: Int,
    showLinReg: Boolean,
    showZones: Boolean,
    showSR: Boolean,
    showTrails: Boolean,
    showMarkers: Boolean,
    showVolume: Boolean = true,
    showBollinger: Boolean = true,
    showVolumeProfile: Boolean = true,
    showDivergence: Boolean = true,
    hideMainCandles: Boolean = false,
    crosshairIndex: Int? = null,
    livePrice: Double? = null,
    zoom: Float = 1f,
    panBars: Float = 0f,
    priceScale: Float = 1f,
    pricePan: Float = 0f,
    onViewportChange: (Float, Float, Float, Float) -> Unit = { _, _, _, _ -> },
    drawings: List<ChartDrawing> = emptyList(),
    signal: SignalRecord? = null,
    priceMarker: Double? = null,
    drawMode: String? = null,
    modifier: Modifier = Modifier,
    onTap: (Int?) -> Unit = {},
    onDrawAt: (Int, Double) -> Unit = { _, _ -> },
    onPriceMarkerChange: (Double) -> Unit = {},
    onSignalLevelChange: (String, Double) -> Unit = { _, _ -> }
) {
    val density = LocalDensity.current
    var activePriceHandle by remember { mutableStateOf<String?>(null) }
    val axisWidth = 70.dp
    val textPaint = remember(density) {
        android.graphics.Paint().apply {
            color = android.graphics.Color.parseColor("#7C8AA0")
            textSize = with(density) { 9.dp.toPx() }
            isAntiAlias = true
            textAlign = android.graphics.Paint.Align.LEFT
        }
    }
    val pricePaint = remember(density) {
        android.graphics.Paint().apply {
            color = android.graphics.Color.WHITE
            textSize = with(density) { 9.dp.toPx() }
            isAntiAlias = true
            isFakeBoldText = true
            textAlign = android.graphics.Paint.Align.LEFT
        }
    }
    val badgePaint = remember(density) {
        android.graphics.Paint().apply {
            color = android.graphics.Color.WHITE
            textSize = with(density) { 8.5.dp.toPx() }
            isAntiAlias = true
            textAlign = android.graphics.Paint.Align.CENTER
            isFakeBoldText = true
        }
    }
    // The original chart draws result.candles, not the raw list that may contain one live bar.
    // Keeping this index space identical prevents the UT Bot trails/markers shifting by one candle.
    val chartCandles = result?.candles?.takeIf { it.isNotEmpty() } ?: candles.filterNot { it.isOpen }

    val changePaint = remember(density) {
        android.graphics.Paint().apply {
            textSize = with(density) { 8.dp.toPx() }
            isAntiAlias = true
            textAlign = android.graphics.Paint.Align.LEFT
        }
    }

    Canvas(
        modifier = modifier.fillMaxSize()
            .pointerInput(chartCandles, result, zoom, panBars, priceScale, pricePan, drawMode, signal,
                showVolume, showLinReg, showZones, showSR, showTrails, showBollinger, showVolumeProfile, crosshairIndex) {
                detectTapGestures { point ->
                    if (chartCandles.isEmpty()) return@detectTapGestures
                    val axisPx = axisWidth.toPx()
                    val plotWidth = (size.width - axisPx).coerceAtLeast(1f)
                    val upper = min(chartCandles.size, 500).coerceAtLeast(1)
                    val visible = (80f / zoom.coerceIn(0.25f, 12f)).toInt().coerceIn(min(20, upper), upper)
                    val start = (chartCandles.size - visible - panBars.toInt()).coerceIn(0, chartCandles.size - visible)
                    if (point.x !in 0f..plotWidth) return@detectTapGestures
                    val barWidth = plotWidth / visible.coerceAtLeast(1)
                    val index = (start + (point.x / barWidth).toInt()).coerceIn(start, start + visible - 1)
                    val plotHeight = size.height * if (showVolume) 0.86f else 0.94f
                    if (drawMode != null && point.y > plotHeight) return@detectTapGestures
                    val base = chartPriceRange(chartCandles, result, start, visible, showLinReg, showZones, showSR,
                        showTrails, showBollinger, showVolumeProfile, signal, priceMarker, drawings)
                    val center = (base.low + base.high) / 2.0 + pricePan
                    val range = ((base.high - base.low) / priceScale.coerceIn(0.25f, 12f)).coerceAtLeast(1e-10)
                    val price = center + range / 2.0 - (point.y / plotHeight.coerceAtLeast(1f)) * range
                    if (drawMode != null) onDrawAt(index, price) else onTap(index)
                }
            }
            .pointerInput(chartCandles, result, zoom, panBars, priceScale, pricePan, signal, priceMarker,
                showVolume, showLinReg, showZones, showSR, showTrails, showBollinger, showVolumeProfile) {
                detectDragGestures(
                    onDragStart = { startPoint ->
                        activePriceHandle = null
                        if (chartCandles.isEmpty()) return@detectDragGestures
                        val axisPx = axisWidth.toPx()
                        val plotWidth = (size.width - axisPx).coerceAtLeast(1f)
                        val upper = min(chartCandles.size, 500).coerceAtLeast(1)
                        val visible = (80f / zoom.coerceIn(0.25f, 12f)).toInt().coerceIn(min(20, upper), upper)
                        val start = (chartCandles.size - visible - panBars.toInt()).coerceIn(0, chartCandles.size - visible)
                        val base = chartPriceRange(chartCandles, result, start, visible, showLinReg, showZones, showSR,
                            showTrails, showBollinger, showVolumeProfile, signal, priceMarker, drawings)
                        val range = ((base.high - base.low) / priceScale.coerceIn(0.25f, 12f)).coerceAtLeast(1e-10)
                        val center = (base.low + base.high) / 2.0 + pricePan
                        val lo = center - range / 2.0
                        val plotHeight = size.height * if (showVolume) 0.86f else 0.94f
                        fun yFor(value: Double) = (plotHeight - ((value - lo) / range * plotHeight)).toFloat()
                        val hit = 24.dp.toPx()
                        val candidates = mutableListOf<Pair<String, Float>>()
                        priceMarker?.let { candidates += "PRICE" to yFor(it) }
                        signal?.let {
                            candidates += "ENTRY" to yFor(it.entry)
                            candidates += "STOP" to yFor(it.stopLoss)
                            candidates += "TARGET" to yFor(it.takeProfit)
                        }
                        val nearest = candidates.minByOrNull { abs(it.second - startPoint.y) }
                        if (nearest != null && abs(nearest.second - startPoint.y) <= hit &&
                            (startPoint.x <= plotWidth + axisPx)) activePriceHandle = nearest.first
                    },
                    onDrag = { change, _ ->
                        val handle = activePriceHandle
                        if (handle != null && chartCandles.isNotEmpty()) {
                            val axisPx = axisWidth.toPx()
                            val plotWidth = (size.width - axisPx).coerceAtLeast(1f)
                            val upper = min(chartCandles.size, 500).coerceAtLeast(1)
                            val visible = (80f / zoom.coerceIn(0.25f, 12f)).toInt().coerceIn(min(20, upper), upper)
                            val start = (chartCandles.size - visible - panBars.toInt()).coerceIn(0, chartCandles.size - visible)
                            val base = chartPriceRange(chartCandles, result, start, visible, showLinReg, showZones, showSR,
                                showTrails, showBollinger, showVolumeProfile, signal, priceMarker, drawings)
                            val range = ((base.high - base.low) / priceScale.coerceIn(0.25f, 12f)).coerceAtLeast(1e-10)
                            val center = (base.low + base.high) / 2.0 + pricePan
                            val lo = center - range / 2.0
                            val plotHeight = size.height * if (showVolume) 0.86f else 0.94f
                            val safeY = change.position.y.coerceIn(0f, plotHeight.coerceAtLeast(1f))
                            val price = center + range / 2.0 -
                                (safeY / plotHeight.coerceAtLeast(1f)) * range
                            when (handle) {
                                "PRICE" -> onPriceMarkerChange(price)
                                "ENTRY", "STOP", "TARGET" -> onSignalLevelChange(handle, price)
                            }
                            change.consume()
                        }
                    },
                    onDragEnd = { activePriceHandle = null },
                    onDragCancel = { activePriceHandle = null }
                )
            }
            .pointerInput(chartCandles, result, zoom, panBars, priceScale, pricePan, signal, priceMarker,
                showVolume, showLinReg, showZones, showSR, showTrails, showBollinger, showVolumeProfile, crosshairIndex) {
                detectTransformGestures { centroid, pan, zoomChange, _ ->
                    if (chartCandles.size < 2 || activePriceHandle != null) return@detectTransformGestures
                    val axisPx = axisWidth.toPx()
                    val plotWidth = (size.width - axisPx).coerceAtLeast(1f)
                    val upper = min(chartCandles.size, 500).coerceAtLeast(1)
                    val oldVisible = (80f / zoom.coerceIn(0.25f, 12f)).toInt().coerceIn(min(20, upper), upper)
                    val plotHeight = (size.height * if (showVolume) 0.86f else 0.94f).coerceAtLeast(1f)
                    val currentStart = (chartCandles.size - oldVisible - panBars.toInt())
                        .coerceIn(0, chartCandles.size - oldVisible)
                    val base = chartPriceRange(
                        chartCandles, result, currentStart, oldVisible, showLinReg,
                        showZones, showSR, showTrails, showBollinger, showVolumeProfile, signal, priceMarker, drawings
                    )
                    val baseCenter = (base.low + base.high) / 2.0
                    val oldPriceRange = ((base.high - base.low) / priceScale.coerceIn(0.25f, 12f)).coerceAtLeast(1e-10)
                    if (centroid.x >= plotWidth - 22.dp.toPx()) {
                        // Pinching / dragging the price column scales and scrolls the price axis around the touched price.
                        val yFraction = (centroid.y / plotHeight).coerceIn(0f, 1f).toDouble()
                        val oldCenter = baseCenter + pricePan
                        val anchorPrice = oldCenter + oldPriceRange / 2.0 - yFraction * oldPriceRange
                        val newScale = (priceScale * zoomChange).coerceIn(0.25f, 12f)
                        val newRange = ((base.high - base.low) / newScale).coerceAtLeast(1e-10)
                        val newCenter = anchorPrice - newRange / 2.0 + yFraction * newRange
                        val newPan = (newCenter - baseCenter + (pan.y / plotHeight) * newRange).toFloat()
                        onViewportChange(zoom, panBars, newScale, newPan)
                    } else {
                        // Anchor horizontal zoom at the midpoint between fingers so candles do not jump away.
                        val newZoom = (zoom * zoomChange).coerceIn(0.25f, 12f)
                        val newVisible = (80f / newZoom).toInt().coerceIn(min(20, upper), upper)
                        val oldStart = (chartCandles.size - oldVisible - panBars.toInt()).coerceIn(0, chartCandles.size - oldVisible)
                        val focusFraction = (centroid.x / plotWidth).coerceIn(0f, 1f)
                        val focusedIndex = oldStart + focusFraction * oldVisible
                        val newStart = focusedIndex - focusFraction * newVisible
                        val anchoredPan = (chartCandles.size - newVisible - newStart)
                            .coerceIn(0f, max(0, chartCandles.size - newVisible).toFloat())
                        val newBarWidth = plotWidth / newVisible.coerceAtLeast(1)
                        val newPan = (anchoredPan - pan.x / newBarWidth.coerceAtLeast(1f))
                            .coerceIn(0f, max(0, chartCandles.size - newVisible).toFloat())
                        val yFraction = (centroid.y / plotHeight).coerceIn(0f, 1f).toDouble()
                        val oldCenter = baseCenter + pricePan
                        val anchorPrice = oldCenter + oldPriceRange / 2.0 - yFraction * oldPriceRange
                        val newRange = oldPriceRange
                        val newCenter = anchorPrice - newRange / 2.0 + yFraction * newRange + (pan.y / plotHeight) * newRange
                        onViewportChange(newZoom, newPan, priceScale, (newCenter - baseCenter).toFloat())
                    }
                }
            }

    ) {
        if (chartCandles.isEmpty()) return@Canvas
        val axisPx = axisWidth.toPx()
        val plotWidth = (size.width - axisPx).coerceAtLeast(1f)
        val upper = min(chartCandles.size, 500).coerceAtLeast(1)
        val visible = (80f / zoom.coerceIn(0.25f, 12f)).toInt().coerceIn(min(20, upper), upper)
        val start = (chartCandles.size - visible - panBars.toInt()).coerceIn(0, chartCandles.size - visible)
        val end = min(chartCandles.size, start + visible)
        val view = chartCandles.subList(start, end)
        val plotHeight = size.height * if (showVolume) 0.86f else 0.94f
        val base = chartPriceRange(chartCandles, result, start, visible, showLinReg, showZones, showSR,
            showTrails, showBollinger, showVolumeProfile, signal, priceMarker, drawings)
        val center = (base.low + base.high) / 2.0 + pricePan
        val range = ((base.high - base.low) / priceScale.coerceIn(0.25f, 12f)).coerceAtLeast(1e-10)
        val lo = center - range / 2.0
        val hi = center + range / 2.0
        fun yOf(price: Double): Float = (plotHeight - ((price - lo) / range * plotHeight)).toFloat()
        val barWidth = plotWidth / visible.coerceAtLeast(1)
        val bodyWidth = (barWidth * 0.62f).coerceIn(1f, 18f)
        fun xOf(index: Int): Float = ((index - start) + 0.5f) * barWidth

        // Reference-style dark background, six horizontal price levels and a dedicated right scale.
        for (tick in 0..6) {
            val price = lo + range * tick / 6.0
            val y = yOf(price)
            drawLine(Color(0xFF1E2A3C), Offset(0f, y), Offset(plotWidth, y), 1f)
            drawIntoCanvas { it.nativeCanvas.drawText(Formats.price(price, digits), plotWidth + 5.dp.toPx(), y + 3.dp.toPx(), textPaint) }
        }
        drawLine(Color(0xFF344054), Offset(plotWidth, 0f), Offset(plotWidth, size.height), 1f)

        result?.let { r ->
            // Longevity supply/demand zones: Pine reference uses two dashed zone boundaries.
            if (showZones) {
                fun drawZone(z: Triple<Int, Double, Double>, color: Color) {
                    if (z.first >= chartCandles.size) return
                    val x1 = if (z.first < start) 0f else (xOf(z.first) - barWidth / 2f).coerceAtLeast(0f)
                    val dash = androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(7f, 5f))
                    if (z.second.isFinite()) drawLine(color, Offset(x1, yOf(z.second)), Offset(plotWidth, yOf(z.second)), 1.4f, pathEffect = dash)
                    if (z.third.isFinite()) drawLine(color, Offset(x1, yOf(z.third)), Offset(plotWidth, yOf(z.third)), 1.4f, pathEffect = dash)
                }
                r.zonesUpper.forEach { drawZone(it, Color(0x55FF5C5C)) }
                r.zonesLower.forEach { drawZone(it, Color(0x552EE59D)) }
            }
            // Support / resistance lines with right-axis tags, matching the reference renderer.
            if (showSR) {
                r.srLevels.forEach { (label, price) ->
                    if (price.isFinite() && price > lo && price < hi) {
                        val y = yOf(price)
                        // The original Pine labels define level type; do not infer it from current price.
                        val isResistance = label.startsWith("R", ignoreCase = true)
                        val c = if (isResistance) Color(0xCCFF5C5C) else Color(0xCC2EE59D)
                        drawLine(c, Offset(0f, y), Offset(plotWidth, y), 1.4f)
                        drawRoundRect(c, Offset(plotWidth + 2.dp.toPx(), y - 6.dp.toPx()),
                            Size(axisPx - 4.dp.toPx(), 12.dp.toPx()), CornerRadius(2.dp.toPx(), 2.dp.toPx()))
                        val tag = android.graphics.Paint(badgePaint).apply { textSize = 7.3.dp.toPx(); textAlign = android.graphics.Paint.Align.LEFT }
                        drawIntoCanvas { it.nativeCanvas.drawText("$label ${Formats.price(price, digits)}", plotWidth + 4.dp.toPx(), y + 3.dp.toPx(), tag) }
                    }
                }
            }
            // Bollinger upper / middle / lower curves.
            if (showBollinger) {
                fun plot(values: DoubleArray, color: Color, width: Float) {
                    val path = Path(); var started = false
                    for (i in start until min(end, values.size)) {
                        val value = values[i]
                        if (!value.isFinite()) { started = false; continue }
                        val p = Offset(xOf(i), yOf(value))
                        if (!started) { path.moveTo(p.x, p.y); started = true } else path.lineTo(p.x, p.y)
                    }
                    drawPath(path, color, style = Stroke(width))
                }
                plot(r.bbUpper, Color(0xFFB084F5), 1.5f)
                plot(r.bbMid, Color(0x887FA3FF), 1f)
                plot(r.bbLower, Color(0xFFB084F5), 1.5f)
            }
            // Volume profile: horizontal distribution and POC / value-area levels.
            if (showVolumeProfile && r.volumeProfile.buckets.isNotEmpty()) {
                val maxVol = r.volumeProfile.buckets.maxOfOrNull { it.second }?.coerceAtLeast(1e-10) ?: 1.0
                val profileWidth = plotWidth * 0.16f
                r.volumeProfile.buckets.forEach { (price, volume) ->
                    if (price !in lo..hi || volume <= 0.0) return@forEach
                    val width = (volume / maxVol * profileWidth).toFloat()
                    val y = yOf(price)
                    val isPoc = abs(price - r.volumeProfile.poc) <= range / r.volumeProfile.buckets.size
                    drawRect(
                        if (isPoc) Color(0x885FC8FF) else Color(0x335F8FEA),
                        Offset(plotWidth - width, y - 1.5.dp.toPx()),
                        Size(width, 3.dp.toPx())
                    )
                }
                fun vpLevel(value: Double, name: String, color: Color, stroke: Float) {
                    if (!value.isFinite() || value !in lo..hi) return
                    val y = yOf(value)
                    drawLine(color, Offset(0f, y), Offset(plotWidth, y), stroke,
                        pathEffect = androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(6f, 4f)))
                    val paint = android.graphics.Paint(textPaint).apply { this.color = color.toArgb(); textSize = 8.dp.toPx(); isFakeBoldText = true }
                    drawIntoCanvas { it.nativeCanvas.drawText("$name ${Formats.price(value, digits)}", 4.dp.toPx(), y - 3.dp.toPx(), paint) }
                }
                vpLevel(r.volumeProfile.poc, "POC", Color(0xFFFFC857), 1.8f)
                vpLevel(r.volumeProfile.vah, "VAH", Color(0xFFA78BFA), 1.1f)
                vpLevel(r.volumeProfile.valLow, "VAL", Color(0xFFA78BFA), 1.1f)
            }
        }

        // Main market chartCandles and Pine-style LinReg candle overlay.
        view.forEachIndexed { vi, candle ->
            val index = start + vi
            val x = xOf(index)
            val up = candle.close >= candle.open
            val candleColor = if (up) Green else Red
            if (!hideMainCandles) {
                drawLine(candleColor, Offset(x, yOf(candle.high)), Offset(x, yOf(candle.low)), 1.4f)
                val top = yOf(max(candle.open, candle.close))
                val bottom = yOf(min(candle.open, candle.close))
                drawRect(candleColor, Offset(x - bodyWidth / 2f, top), Size(bodyWidth, max(bottom - top, 1f)))
            }
            if (showLinReg) result?.linregCandles?.getOrNull(index)?.let { lr ->
                val state = result.positionState.getOrElse(index) { 0 }
                val directionUp = lr.close >= lr.open
                val baseColor = when (state) { 1 -> Green; -1 -> Red; else -> if (directionUp) Green else Red }
                val color = baseColor.copy(alpha = if (hideMainCandles) 1f else 0.65f)
                drawLine(color, Offset(x, yOf(lr.high)), Offset(x, yOf(lr.low)), if (hideMainCandles) 2f else 1.4f)
                val top = yOf(max(lr.open, lr.close)); val bottom = yOf(min(lr.open, lr.close))
                drawRect(color, Offset(x - bodyWidth / 2f, top), Size(bodyWidth, max(bottom - top, 1f)))
            }
        }

        result?.let { r ->
            fun pathOf(values: DoubleArray, color: Color, width: Float) {
                val path = Path(); var started = false
                for (i in start until min(end, values.size)) {
                    val value = values[i]
                    if (!value.isFinite()) { started = false; continue }
                    val p = Offset(xOf(i), yOf(value))
                    if (!started) { path.moveTo(p.x, p.y); started = true } else path.lineTo(p.x, p.y)
                }
                drawPath(path, color, style = Stroke(width))
            }
            // The original reference draws the smoothed LinReg signal line over the candles.
            if (showLinReg) pathOf(r.signalLine, Blue, 2.2f)
            if (showTrails) {
                if (settings.showTrailBuy) pathOf(r.buyTrail, Color(0xCC2EE59D), 1.7f)
                if (settings.showTrailSell) pathOf(r.sellTrail, Color(0xCCFF5C5C), 1.7f)
            }
            if (showMarkers) {
                fun badge(index: Int, text: String, bg: Color, above: Boolean) {
                    if (index !in start until end || index !in chartCandles.indices) return
                    val x = xOf(index)
                    val baseY = if (above) yOf(chartCandles[index].high) - 22.dp.toPx() else yOf(chartCandles[index].low) + 12.dp.toPx()
                    val y = baseY.coerceIn(2f, plotHeight - 14.dp.toPx())
                    val w = 34.dp.toPx(); val h = 12.dp.toPx()
                    drawRoundRect(bg, Offset(x - w / 2f, y), Size(w, h), CornerRadius(2.dp.toPx(), 2.dp.toPx()))
                    drawIntoCanvas { it.nativeCanvas.drawText(text, x, y + 9.dp.toPx(), badgePaint) }
                }
                r.buyMarkers.forEach { badge(it, "BUY", Color(0xDD16A34A), above = false) }
                r.sellMarkers.forEach { badge(it, "SELL", Color(0xDDB91C1C), above = true) }
                if (showDivergence) r.divergences.forEach { d ->
                    badge(d.index, if (d.bullish) "Bull Div" else "Bear Div",
                        if (d.bullish) Color(0xCC0D9488) else Color(0xCCB45309), above = !d.bullish)
                }
            }
            if (safelyShowDashboard(settings, result)) {
                val p = android.graphics.Paint(textPaint).apply { color = Color(0xFFE8EEF7).toArgb(); textSize = 8.dp.toPx() }
                val rows = r.dashboard.lines().take(6)
                rows.forEachIndexed { index, row ->
                    drawRoundRect(Color(0xAA111827), Offset(5.dp.toPx(), 5.dp.toPx() + index * 12.dp.toPx()),
                        Size(min(plotWidth * 0.40f, 150.dp.toPx()), 11.dp.toPx()), CornerRadius(2.dp.toPx(), 2.dp.toPx()))
                    drawIntoCanvas { it.nativeCanvas.drawText(row, 8.dp.toPx(), 13.dp.toPx() + index * 12.dp.toPx(), p) }
                }
            }
        }

        // User-drawn horizontal / vertical levels.
        drawings.forEach { drawing ->
            if (drawing.vertical) {
                val targetTime = drawing.value.toLong()
                val index = chartCandles.indices.minByOrNull { abs(chartCandles[it].time - targetTime) }
                if (index != null && index in start until end) {
                    val x = xOf(index)
                    drawLine(Color(0xFFB084F5), Offset(x, 0f), Offset(x, plotHeight), 1.5f,
                        pathEffect = androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(7f, 5f)))
                }
            } else if (drawing.value in lo..hi) {
                val y = yOf(drawing.value)
                drawLine(Color(0xFFB084F5), Offset(0f, y), Offset(plotWidth, y), 1.5f,
                    pathEffect = androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(7f, 5f)))
                drawIntoCanvas { it.nativeCanvas.drawText(drawing.label, 4.dp.toPx(), y - 3.dp.toPx(), textPaint) }
            }
        }

        // Crosshair follows chart taps and shows the selected candle price/time.
        crosshairIndex?.takeIf { it in chartCandles.indices && it in start until end }?.let { index ->
            val x = xOf(index)
            val y = yOf(chartCandles[index].close).coerceIn(0f, plotHeight)
            val dash = androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(7f, 6f), 0f)
            drawLine(Color(0x99E8EEF7), Offset(x, 0f), Offset(x, plotHeight), 1f, pathEffect = dash)
            drawLine(Color(0x99E8EEF7), Offset(0f, y), Offset(plotWidth, y), 1f, pathEffect = dash)
            drawRoundRect(Color(0xFF2563EB), Offset(plotWidth + 2.dp.toPx(), y - 7.dp.toPx()),
                Size(axisPx - 4.dp.toPx(), 14.dp.toPx()), CornerRadius(2.dp.toPx(), 2.dp.toPx()))
            val crossPaint = android.graphics.Paint(pricePaint).apply { textSize = 8.dp.toPx() }
            drawIntoCanvas { it.nativeCanvas.drawText(Formats.price(chartCandles[index].close, digits), plotWidth + 4.dp.toPx(), y + 3.dp.toPx(), crossPaint) }
        }

        // Signal entry, stop and target levels.
        signal?.let { sig ->
            fun level(value: Double, label: String, color: Color) {
                if (!value.isFinite() || value <= lo || value >= hi) return
                val y = yOf(value)
                drawLine(color, Offset(0f, y), Offset(plotWidth, y), 2.dp.toPx())
                drawRoundRect(color, Offset(plotWidth + 2.dp.toPx(), y - 7.dp.toPx()),
                    Size(axisPx - 4.dp.toPx(), 14.dp.toPx()), CornerRadius(2.dp.toPx(), 2.dp.toPx()))
                val paint = android.graphics.Paint(pricePaint).apply { textSize = 8.dp.toPx(); this.color = color.toArgb() }
                drawIntoCanvas { it.nativeCanvas.drawText(Formats.price(value, digits), plotWidth + 4.dp.toPx(), y + 3.dp.toPx(), paint) }
                val labelPaint = android.graphics.Paint(paint).apply { textSize = 8.dp.toPx() }
                drawIntoCanvas { it.nativeCanvas.drawText(label, 4.dp.toPx(), y - 4.dp.toPx(), labelPaint) }
            }
            level(sig.entry, "ENTRY", Color(0xFF60A5FA))
            level(sig.stopLoss, "STOP", Red)
            level(sig.takeProfit, "TARGET", Green)
        }

        // Draggable user price marker. Drag the horizontal line to update its price label.
        priceMarker?.takeIf { it.isFinite() && it > 0.0 }?.let { marker ->
            val y = yOf(marker)
            if (y in 0f..plotHeight) {
                val markerColor = Color(0xFFFFC857)
                drawLine(markerColor, Offset(0f, y), Offset(plotWidth, y), 1.6f,
                    pathEffect = androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(5f, 4f)))
                drawRoundRect(markerColor, Offset(plotWidth + 2.dp.toPx(), y - 8.dp.toPx()),
                    Size(axisPx - 4.dp.toPx(), 16.dp.toPx()), CornerRadius(2.dp.toPx(), 2.dp.toPx()))
                val markerPaint = android.graphics.Paint(pricePaint).apply { textSize = 8.dp.toPx(); color = android.graphics.Color.BLACK }
                drawIntoCanvas { it.nativeCanvas.drawText(Formats.price(marker, digits), plotWidth + 4.dp.toPx(), y + 3.dp.toPx(), markerPaint) }
            }
        }

        // Last traded price and candle move on the right-side price scale.
        val lastCandle = chartCandles.last()
        val currentPrice = livePrice?.takeIf { it.isFinite() && it > 0.0 } ?: lastCandle.close
        val previous = chartCandles.getOrNull(chartCandles.lastIndex - 1)
        val pct = if (previous != null && previous.close != 0.0) (currentPrice - previous.close) / previous.close * 100.0 else 0.0
        val lastY = yOf(currentPrice).coerceIn(10f, max(plotHeight, 12f))
        val lastUp = pct >= 0.0
        val lastColor = if (lastUp) Green else Red
        drawLine(lastColor, Offset(0f, lastY), Offset(plotWidth, lastY), 1.2f)
        drawRoundRect(lastColor, Offset(plotWidth + 2.dp.toPx(), lastY - 7.dp.toPx()),
            Size(axisPx - 4.dp.toPx(), 18.dp.toPx()), CornerRadius(2.dp.toPx(), 2.dp.toPx()))
        val axisPricePaint = android.graphics.Paint(pricePaint).apply { textSize = 8.dp.toPx() }
        drawIntoCanvas { canvas ->
            canvas.nativeCanvas.drawText(Formats.price(currentPrice, digits), plotWidth + 4.dp.toPx(), lastY - 1.dp.toPx(), axisPricePaint)
            changePaint.color = android.graphics.Color.WHITE
            canvas.nativeCanvas.drawText((if (pct >= 0) "+" else "") + Formats.num(pct, 2) + "%", plotWidth + 4.dp.toPx(), lastY + 9.dp.toPx(), changePaint)
        }

        // Volume bars in the lower strip, as in the reference chart.
        if (showVolume) {
            val volumeHeight = (size.height - plotHeight).coerceAtLeast(1f)
            val maxVol = max(view.maxOf { it.volume }, 1e-10)
            view.forEachIndexed { i, candle ->
                val h = (candle.volume / maxVol * volumeHeight * 0.84f).toFloat()
                drawRect(
                    if (candle.close >= candle.open) Color(0x6634D399) else Color(0x66EF4444),
                    Offset(i * barWidth + barWidth * 0.16f, size.height - h),
                    Size(bodyWidth, h)
                )
            }
        }
    }
}

private fun safelyShowDashboard(settings: IndicatorSettings, result: IndicatorResult?): Boolean =
    settings.showDashboard && !result?.dashboard.isNullOrBlank()

/** Lower indicator window: RSI, MACD histogram and Stochastic K/D, aligned to the main chart. */
@Composable
fun IndicatorPane(
    candles: List<MarketCandle>, settings: IndicatorSettings,
    zoom: Float, panBars: Float, modifier: Modifier = Modifier
) {
    val density = LocalDensity.current
    val labelPaint = remember(density) {
        android.graphics.Paint().apply {
            color = android.graphics.Color.parseColor("#AAB3C5")
            textSize = with(density) { 8.dp.toPx() }
            isAntiAlias = true
        }
    }
    val close = remember(candles) { DoubleArray(candles.size) { candles[it].close } }
    val high = remember(candles) { DoubleArray(candles.size) { candles[it].high } }
    val low = remember(candles) { DoubleArray(candles.size) { candles[it].low } }
    val rsiValues = remember(close, settings.rsiLength) { IndicatorEngine.rsi(close, settings.rsiLength) }
    val fast = remember(close, settings.macdFast) { IndicatorEngine.emaArr(close, settings.macdFast) }
    val slow = remember(close, settings.macdSlow) { IndicatorEngine.emaArr(close, settings.macdSlow) }
    val macdValues = remember(fast, slow, settings.macdSignal) {
        val line = DoubleArray(close.size) { i -> if (fast[i].isFinite() && slow[i].isFinite()) fast[i] - slow[i] else Double.NaN }
        val signal = IndicatorEngine.emaArr(line, settings.macdSignal)
        DoubleArray(close.size) { i -> if (line[i].isFinite() && signal[i].isFinite()) line[i] - signal[i] else Double.NaN }
    }
    val stoch = remember(high, low, close, settings.stochLength, settings.stochK, settings.stochD) {
        IndicatorEngine.stochastic(high, low, close, settings.stochLength, settings.stochK, settings.stochD)
    }
    Canvas(modifier = modifier.fillMaxSize()) {
        if (candles.size < 2) return@Canvas
        val upper = min(candles.size, 500).coerceAtLeast(1)
        val visible = (80f / zoom.coerceIn(0.25f, 12f)).toInt().coerceIn(min(20, upper), upper)
        val start = (candles.size - visible - panBars.toInt()).coerceIn(0, candles.size - visible)
        val barW = size.width / visible
        val sectionHeight = size.height / 3f
        fun drawOscillator(values: DoubleArray, top: Float, bottom: Float, color: Color, minVal: Double, maxVal: Double, label: String) {
            for (level in listOf(30.0, 50.0, 70.0)) {
                if (minVal == 0.0 && maxVal == 100.0) {
                    val y = bottom - ((level - minVal) / (maxVal - minVal)).toFloat() * (bottom - top)
                    drawLine(Color(0xFF30394B), Offset(0f, y), Offset(size.width, y), 0.8f)
                }
            }
            val path = Path(); var started = false
            for (i in start until min(start + visible, values.size)) {
                val value = values[i]
                if (!value.isFinite()) { started = false; continue }
                val ratio = ((value - minVal) / (maxVal - minVal)).coerceIn(0.0, 1.0)
                val point = Offset((i - start + 0.5f) * barW, bottom - ratio.toFloat() * (bottom - top))
                if (!started) { path.moveTo(point.x, point.y); started = true } else path.lineTo(point.x, point.y)
            }
            drawPath(path, color, style = Stroke(1.35f))
            drawIntoCanvas { it.nativeCanvas.drawText(label, 5.dp.toPx(), top + 8.dp.toPx(), labelPaint) }
        }
        drawOscillator(rsiValues, 0f, sectionHeight, Color(0xFF60A5FA), 0.0, 100.0, "RSI(${settings.rsiLength})")
        val macdTop = sectionHeight + 3.dp.toPx()
        val macdBottom = sectionHeight * 2f - 3.dp.toPx()
        val maxMacd = (start until min(start + visible, macdValues.size)).mapNotNull { macdValues[it].takeIf { v -> v.isFinite() }?.let(::abs) }.maxOrNull()?.coerceAtLeast(1e-10) ?: 1.0
        val mid = (macdTop + macdBottom) / 2f
        drawLine(Color(0xFF30394B), Offset(0f, mid), Offset(size.width, mid), 0.8f)
        for (i in start until min(start + visible, macdValues.size)) {
            val value = macdValues[i]
            if (!value.isFinite()) continue
            val h = (abs(value) / maxMacd * ((macdBottom - macdTop) / 2f).toDouble()).toFloat()
            val x = (i - start + 0.15f) * barW
            drawRect(if (value >= 0) Color(0xAA34D399) else Color(0xAAEF6464), Offset(x, if (value >= 0) mid - h else mid), Size(max(1f, barW * 0.7f), max(1f, h)))
        }
        drawIntoCanvas { it.nativeCanvas.drawText("MACD Histogram", 5.dp.toPx(), macdTop + 8.dp.toPx(), labelPaint) }
        val stochTop = sectionHeight * 2f + 2.dp.toPx()
        val stochBottom = size.height - 2.dp.toPx()
        drawOscillator(stoch.first, stochTop, stochBottom, Color(0xFFA78BFA), 0.0, 100.0, "Stoch %K")
        val signalPath = Path(); var started = false
        for (i in start until min(start + visible, stoch.second.size)) {
            val v = stoch.second[i]
            if (!v.isFinite()) { started = false; continue }
            val p = Offset((i - start + 0.5f) * barW, stochBottom - (v / 100.0).toFloat() * (stochBottom - stochTop))
            if (!started) { signalPath.moveTo(p.x, p.y); started = true } else signalPath.lineTo(p.x, p.y)
        }
        drawPath(signalPath, Color(0xFFFFC857), style = Stroke(1.1f))
        drawIntoCanvas { it.nativeCanvas.drawText("%D", size.width - 25.dp.toPx(), stochTop + 8.dp.toPx(), labelPaint) }
    }
}
