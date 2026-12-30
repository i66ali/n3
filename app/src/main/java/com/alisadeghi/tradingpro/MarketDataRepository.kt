package com.alisadeghi.tradingpro

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** مسیر یکپارچه دریافت نماد، قیمت و کندل بر اساس منبع انتخاب‌شده در تنظیمات. */
object MarketDataRepository {
    data class Quote(val bid: Double, val ask: Double, val last: Double, val timestamp: Long)

    suspend fun symbols(context: Context): List<SymbolInfo> = withContext(Dispatchers.IO) {
        if (Prefs.marketDataSource == "NOBITEX") {
            NobitexRepository.markets()
                .filter { !it.isClosed && it.symbol.active }
                .map { it.symbol }
                .sortedBy { it.name }
        } else {
            SymbolRepository.all(context)
        }
    }

    suspend fun quote(symbol: SymbolInfo): Quote = quoteFrom(Prefs.marketDataSource, symbol)

    suspend fun quoteFrom(source: String, symbol: SymbolInfo): Quote = withContext(Dispatchers.IO) {
        if (source == "NOBITEX") {
            require(symbol.marketSymbol.isNotBlank()) { "این نماد شناسه بازار نوبیتکس ندارد؛ از فهرست نمادهای نوبیتکس انتخاب کنید." }
            val q = NobitexRepository.quote(symbol)
            Quote(q.bid, q.ask, q.last, q.timestamp)
        } else {
            val q = BiquoteRepository.quote(symbol.name)
            val last = when {
                q.bid.isFinite() && q.ask.isFinite() -> (q.bid + q.ask) / 2.0
                q.bid.isFinite() -> q.bid
                else -> q.ask
            }
            Quote(q.bid, q.ask, last, q.ts)
        }
    }

    suspend fun ohlc(symbol: SymbolInfo, interval: String, limit: Int = 400): List<MarketCandle> =
        ohlcFrom(Prefs.marketDataSource, symbol, interval, limit)

    suspend fun ohlcFrom(source: String, symbol: SymbolInfo, interval: String, limit: Int = 400): List<MarketCandle> {
        val raw = if (source == "NOBITEX") {
            require(symbol.marketSymbol.isNotBlank()) { "این نماد شناسه بازار نوبیتکس ندارد؛ از فهرست نمادهای نوبیتکس انتخاب کنید." }
            NobitexRepository.ohlc(symbol, interval, limit)
        } else BiquoteRepository.ohlc(symbol.name, interval, limit)
        return raw.filter { candle ->
            candle.time > 0L && candle.open.isFinite() && candle.high.isFinite() &&
                candle.low.isFinite() && candle.close.isFinite() && candle.volume.isFinite() &&
                candle.open > 0.0 && candle.high > 0.0 && candle.low > 0.0 && candle.close > 0.0 &&
                candle.high >= maxOf(candle.open, candle.close, candle.low) &&
                candle.low <= minOf(candle.open, candle.close, candle.high) && candle.volume >= 0.0
        }.distinctBy { it.time }.sortedBy { it.time }
    }
}
