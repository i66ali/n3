package com.alisadeghi.tradingpro

import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

data class IndicatorSettings(
    val aBuy: Double = 2.0, val cBuy: Int = 1,
    val aSell: Double = 2.0, val cSell: Int = 1,
    val showTrailBuy: Boolean = true, val showTrailSell: Boolean = true,
    val signalLength: Int = 7, val smaSignal: Boolean = true,
    val linReg: Boolean = true, val linregLength: Int = 11,
    val showZones: Boolean = true, val longevityLength: Int = 5,
    val showSR: Boolean = true,
    val showDashboard: Boolean = true,
    val showBollinger: Boolean = true,
    val showVolumeProfile: Boolean = true,
    val showDivergence: Boolean = true,
    val hideMainCandles: Boolean = false,
    val bollingerLength: Int = 20,
    val bollingerMultiplier: Double = 2.0,
    val macdFast: Int = 12, val macdSlow: Int = 26, val macdSignal: Int = 9,
    val stochLength: Int = 14, val stochK: Int = 3, val stochD: Int = 3,
    val rsiLength: Int = 14
) {
    fun toJson(): String = JSONObject().apply {
        put("aBuy", aBuy); put("cBuy", cBuy); put("aSell", aSell); put("cSell", cSell)
        put("stb", showTrailBuy); put("sts", showTrailSell)
        put("sl", signalLength); put("smaSig", smaSignal); put("lr", linReg); put("lrl", linregLength)
        put("zones", showZones); put("lz", longevityLength); put("sr", showSR); put("dash", showDashboard)
        put("bb", showBollinger); put("vp", showVolumeProfile); put("div", showDivergence)
        put("hideCandles", hideMainCandles); put("bbLen", bollingerLength); put("bbMult", bollingerMultiplier)
        put("mf", macdFast); put("ms", macdSlow); put("msg", macdSignal)
        put("stl", stochLength); put("sk", stochK); put("sd", stochD); put("rsi", rsiLength)
    }.toString()

    companion object {
        fun fromJson(s: String): IndicatorSettings {
            if (s.isBlank()) return IndicatorSettings()
            return runCatching {
                val o = JSONObject(s)
                IndicatorSettings(
                    aBuy = o.optDouble("aBuy", 2.0), cBuy = o.optInt("cBuy", 1),
                    aSell = o.optDouble("aSell", 2.0), cSell = o.optInt("cSell", 1),
                    showTrailBuy = o.optBoolean("stb", true), showTrailSell = o.optBoolean("sts", true),
                    signalLength = o.optInt("sl", 7).coerceIn(1, 100), smaSignal = o.optBoolean("smaSig", true),
                    linReg = o.optBoolean("lr", true), linregLength = o.optInt("lrl", 11).coerceIn(2, 200),
                    showZones = o.optBoolean("zones", true), longevityLength = o.optInt("lz", 5).coerceIn(2, 50),
                    showSR = o.optBoolean("sr", true), showDashboard = o.optBoolean("dash", true),
                    showBollinger = o.optBoolean("bb", true), showVolumeProfile = o.optBoolean("vp", true),
                    showDivergence = o.optBoolean("div", true), hideMainCandles = o.optBoolean("hideCandles", false),
                    bollingerLength = o.optInt("bbLen", 20).coerceIn(5, 200),
                    bollingerMultiplier = o.optDouble("bbMult", 2.0).coerceIn(0.5, 4.0),
                    macdFast = o.optInt("mf", 12).coerceIn(2, 100), macdSlow = o.optInt("ms", 26).coerceIn(3, 200),
                    macdSignal = o.optInt("msg", 9).coerceIn(2, 100),
                    stochLength = o.optInt("stl", 14).coerceIn(2, 100), stochK = o.optInt("sk", 3).coerceIn(1, 20),
                    stochD = o.optInt("sd", 3).coerceIn(1, 20), rsiLength = o.optInt("rsi", 14).coerceIn(2, 100)
                )
            }.getOrDefault(IndicatorSettings())
        }
    }
}

data class LinRegCandle(val open: Double, val high: Double, val low: Double, val close: Double)
data class VolumeProfileData(
    val poc: Double = Double.NaN,
    val vah: Double = Double.NaN,
    val valLow: Double = Double.NaN,
    val buckets: List<Pair<Double, Double>> = emptyList()
)
data class DivergenceEvent(val index: Int, val bullish: Boolean, val label: String)

data class IndicatorResult(
    val candles: List<MarketCandle>,
    val linregCandles: List<LinRegCandle?>,
    val signalLine: DoubleArray,
    val buyTrail: DoubleArray,
    val sellTrail: DoubleArray,
    val buyMarkers: List<Int>,
    val sellMarkers: List<Int>,
    val position: Int,
    val positionState: IntArray,
    val lastBuyBar: Int?,
    val lastSellBar: Int?,
    val srLevels: List<Pair<String, Double>>,
    val zonesUpper: List<Triple<Int, Double, Double>>,
    val zonesLower: List<Triple<Int, Double, Double>>,
    val bbUpper: DoubleArray,
    val bbMid: DoubleArray,
    val bbLower: DoubleArray,
    val bbSqueeze: Boolean,
    val volumeProfile: VolumeProfileData,
    val divergences: List<DivergenceEvent>,
    val dashboard: String
) {
    fun isBuyOnLastBar(): Boolean = buyMarkers.lastOrNull() == candles.lastIndex
    fun isSellOnLastBar(): Boolean = sellMarkers.lastOrNull() == candles.lastIndex
    fun latestSignalIndex(): Int = max(lastBuyBar ?: -1, lastSellBar ?: -1)
    fun sideAt(index: Int): String? = when (index) {
        in buyMarkers -> "BUY"
        in sellMarkers -> "SELL"
        else -> null
    }
}

object IndicatorEngine {

    /** Pine-aligned overlay set: UT Bot, LinReg, Longevity Zones, S/R, Bollinger, VP, divergence and dashboard. */
    fun compute(closed: List<MarketCandle>, s: IndicatorSettings): IndicatorResult {
        require(closed.size >= 2) { "حداقل دو کندل بسته برای محاسبه لازم است." }
        val n = closed.size
        val open = DoubleArray(n) { closed[it].open }
        val high = DoubleArray(n) { closed[it].high }
        val low = DoubleArray(n) { closed[it].low }
        val close = DoubleArray(n) { closed[it].close }

        // ---------- UT Bot: independent buy/sell ATR trails ----------
        val buyEnabled = s.cBuy > 0 && s.aBuy > 0.0
        val sellEnabled = s.cSell > 0 && s.aSell > 0.0
        val atrBuy = if (buyEnabled) atr(close, high, low, s.cBuy) else DoubleArray(n) { Double.NaN }
        val atrSell = if (sellEnabled) atr(close, high, low, s.cSell) else DoubleArray(n) { Double.NaN }
        val trailBuy = DoubleArray(n) { Double.NaN }
        val trailSell = DoubleArray(n) { Double.NaN }
        for (i in 0 until n) {
            if (buyEnabled && atrBuy[i].isFinite()) {
                val loss = s.aBuy * atrBuy[i]
                trailBuy[i] = if (i == 0 || !trailBuy[i - 1].isFinite()) close[i] - loss
                else if (close[i] > trailBuy[i - 1] && close[i - 1] > trailBuy[i - 1]) max(trailBuy[i - 1], close[i] - loss)
                else if (close[i] < trailBuy[i - 1] && close[i - 1] < trailBuy[i - 1]) min(trailBuy[i - 1], close[i] + loss)
                else if (close[i] > trailBuy[i - 1]) close[i] - loss else close[i] + loss
            }
            if (sellEnabled && atrSell[i].isFinite()) {
                val loss = s.aSell * atrSell[i]
                trailSell[i] = if (i == 0 || !trailSell[i - 1].isFinite()) close[i] + loss
                else if (close[i] > trailSell[i - 1] && close[i - 1] > trailSell[i - 1]) max(trailSell[i - 1], close[i] - loss)
                else if (close[i] < trailSell[i - 1] && close[i - 1] < trailSell[i - 1]) min(trailSell[i - 1], close[i] + loss)
                else if (close[i] > trailSell[i - 1]) close[i] - loss else close[i] + loss
            }
        }
        val buyMarkers = mutableListOf<Int>()
        val sellMarkers = mutableListOf<Int>()
        var pos = 0
        val positionState = IntArray(n)
        var lastBuy: Int? = null
        var lastSell: Int? = null
        for (i in 1 until n) {
            val buy = buyEnabled && trailBuy[i].isFinite() && trailBuy[i - 1].isFinite() &&
                close[i] > trailBuy[i] && close[i - 1] <= trailBuy[i - 1] && pos <= 0
            val sell = sellEnabled && trailSell[i].isFinite() && trailSell[i - 1].isFinite() &&
                close[i] < trailSell[i] && close[i - 1] >= trailSell[i - 1] && pos >= 0
            if (buy) { buyMarkers.add(i); lastBuy = i; pos = 1 }
            else if (sell) { sellMarkers.add(i); lastSell = i; pos = -1 }
            positionState[i] = pos
        }

        // ---------- LinReg candles / signal ----------
        val lrO = if (s.linReg) linreg(open, s.linregLength) else open.copyOf()
        val lrH = if (s.linReg) linreg(high, s.linregLength) else high.copyOf()
        val lrL = if (s.linReg) linreg(low, s.linregLength) else low.copyOf()
        val lrC = if (s.linReg) linreg(close, s.linregLength) else close.copyOf()
        val signalLine = if (s.smaSignal) smaSafe(lrC, s.signalLength) else emaArr(lrC, s.signalLength)

        // ---------- Longevity zones ----------
        val zonesUpper = mutableListOf<Triple<Int, Double, Double>>()
        val zonesLower = mutableListOf<Triple<Int, Double, Double>>()
        if (s.showZones && n > 25) {
            val halfAtr = atr(close, high, low, 20)
            for (i in 1 until n) {
                val from = (i - s.longevityLength + 1).coerceAtLeast(0)
                val hh = (from..i).maxOf { high[it] }
                val ll = (from..i).minOf { low[it] }
                val prevFrom = (i - s.longevityLength).coerceAtLeast(0)
                val prevTo = i - 1
                val hhPrev = if (prevTo >= prevFrom) (prevFrom..prevTo).maxOf { high[it] } else Double.NEGATIVE_INFINITY
                val llPrev = if (prevTo >= prevFrom) (prevFrom..prevTo).minOf { low[it] } else Double.POSITIVE_INFINITY
                if (high[i - 1] == hhPrev && high[i] < hh && halfAtr[i].isFinite()) zonesUpper.add(Triple(i - 1, hh, hh - halfAtr[i] * 0.5))
                if (low[i - 1] == llPrev && low[i] > ll && halfAtr[i].isFinite()) zonesLower.add(Triple(i - 1, ll + halfAtr[i] * 0.5, ll))
                zonesUpper.removeAll { it.first < i && high[i] > it.second }
                zonesLower.removeAll { it.first < i && low[i] < it.third }
                while (zonesUpper.size > 10) zonesUpper.removeAt(0)
                while (zonesLower.size > 10) zonesLower.removeAt(0)
            }
        }

        // ---------- Support / resistance: restored from the reference Pine implementation ----------
        // Evaluate each lookback against the available history, then keep the nearest distinct levels.
        val rawSr = mutableListOf<Pair<String, Double>>()
        if (s.showSR) {
            val srLens = intArrayOf(1000, 750, 500, 250, 100, 50, 10)
            for ((idx, lookback) in srLens.withIndex()) {
                val from = max(0, n - lookback)
                if (from < n) {
                    var highest = -Double.MAX_VALUE
                    var lowest = Double.MAX_VALUE
                    for (j in from until n) {
                        if (high[j] > highest) highest = high[j]
                        if (low[j] < lowest) lowest = low[j]
                    }
                    if (highest.isFinite()) rawSr += "R${idx + 1}" to highest
                    if (lowest.isFinite()) rawSr += "S${idx + 1}" to lowest
                }
            }
        }
        val srLevels = mutableListOf<Pair<String, Double>>()
        val lastPriceRef = close.lastOrNull() ?: 0.0
        val minSrGap = abs(lastPriceRef) * 0.0015 + 1e-9
        for (pair in rawSr.sortedBy { abs(it.second - lastPriceRef) }) {
            if (srLevels.none { abs(it.second - pair.second) < minSrGap }) {
                srLevels += pair
            }
            if (srLevels.size >= 10) break
        }

        // ---------- Bollinger Bands ----------
        val bbMid = smaSafe(close, s.bollingerLength)
        val bbUpper = DoubleArray(n) { Double.NaN }
        val bbLower = DoubleArray(n) { Double.NaN }
        val bbWidth = DoubleArray(n) { Double.NaN }
        for (i in (s.bollingerLength - 1).coerceAtLeast(0) until n) {
            val mid = bbMid[i]
            if (!mid.isFinite()) continue
            var variance = 0.0
            for (j in i - s.bollingerLength + 1..i) { val delta = close[j] - mid; variance += delta * delta }
            val deviation = sqrt(variance / s.bollingerLength)
            bbUpper[i] = mid + s.bollingerMultiplier * deviation
            bbLower[i] = mid - s.bollingerMultiplier * deviation
            bbWidth[i] = if (abs(mid) > 1e-12) (bbUpper[i] - bbLower[i]) / abs(mid) else Double.NaN
        }
        val recentWidths = bbWidth.takeLast(50).filter { it.isFinite() }
        val bbSqueeze = recentWidths.size >= 10 && bbWidth.last().isFinite() && bbWidth.last() <= recentWidths.average() * 0.75

        // ---------- Volume profile (last 120 bars, 24 price bins) ----------
        val volumeProfile = buildVolumeProfile(closed, bins = 24, lookback = 120)

        // ---------- RSI price divergences ----------
        val divergences = if (s.showDivergence) detectDivergences(close, high, low, rsi(close, s.rsiLength)) else emptyList()

        return IndicatorResult(
            candles = closed,
            linregCandles = List(n) { i -> LinRegCandle(lrO[i], lrH[i], lrL[i], lrC[i]) },
            signalLine = signalLine,
            buyTrail = trailBuy,
            sellTrail = trailSell,
            buyMarkers = buyMarkers,
            sellMarkers = sellMarkers,
            position = pos,
            positionState = positionState,
            lastBuyBar = lastBuy,
            lastSellBar = lastSell,
            srLevels = srLevels,
            zonesUpper = zonesUpper,
            zonesLower = zonesLower,
            bbUpper = bbUpper,
            bbMid = bbMid,
            bbLower = bbLower,
            bbSqueeze = bbSqueeze,
            volumeProfile = volumeProfile,
            divergences = divergences,
            dashboard = dashboard(closed, s, pos, if (pos == 1) trailBuy.last() else trailSell.last())
        )
    }

    private fun buildVolumeProfile(candles: List<MarketCandle>, bins: Int, lookback: Int): VolumeProfileData {
        if (candles.isEmpty()) return VolumeProfileData()
        val subset = candles.takeLast(lookback)
        val low = subset.minOf { it.low }
        val high = subset.maxOf { it.high }
        if (!low.isFinite() || !high.isFinite() || high <= low) return VolumeProfileData()
        val step = (high - low) / bins
        if (!step.isFinite() || step <= 0.0) return VolumeProfileData()
        val volume = DoubleArray(bins)
        subset.forEach { candle ->
            val typical = (candle.high + candle.low + candle.close) / 3.0
            val index = (((typical - low) / step).toInt()).coerceIn(0, bins - 1)
            volume[index] += candle.volume.coerceAtLeast(0.0)
        }
        val total = volume.sum()
        if (total <= 0.0) return VolumeProfileData()
        val pocIndex = volume.indices.maxByOrNull { volume[it] } ?: return VolumeProfileData()
        var left = pocIndex
        var right = pocIndex
        var accumulated = volume[pocIndex]
        while (accumulated < total * 0.70 && (left > 0 || right < bins - 1)) {
            val leftVol = if (left > 0) volume[left - 1] else -1.0
            val rightVol = if (right < bins - 1) volume[right + 1] else -1.0
            if (rightVol > leftVol) { right++; accumulated += volume[right] }
            else if (left > 0) { left--; accumulated += volume[left] }
            else break
        }
        val buckets = volume.indices.map { i -> (low + (i + 0.5) * step) to volume[i] }
        return VolumeProfileData(
            poc = low + (pocIndex + 0.5) * step,
            vah = low + (right + 1.0) * step,
            valLow = low + left * step,
            buckets = buckets
        )
    }

    private fun detectDivergences(
        close: DoubleArray, high: DoubleArray, low: DoubleArray, rsiValues: DoubleArray
    ): List<DivergenceEvent> {
        val n = close.size
        val leftRight = 3
        if (n < 2 * leftRight + 20) return emptyList()
        val lowPivots = mutableListOf<Int>()
        val highPivots = mutableListOf<Int>()
        for (i in leftRight until n - leftRight) {
            var pivotLow = true
            var pivotHigh = true
            for (j in i - leftRight..i + leftRight) {
                if (j == i) continue
                if (low[j] <= low[i]) pivotLow = false
                if (high[j] >= high[i]) pivotHigh = false
            }
            if (pivotLow && rsiValues[i].isFinite()) lowPivots.add(i)
            if (pivotHigh && rsiValues[i].isFinite()) highPivots.add(i)
        }
        val events = mutableListOf<DivergenceEvent>()
        val lastLows = lowPivots.takeLast(2)
        if (lastLows.size == 2) {
            val a = lastLows[0]; val b = lastLows[1]
            if (low[b] < low[a] && rsiValues[b] > rsiValues[a]) events.add(DivergenceEvent(b, true, "Bull Div"))
        }
        val lastHighs = highPivots.takeLast(2)
        if (lastHighs.size == 2) {
            val a = lastHighs[0]; val b = lastHighs[1]
            if (high[b] > high[a] && rsiValues[b] < rsiValues[a]) events.add(DivergenceEvent(b, false, "Bear Div"))
        }
        return events.takeLast(6)
    }

    /** Technical confluence score; it is not a statistical win probability. */
    fun confidence(candles: List<MarketCandle>, settings: IndicatorSettings, side: String): Int {
        if (candles.size < 35) return 0
        val n = candles.size
        val close = DoubleArray(n) { candles[it].close }
        val volume = DoubleArray(n) { candles[it].volume.coerceAtLeast(0.0) }
        val r = rsi(close, settings.rsiLength).lastOrNull() ?: Double.NaN
        val fast = emaArr(close, settings.macdFast)
        val slow = emaArr(close, settings.macdSlow)
        val macd = DoubleArray(n) { if (fast[it].isFinite() && slow[it].isFinite()) fast[it] - slow[it] else Double.NaN }
        val signal = emaArr(macd, settings.macdSignal)
        val ema20 = emaArr(close, 20)
        val ema50 = emaArr(close, 50)
        val vAvg = volume.takeLast(20).average()
        val buy = side.equals("BUY", true)
        var score = 0
        if (ema20.last().isFinite() && ema50.last().isFinite() && ((buy && ema20.last() > ema50.last()) || (!buy && ema20.last() < ema50.last()))) score += 30
        if (macd.last().isFinite() && signal.last().isFinite() && ((buy && macd.last() > signal.last()) || (!buy && macd.last() < signal.last()))) score += 30
        if (r.isFinite() && ((buy && r in 45.0..75.0) || (!buy && r in 25.0..55.0))) score += 25
        if (vAvg > 0 && volume.last() >= vAvg) score += 15
        return score.coerceIn(0, 100)
    }

    // ---------- shared indicator helpers ----------
    fun atr(c: DoubleArray, h: DoubleArray, l: DoubleArray, len: Int): DoubleArray {
        val n = c.size
        val tr = DoubleArray(n)
        for (i in 0 until n) tr[i] = if (i == 0) h[i] - l[i]
        else max(h[i] - l[i], max(abs(h[i] - c[i - 1]), abs(l[i] - c[i - 1])))
        val out = DoubleArray(n) { Double.NaN }
        if (len <= 0 || n < len) return out
        var sum = 0.0
        for (i in 0 until len) sum += tr[i]
        var prev = sum / len
        out[len - 1] = prev
        for (i in len until n) { prev = (prev * (len - 1) + tr[i]) / len; out[i] = prev }
        return out
    }

    fun linreg(src: DoubleArray, len: Int): DoubleArray {
        val n = src.size
        val out = DoubleArray(n) { Double.NaN }
        if (len < 2) return src.copyOf()
        if (n < len) return out
        var sx = 0.0; var sxx = 0.0
        for (i in 0 until len) { sx += i; sxx += i.toDouble() * i }
        val denom = len * sxx - sx * sx
        for (i in len - 1 until n) {
            var sy = 0.0; var sxy = 0.0
            for (j in 0 until len) { val v = src[i - len + 1 + j]; sy += v; sxy += j * v }
            val slope = (len * sxy - sx * sy) / denom
            val intercept = (sy - slope * sx) / len
            out[i] = intercept + slope * (len - 1)
        }
        return out
    }

    fun smaSafe(v: DoubleArray, len: Int): DoubleArray {
        val n = v.size
        val out = DoubleArray(n) { Double.NaN }
        if (len <= 0) return out
        for (i in len - 1 until n) {
            var sum = 0.0; var bad = false
            for (j in i - len + 1..i) { if (!v[j].isFinite()) { bad = true; break }; sum += v[j] }
            if (!bad) out[i] = sum / len
        }
        return out
    }

    fun emaArr(v: DoubleArray, len: Int): DoubleArray {
        val n = v.size
        val out = DoubleArray(n) { Double.NaN }
        if (len <= 0) return out
        val k = 2.0 / (len + 1)
        var started = false
        var prev = 0.0
        for (i in 0 until n) {
            if (!v[i].isFinite()) continue
            prev = if (!started) { started = true; v[i] } else v[i] * k + prev * (1 - k)
            out[i] = prev
        }
        return out
    }

    fun rsi(c: DoubleArray, len: Int): DoubleArray {
        val n = c.size
        val out = DoubleArray(n) { Double.NaN }
        if (len <= 0 || n <= len) return out
        var g = 0.0; var ls = 0.0
        for (i in 1..len) { val d = c[i] - c[i - 1]; if (d > 0) g += d else ls -= d }
        var ag = g / len; var al = ls / len
        out[len] = if (al == 0.0) 100.0 else 100.0 - 100.0 / (1 + ag / al)
        for (i in len + 1 until n) {
            val d = c[i] - c[i - 1]
            ag = (ag * (len - 1) + max(d, 0.0)) / len
            al = (al * (len - 1) + max(-d, 0.0)) / len
            out[i] = if (al == 0.0) 100.0 else 100.0 - 100.0 / (1 + ag / al)
        }
        return out
    }

    /** Stochastic %K / %D for the chart's lower indicator pane. */
    fun stochastic(high: DoubleArray, low: DoubleArray, close: DoubleArray, length: Int, smoothK: Int, smoothD: Int): Pair<DoubleArray, DoubleArray> {
        val n = close.size
        val raw = DoubleArray(n) { Double.NaN }
        for (i in (length - 1).coerceAtLeast(0) until n) {
            val from = i - length + 1
            val hh = (from..i).maxOf { high[it] }
            val ll = (from..i).minOf { low[it] }
            raw[i] = if (hh > ll) (close[i] - ll) / (hh - ll) * 100.0 else 50.0
        }
        val k = smaSafe(raw, smoothK.coerceAtLeast(1))
        return k to smaSafe(k, smoothD.coerceAtLeast(1))
    }

    /** Market dashboard aligned with the Pine pane. */
    fun dashboard(closed: List<MarketCandle>, s: IndicatorSettings, pos: Int, trail: Double): String {
        val n = closed.size
        if (n < 30) return ""
        val c = DoubleArray(n) { closed[it].close }
        val h = DoubleArray(n) { closed[it].high }
        val l = DoubleArray(n) { closed[it].low }
        val v = DoubleArray(n) { closed[it].volume }
        val a = atr(c, h, l, 14)
        val vol = v.last()
        val vMa = smaSafe(v, 20).last()
        val rsiVal = rsi(c, s.rsiLength).last()
        val fast = emaArr(c, s.macdFast); val slow = emaArr(c, s.macdSlow)
        val macdLine = DoubleArray(n) { if (fast[it].isFinite() && slow[it].isFinite()) fast[it] - slow[it] else Double.NaN }
        val macdSig = emaArr(macdLine, s.macdSignal)
        val macdBias = macdLine.last().isFinite() && macdSig.last().isFinite() && macdLine.last() > macdSig.last()
        val hh = h.takeLast(20).maxOrNull() ?: h.last()
        val ll = l.takeLast(20).minOrNull() ?: l.last()
        val rangePct = (hh - ll) / max(ll, 1e-10) * 100
        val digits = guessDigits(c.last())
        return buildString {
            append("📊 وضعیت بازار\n")
            append("نوسان (رنج ۲۰ کندل): ").append(Formats.num(rangePct)).append("%\n")
            append("حجم: ").append(Formats.num(vol)).append(if (vol > vMa) " 🟢 بالای میانگین" else " 🔴 زیر میانگین").append("\n")
            append("MACD: ").append(if (macdBias) "🟢 صعودی" else "🔴 نزولی").append("\n")
            append("RSI(").append(s.rsiLength).append("): ").append(Formats.num(rsiVal)).append("\n")
            append("ATR(14): ").append(Formats.price(a.last(), digits)).append("\n")
            append("پوزیشن سیگنال: ").append(if (pos == 1) "LONG" else if (pos == -1) "SHORT" else "—").append("\n")
            if (trail.isFinite()) append("حد ضرر متحرک: ").append(Formats.price(trail, digits))
        }
    }

    fun guessDigits(p: Double): Int = when {
        p >= 1000 -> 2; p >= 10 -> 2; p >= 1 -> 4; p >= 0.01 -> 5; else -> 8
    }
}
