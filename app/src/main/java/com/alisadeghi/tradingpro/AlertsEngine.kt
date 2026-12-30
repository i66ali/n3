package com.alisadeghi.tradingpro

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/** نتیجه تشخیصی یک دور اسکن؛ تعداد خطاها و دلیل صفر بودن سیگنال قابل مشاهده است. */
data class SignalScanReport(
    val source: String,
    val quoteCurrency: String,
    val timeframes: List<String>,
    val marketCount: Int,
    val requests: Int,
    val completed: Int,
    val candlesReady: Int,
    val insufficientCandles: Int,
    val dataErrors: Int,
    val signalCandidates: Int,
    val rejectedByConfidence: Int,
    val newSignals: Int,
    val duplicateSignals: Int,
    val sampleErrors: List<String>
) {
    fun summaryFa(): String = buildString {
        append("منبع اسکن: ").append(if (source == "NOBITEX") "نوبیتکس" else "Biquote").append("\n")
        append("بازارها: ").append(marketCount).append(" × ").append(timeframes.joinToString(", ")).append("\n")
        if (source == "NOBITEX") append("ارز مظنه: ").append(quoteCurrency.uppercase()).append(" · رتبه‌بندی با ارزش معاملات ۲۴ساعته\n")
        else append("رتبه‌بندی Biquote بر اساس دامنه حرکت روزانه است؛ این فید حجم واقعی معاملات را ارائه نمی‌کند.\n")
        append("درخواست‌های تکمیل‌شده: ").append(completed).append("/").append(requests).append("\n")
        append("نمادهای دارای کندل معتبر: ").append(candlesReady).append(" · کندل ناکافی: ").append(insufficientCandles).append("\n")
        append("خطاهای دریافت/محاسبه: ").append(dataErrors).append("\n")
        append("کراس‌های UT Bot در ۳ کندل بسته اخیر: ").append(signalCandidates).append("\n")
        append("ردشده به‌علت اطمینان کمتر از ").append(Prefs.minSignalConfidence).append("٪: ").append(rejectedByConfidence).append("\n")
        append("سیگنال جدید: ").append(newSignals).append(" · تکراری: ").append(duplicateSignals)
        if (sampleErrors.isNotEmpty()) append("\nنمونه خطا: ").append(sampleErrors.take(3).joinToString(" | "))
        if (Prefs.autoTradingEnabled) append("\nمعامله خودکار: ").append(Prefs.autoTradeStatus.ifBlank { "فعال؛ منتظر سیگنال معتبر" })
    }
}

private data class SymbolScanOutcome(
    val candlesReady: Boolean = false,
    val insufficientCandles: Boolean = false,
    val error: String? = null,
    val candidate: Boolean = false,
    val confidenceRejected: Boolean = false,
    val newSignal: Boolean = false,
    val duplicate: Boolean = false
)

/**
 * Scans an explicit provider universe (never the watchlist). Nobitex = top turnover markets;
 * Biquote = top movers/most-active crypto instruments. Each chosen timeframe runs independently.
 */
object AlertsEngine {
    private val scanMutex = Mutex()
    private val allowedTimeframes = setOf("1m", "5m", "15m", "30m", "1h", "4h", "1d")

    private suspend fun scanSymbol(
        context: Context,
        symbol: SymbolInfo,
        source: String,
        tf: String,
        settings: IndicatorSettings
    ): SymbolScanOutcome {
        val candles = try {
            if (source == "NOBITEX") {
                if (symbol.marketSymbol.isBlank()) return SymbolScanOutcome(error = "${symbol.name}: نماد در فهرست بازار نوبیتکس شناسه ندارد.")
                NobitexRepository.ohlc(symbol, tf, 300)
            } else {
                BiquoteRepository.ohlc(symbol.name, tf, 300)
            }
        } catch (e: Exception) {
            return SymbolScanOutcome(error = "${symbol.name} $tf: ${e.message ?: e.javaClass.simpleName}")
        }
        val closed = candles.asSequence().filterNot { it.isOpen }
            .distinctBy { it.time }.sortedBy { it.time }.toList()
        if (closed.size < 60) return SymbolScanOutcome(
            insufficientCandles = true,
            error = if (candles.isEmpty()) "${symbol.name} $tf: پاسخ کندل خالی بود." else null
        )
        val result = try {
            IndicatorEngine.compute(closed, settings)
        } catch (e: Exception) {
            return SymbolScanOutcome(error = "محاسبه ${symbol.name} $tf: ${e.message ?: e.javaClass.simpleName}")
        }

        // The signal candle must be CLOSED. Keep the last three closed bars to cover delayed polling.
        val recentFrom = (closed.lastIndex - 2).coerceAtLeast(1)
        val buyIndex = result.lastBuyBar?.takeIf { it in recentFrom..closed.lastIndex } ?: -1
        val sellIndex = result.lastSellBar?.takeIf { it in recentFrom..closed.lastIndex } ?: -1
        val candidateIndex = max(buyIndex, sellIndex)
        if (candidateIndex < recentFrom) return SymbolScanOutcome(candlesReady = true)
        val side = if (buyIndex > sellIndex) "BUY" else if (sellIndex > buyIndex) "SELL" else return SymbolScanOutcome(candlesReady = true)
        val signalCandles = closed.take(candidateIndex + 1)
        val signalResult = if (candidateIndex == closed.lastIndex) result else try {
            IndicatorEngine.compute(signalCandles, settings)
        } catch (e: Exception) {
            return SymbolScanOutcome(candlesReady = true, error = "محاسبه کندل سیگنال ${symbol.name} $tf ناموفق بود.")
        }
        val confidence = IndicatorEngine.confidence(signalCandles, settings, side)
        if (confidence < Prefs.minSignalConfidence) {
            return SymbolScanOutcome(candlesReady = true, candidate = true, confidenceRejected = true)
        }
        val saved = fire(context, symbol, source, tf, side, signalCandles, symbol.digits, confidence, signalResult)
        return SymbolScanOutcome(candlesReady = true, candidate = true, newSignal = saved, duplicate = !saved)
    }

    /** Scan 100 markets from the user-selected provider for all selected timeframes. */
    suspend fun scanTopMarkets(
        context: Context,
        quoteCurrency: String = Prefs.scannerQuoteCurrency,
        tfs: List<String> = Prefs.selectedSignalTimeframes(),
        settings: IndicatorSettings = Prefs.indicator,
        source: String = Prefs.signalScanSource
    ): SignalScanReport = scanMutex.withLock {
        val provider = if (source == "NOBITEX") "NOBITEX" else "BIQUOTE"
        val selectedTimeframes = tfs.distinct().filter { it in allowedTimeframes }
            .ifEmpty { Prefs.selectedSignalTimeframes().filter { it in allowedTimeframes } }
        require(selectedTimeframes.isNotEmpty()) { "حداقل یک تایم‌فریم اسکن باید انتخاب شود." }

        val universe = if (provider == "NOBITEX") {
            NobitexRepository.scanByVolume(quoteCurrency, 100, true).map { it.symbol }
        } else {
            BiquoteRepository.mostActiveSymbols("Crypto", 100)
        }
        if (universe.isEmpty()) error("از منبع ${if (provider == "NOBITEX") "نوبیتکس" else "Biquote"} هیچ نماد فعالی دریافت نشد.")

        val requests = universe.size * selectedTimeframes.size
        val semaphore = Semaphore(permits = 3)
        val outcomes = coroutineScope {
            universe.flatMap { symbol ->
                selectedTimeframes.map { timeframe ->
                    async(Dispatchers.IO) {
                        semaphore.withPermit {
                            runCatching { scanSymbol(context, symbol, provider, timeframe, settings) }
                                .getOrElse { SymbolScanOutcome(error = "${symbol.name} $timeframe: ${it.message ?: it.javaClass.simpleName}") }
                        }
                    }
                }
            }.awaitAll()
        }
        val report = SignalScanReport(
            source = provider,
            quoteCurrency = if (provider == "NOBITEX") quoteCurrency else "—",
            timeframes = selectedTimeframes,
            marketCount = universe.size,
            requests = requests,
            completed = outcomes.size,
            candlesReady = outcomes.count { it.candlesReady },
            insufficientCandles = outcomes.count { it.insufficientCandles },
            dataErrors = outcomes.count { it.error != null },
            signalCandidates = outcomes.count { it.candidate },
            rejectedByConfidence = outcomes.count { it.confidenceRejected },
            newSignals = outcomes.count { it.newSignal },
            duplicateSignals = outcomes.count { it.duplicate },
            sampleErrors = outcomes.mapNotNull { it.error }.distinct().take(5)
        )
        Prefs.lastScanSummary = report.summaryFa()
        Prefs.lastScanAt = System.currentTimeMillis()
        report
    }

    private suspend fun fire(
        context: Context,
        symbol: SymbolInfo,
        source: String,
        tf: String,
        side: String,
        candles: List<MarketCandle>,
        digits: Int,
        confidence: Int,
        result: IndicatorResult
    ): Boolean {
        val signalCandle = candles.last()
        val key = "${symbol.name}|$tf|${signalCandle.time}|$side"
        if (!Prefs.claim(key)) return false

        // Entry is the first available quote AFTER the signal candle has fully closed.
        val entry = runCatching { MarketDataRepository.quoteFrom(source, symbol).last }
            .getOrNull()?.takeIf { it.isFinite() && it > 0.0 } ?: signalCandle.close
        val tick = 10.0.pow(-digits.coerceIn(0, 10))
        val previous = candles.getOrNull(candles.lastIndex - 1) ?: signalCandle
        val stop = if (side == "BUY") min(previous.low, entry - tick) - tick
            else max(previous.high, entry + tick) + tick
        val risk = abs(entry - stop).coerceAtLeast(tick)
        val structureTarget = nearestStructureTarget(candles, result, side, entry)
        val target = structureTarget ?: if (side == "BUY") entry + 2.0 * risk else entry - 2.0 * risk
        val validTarget = if (side == "BUY") max(target, entry + tick) else min(target, entry - tick)

        val record = SignalRecord(
            id = key, symbol = symbol, timeframe = tf, side = side,
            entry = entry, stopLoss = stop, takeProfit = validTarget,
            confidence = confidence, candleTime = signalCandle.time
        )
        Prefs.saveSignal(record)
        if (Prefs.alertsEnabled) SignalNotifications.notifySignal(context, record)
        val d = if (digits > 0) digits else IndicatorEngine.guessDigits(entry)
        val telegram = "${if (side == "BUY") "▲" else "▼"} $side ${symbol.name} $tf" +
            " | Entry: ${Formats.price(entry, d)} | SL: ${Formats.price(stop, d)}" +
            " | TP: ${Formats.price(validTarget, d)} | امتیاز فنی: $confidence%"
        if (Prefs.telegramToken.isNotBlank() && Prefs.telegramChat.isNotBlank())
            SignalNotifications.sendTelegram(Prefs.telegramToken, Prefs.telegramChat, telegram)
        val stamp = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US)
            .format(java.util.Date(signalCandle.time))
        Prefs.addHistory(context, "$stamp | ${symbol.name} | $tf | $side | " +
            "Entry ${Formats.price(entry, d)} | SL ${Formats.price(stop, d)} | TP ${Formats.price(validTarget, d)} | $confidence%")

        if (Prefs.autoTradingEnabled) {
            if (source == "NOBITEX") runCatching { AutoTradeEngine.handleSignal(context, record) }
                .onFailure { Prefs.autoTradeStatus = "خطای معامله خودکار: ${it.message ?: it.javaClass.simpleName}" }
            else Prefs.autoTradeStatus = "سیگنال Biquote ثبت شد؛ معامله خودکار فقط روی منبع نوبیتکس با API Token فعال است."
        }
        return true
    }

    /** BUY selects nearest resistance above entry; SELL selects nearest support below entry. */
    private fun nearestStructureTarget(
        candles: List<MarketCandle>, result: IndicatorResult, side: String, entry: Double
    ): Double? {
        val candidates = mutableListOf<Double>()
        result.srLevels.forEach { (label, price) ->
            if (side == "BUY" && label.startsWith("R") && price > entry) candidates += price
            if (side == "SELL" && label.startsWith("S") && price < entry) candidates += price
        }
        val from = (candles.size - 120).coerceAtLeast(2)
        for (i in from until candles.size - 2) {
            val candle = candles[i]
            val isPivotHigh = candle.high >= candles[i - 1].high && candle.high >= candles[i - 2].high &&
                candle.high >= candles[i + 1].high && candle.high >= candles[i + 2].high
            val isPivotLow = candle.low <= candles[i - 1].low && candle.low <= candles[i - 2].low &&
                candle.low <= candles[i + 1].low && candle.low <= candles[i + 2].low
            if (side == "BUY" && isPivotHigh && candle.high > entry) candidates += candle.high
            if (side == "SELL" && isPivotLow && candle.low < entry) candidates += candle.low
        }
        return if (candidates.isEmpty()) null else if (side == "BUY") candidates.minOrNull() else candidates.maxOrNull()
    }
}
