package com.alisadeghi.tradingpro

import android.content.Context
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Optional on-device spot automation.
 * BUY opens a managed long; SELL only closes an existing long and never creates a naked spot short.
 * The original stop-market remains on Nobitex; the $1 trigger starts a locally monitored trailing exit.
 */
object AutoTradeEngine {
    private val lock = Mutex()

    suspend fun handleSignal(context: Context, signal: SignalRecord): String = lock.withLock {
        if (!Prefs.autoTradingEnabled) return@withLock "معامله خودکار خاموش است؛ فقط سیگنال ذخیره شد."
        if (Prefs.signalScanSource != "NOBITEX") return@withLock block("برای معامله خودکار باید منبع اسکن روی نوبیتکس باشد.")
        if (!SecureSecrets.hasTradingCredential(context)) return@withLock block("API Token رسمی حساب نوبیتکس ثبت نشده است؛ معامله خودکار اجرا نشد.")
        if (signal.symbol.marketSymbol.isBlank() || !signal.symbol.quoteCurrency.equals("usdt", true)) {
            return@withLock block("معامله خودکار این نسخه فقط برای بازارهای نوبیتکس با مظنه USDT فعال است.")
        }

        val current = Prefs.autoPositions()
        if (signal.side.equals("SELL", true)) {
            val longPosition = current.firstOrNull { it.symbol == signal.symbol.name && it.side == "BUY" }
                ?: return@withLock block("سیگنال SELL دریافت شد، اما پوزیشن BUY مدیریت‌شده‌ای برای بستن وجود ندارد؛ فروش استقراضی اسپات انجام نمی‌شود.")
            val quote = runCatching { NobitexRepository.quote(signal.symbol).last }.getOrNull()
                ?: return@withLock block("قیمت برای بستن پوزیشن ${signal.symbol.name} دریافت نشد.")
            return@withLock closePosition(context, longPosition, quote, "خروج با سیگنال SELL")
        }

        if (!signal.side.equals("BUY", true)) return@withLock block("جهت سیگنال پشتیبانی نمی‌شود.")
        if (current.size >= Prefs.maxConcurrentPositions) {
            return@withLock block("حداکثر تعداد پوزیشن هم‌زمان (${Prefs.maxConcurrentPositions}) پر است.")
        }
        if (current.any { it.symbol == signal.symbol.name }) {
            return@withLock block("برای ${signal.symbol.name} پوزیشن مدیریت‌شده‌ای باز است؛ ورود تکراری انجام نشد.")
        }

        val quote = runCatching { NobitexRepository.quote(signal.symbol) }
            .getOrElse { return@withLock block("دریافت قیمت ورود ناموفق بود: ${it.message}") }
        val entryReference = quote.ask.takeIf { it.isFinite() && it > 0.0 }
            ?: quote.last.takeIf { it.isFinite() && it > 0.0 }
            ?: return@withLock block("قیمت معتبر برای ورود پیدا نشد.")
        val capital = Prefs.autoTradeCapitalUsdt
        if (capital < 11.0) return@withLock block("حداقل ارزش سفارش تتری نوبیتکس ۱۱ USDT است؛ سرمایه هر معامله را حداقل ۱۱ بگذارید.")
        val requestedQty = capital / entryReference
        val clientId = "AS${System.currentTimeMillis()}${signal.id.hashCode().toUInt().toString(16)}".take(32)
        val entry = runCatching {
            NobitexRepository.placeAutoMarketEntry(
                context, "buy", signal.symbol.baseCurrency, "usdt", requestedQty, entryReference, clientId
            )
        }.getOrElse { return@withLock block("سفارش ورود ارسال نشد: ${it.message}") }

        if (entry.filledAmount <= 0.0) {
            if (entry.unmatchedAmount > 0.0) runCatching { NobitexRepository.cancelAutoOrder(context, entry.orderId) }
            return@withLock block("سفارش Market شناسه ${entry.orderId} گرفت اما پر نشد؛ پوزیشن و حدضرر ساخته نشد.")
        }

        // Cancel any unfilled remainder, then refresh the final matched quantity before placing protection.
        var finalFilled = entry.filledAmount
        var finalAverage = entry.averagePrice
        if (entry.unmatchedAmount > 0.0) {
            val canceled = runCatching { NobitexRepository.cancelAutoOrder(context, entry.orderId) }
            if (canceled.isFailure) {
                return@withLock block("ورود بخشی از سفارش انجام شد اما لغو بخش انجام‌نشده ناموفق بود. برای جلوگیری از محاسبه نادرست مقدار، حدضرر ثبت نشد؛ فوراً سفارش ${entry.orderId} را در نوبیتکس بررسی کنید.")
            }
            runCatching { NobitexRepository.autoOrderStatus(context, entry.orderId) }
                .getOrNull()?.optJSONObject("order")?.let { latest ->
                    finalFilled = latest.optString("matchedAmount", finalFilled.toString()).toDoubleOrNull() ?: finalFilled
                    finalAverage = latest.optString("averagePrice", finalAverage.toString()).toDoubleOrNull() ?: finalAverage
                }
        }
        if (finalFilled <= 0.0) return@withLock block("بعد از نهایی‌شدن سفارش، مقدار پرشده صفر گزارش شد؛ پوزیشن ساخته نشد.")
        val actualEntry = finalAverage.takeIf { it.isFinite() && it > 0.0 } ?: entryReference
        val tick = 10.0.pow(-signal.symbol.digits.coerceIn(0, 10))
        val hardStop = signal.stopLoss.takeIf { it.isFinite() && it > 0.0 && it < actualEntry }
            ?: (actualEntry - max(tick * 3.0, actualEntry * 0.002))
        val stopOrder = runCatching {
            NobitexRepository.placeAutoStopMarket(
                context, "sell", signal.symbol.baseCurrency, "usdt", finalFilled,
                hardStop, "ASSTOP${entry.orderId}".take(32)
            )
        }
        if (stopOrder.isFailure) {
            val emergency = runCatching {
                NobitexRepository.closeAutoPosition(
                    context, "sell", signal.symbol.baseCurrency, "usdt", finalFilled,
                    actualEntry, "ASEXIT${entry.orderId}".take(32)
                )
            }
            val message = if (emergency.isSuccess) {
                "ورود انجام شد ولی ثبت حدضرر ناموفق بود؛ تلاش اضطراری برای بستن موقعیت ارسال شد. پاسخ را در تاریخچه سفارش‌های نوبیتکس بررسی کنید."
            } else {
                "هشدار جدی: ورود انجام شد اما حدضرر و بستن اضطراری ناموفق بود. فوراً وضعیت دارایی را در نوبیتکس بررسی و دستی مدیریت کنید. خطا: ${stopOrder.exceptionOrNull()?.message}"
            }
            return@withLock block(message)
        }

        val position = ManagedAutoPosition(
            id = entry.orderId.toString(), symbol = signal.symbol.name,
            base = signal.symbol.baseCurrency, quote = "usdt", side = "BUY",
            quantity = finalFilled, entry = actualEntry, stopPrice = hardStop,
            stopOrderId = stopOrder.getOrThrow(), bestPrice = actualEntry,
            trailingActive = false, openedAt = System.currentTimeMillis(), signalId = signal.id,
            trailingStopPrice = hardStop
        )
        Prefs.saveAutoPositions(current + position)
        val status = "ورود خودکار BUY ${signal.symbol.name} انجام شد؛ مقدار ${Formats.num(finalFilled, 8)}، ورود ${Formats.price(actualEntry, signal.symbol.digits)}، حدضرر صرافی ${Formats.price(hardStop, signal.symbol.digits)}. با سود ناخالص ${Prefs.autoTakeProfitUsd} USDT، تریلینگ محلی فعال می‌شود."
        Prefs.autoTradeStatus = status
        status
    }

    /** Called by the foreground service. The exchange stop stays active as a hard fallback. */
    suspend fun monitorPositions(context: Context) = lock.withLock {
        // Turning off new entries must not stop management of positions already opened by this app.
        if (!SecureSecrets.hasTradingCredential(context)) return@withLock
        var positions = Prefs.autoPositions()
        if (positions.isEmpty()) return@withLock
        for (original in positions.toList()) {
            val symbol = SymbolInfo(
                name = original.symbol, description = original.symbol, type = "Crypto", exchange = "NOBITEX",
                digits = IndicatorEngine.guessDigits(original.entry), active = true,
                baseCurrency = original.base, quoteCurrency = original.quote,
                marketSymbol = original.base.uppercase() + original.quote.uppercase()
            )
            val price = runCatching { NobitexRepository.quote(symbol).last }.getOrNull()
                ?.takeIf { it.isFinite() && it > 0.0 } ?: continue
            val orderState = runCatching { NobitexRepository.autoOrderStatus(context, original.stopOrderId) }
                .getOrNull()?.optJSONObject("order")
            if (orderState == null) {
                // Do not place a second sell while the exchange stop status is unknown.
                Prefs.autoTradeStatus = "وضعیت حدضرر ${original.symbol} از نوبیتکس دریافت نشد؛ برای جلوگیری از فروش مضاعف، خروج خودکار موقتاً متوقف شد. اتصال و سفارش را بررسی کنید."
                continue
            }
            val orderStatus = orderState.optString("status", "").uppercase()
            if (orderStatus == "DONE") {
                positions = positions.filterNot { it.id == original.id }
                Prefs.saveAutoPositions(positions)
                Prefs.autoTradeStatus = "حدضرر صرافی برای ${original.symbol} اجرا شد؛ پوزیشن بسته شد."
                continue
            }
            val matchedStop = orderState.optString("matchedAmount", "0").toDoubleOrNull() ?: 0.0
            // Nobitex creates stop_market orders as INACTIVE until stopPrice is reached.
            // INACTIVE is therefore a normal waiting state, not a canceled order.
            if (orderStatus == "CANCELED" || orderStatus == "CANCELLED") {
                val remaining = (original.quantity - matchedStop).coerceAtLeast(0.0)
                if (remaining <= original.quantity * 0.001) {
                    positions = positions.filterNot { it.id == original.id }
                    Prefs.saveAutoPositions(positions)
                    Prefs.autoTradeStatus = "سفارش حفاظتی ${original.symbol} پر شد؛ پوزیشن بسته شد."
                    continue
                }
                val replacementStop = runCatching {
                    NobitexRepository.placeAutoStopMarket(
                        context, "sell", original.base, original.quote, remaining,
                        original.stopPrice, "ASREPAIR${original.id}${System.currentTimeMillis()}".take(32)
                    )
                }
                if (replacementStop.isFailure) {
                    Prefs.autoTradeStatus = "هشدار: سفارش حفاظتی ${original.symbol} لغو/غیرفعال شده و ثبت حدضرر جایگزین ناموفق بود. فوراً حساب را بررسی کنید."
                    continue
                }
                val repaired = original.copy(quantity = remaining, stopOrderId = replacementStop.getOrThrow())
                positions = positions.map { if (it.id == original.id) repaired else it }
                Prefs.saveAutoPositions(positions)
                Prefs.autoTradeStatus = "حدضرر حفاظتی ${original.symbol} دوباره برای مقدار باقیمانده ثبت شد."
                continue
            }
            if (orderStatus !in setOf("INACTIVE", "ACTIVE", "OPEN", "PARTIALLY_FILLED")) {
                Prefs.autoTradeStatus = "وضعیت غیرمنتظره حدضرر ${original.symbol}: $orderStatus؛ برای جلوگیری از سفارش تکراری، معامله خودکار روی این پوزیشن متوقف شد."
                continue
            }

            val grossPnl = (price - original.entry) * original.quantity
            val newBest = max(original.bestPrice, price)
            var updated = original.copy(bestPrice = newBest)
            if (!updated.trailingActive && grossPnl >= Prefs.autoTakeProfitUsd) {
                val distancePerUnit = Prefs.autoTrailingDistanceUsd / updated.quantity
                val trail = max(updated.stopPrice, newBest - distancePerUnit)
                updated = updated.copy(trailingActive = true, trailingStopPrice = trail)
                Prefs.autoTradeStatus = "سود ${Formats.num(grossPnl, 2)} USDT در ${updated.symbol}؛ تریلینگ فعال شد."
            } else if (updated.trailingActive) {
                val distancePerUnit = Prefs.autoTrailingDistanceUsd / updated.quantity
                val nextTrail = max(updated.trailingStopPrice, newBest - distancePerUnit)
                updated = updated.copy(trailingStopPrice = nextTrail)
            }
            Prefs.saveAutoPositions(positions.map { if (it.id == updated.id) updated else it })

            // The local trailing exit is monitored by this foreground service; the exchange stop remains the fallback.
            if (updated.trailingActive && price <= updated.trailingStopPrice) {
                val result = closePosition(context, updated, price, "تریلینگ استاپ پس از رسیدن به سود هدف")
                Prefs.autoTradeStatus = result
                positions = Prefs.autoPositions()
            }
        }
    }

    private suspend fun closePosition(
        context: Context, position: ManagedAutoPosition, price: Double, reason: String
    ): String {
        // First check whether the exchange hard stop already executed.
        val before = runCatching { NobitexRepository.autoOrderStatus(context, position.stopOrderId) }
            .getOrNull()?.optJSONObject("order")
            ?: return block("وضعیت حدضرر ${position.symbol} از نوبیتکس مشخص نیست؛ برای جلوگیری از فروش تکراری، خروج ارسال نشد.")
        val stateBefore = before.optString("status", "").uppercase()
        if (stateBefore == "DONE") {
            Prefs.saveAutoPositions(Prefs.autoPositions().filterNot { it.id == position.id })
            return "پوزیشن ${position.symbol} قبلاً توسط حدضرر صرافی بسته شده بود."
        }
        val canceled = runCatching { NobitexRepository.cancelAutoOrder(context, position.stopOrderId) }
        if (canceled.isFailure) return block("لغو سفارش حفاظتی ${position.symbol} ناموفق بود؛ خروج دستی ارسال نشد تا فروش تکراری رخ ندهد.")
        val after = runCatching { NobitexRepository.autoOrderStatus(context, position.stopOrderId) }
            .getOrNull()?.optJSONObject("order")
        val stateAfter = after?.optString("status", "")?.uppercase().orEmpty()
        if (stateAfter == "DONE") {
            Prefs.saveAutoPositions(Prefs.autoPositions().filterNot { it.id == position.id })
            return "حدضرر صرافی هم‌زمان اجرا شد؛ سفارش خروج دوم ارسال نشد."
        }
        if (stateAfter != "CANCELED" && stateAfter != "CANCELLED") {
            // Never send a second sell or replacement stop when cancellation/remaining size is uncertain.
            return block("وضعیت سفارش حفاظتی ${position.symbol} قطعی نیست ($stateAfter)؛ برای جلوگیری از فروش مضاعف سفارش خروج ارسال نشد. وضعیت سفارش و دارایی را در نوبیتکس بررسی کنید.")
        }
        val matchedByStop = after?.optString("matchedAmount", "0")?.toDoubleOrNull() ?: 0.0
        val quantityBeforeExit = (position.quantity - matchedByStop).coerceAtLeast(0.0)
        if (quantityBeforeExit <= position.quantity * 0.001) {
            Prefs.saveAutoPositions(Prefs.autoPositions().filterNot { it.id == position.id })
            return "سفارش حدضرر در زمان لغو پر شد؛ پوزیشن ${position.symbol} بسته شد."
        }
        val exit = runCatching {
            NobitexRepository.closeAutoPosition(
                context, "sell", position.base, position.quote, quantityBeforeExit,
                price, "ASEXIT${position.id}${System.currentTimeMillis()}".take(32)
            )
        }
        if (exit.isFailure) {
            // Recreate the exchange stop only for the confirmed remaining quantity.
            val recreated = runCatching {
                NobitexRepository.placeAutoStopMarket(
                    context, "sell", position.base, position.quote, quantityBeforeExit,
                    position.stopPrice, "ASRESTOP${position.id}${System.currentTimeMillis()}".take(32)
                )
            }
            if (recreated.isSuccess) {
                Prefs.saveAutoPositions(Prefs.autoPositions().map {
                    if (it.id == position.id) it.copy(quantity = quantityBeforeExit, stopOrderId = recreated.getOrThrow()) else it
                })
            }
            return block("خروج مارکت ${position.symbol} ناموفق بود؛ ${if (recreated.isSuccess) "حدضرر صرافی برای مقدار باقیمانده دوباره ثبت شد" else "ثبت دوباره حدضرر هم ناموفق بود؛ فوراً حساب را بررسی کنید"}. ${exit.exceptionOrNull()?.message}")
        }
        val order = exit.getOrThrow().optJSONObject("order")
        val filled = order?.optString("matchedAmount", "0")?.toDoubleOrNull() ?: 0.0
        val remain = (quantityBeforeExit - filled).coerceAtLeast(0.0)
        if (remain <= quantityBeforeExit * 0.001) {
            Prefs.saveAutoPositions(Prefs.autoPositions().filterNot { it.id == position.id })
            return "$reason: پوزیشن ${position.symbol} با سفارش مارکت ارسال شد؛ مقدار پرشده ${Formats.num(filled, 8)}."
        }
        val newStop = runCatching {
            NobitexRepository.placeAutoStopMarket(
                context, "sell", position.base, position.quote, remain,
                position.stopPrice, "ASPARTSTOP${position.id}".take(32)
            )
        }
        if (newStop.isSuccess) {
            Prefs.saveAutoPositions(Prefs.autoPositions().map {
                if (it.id == position.id) it.copy(quantity = remain, stopOrderId = newStop.getOrThrow()) else it
            })
            return block("خروج جزئی ${position.symbol} انجام شد؛ مقدار باقیمانده با حدضرر جدید پوشش داده شد.")
        }
        return block("خروج جزئی ${position.symbol} بود و حدضرر مجدد برای مقدار باقیمانده ثبت نشد. فوراً حساب را بررسی کنید.")
    }

    private fun block(message: String): String {
        Prefs.autoTradeStatus = message
        return message
    }
}
