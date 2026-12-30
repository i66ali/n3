package com.alisadeghi.tradingpro

import android.content.Context
import android.content.SharedPreferences

object Prefs {
    private lateinit var sp: SharedPreferences

    fun init(c: Context) {
        if (!::sp.isInitialized) sp = c.getSharedPreferences("tradingpro", Context.MODE_PRIVATE)
    }

    private fun check() {
        if (!::sp.isInitialized) throw IllegalStateException("Prefs.init not called")
    }

    var alertsEnabled: Boolean
        get() = sp.getBoolean("alerts", false)
        set(v) = sp.edit().putBoolean("alerts", v).apply()

    var serviceEnabled: Boolean
        get() = sp.getBoolean("service", false)
        set(v) = sp.edit().putBoolean("service", v).apply()

    var pollSeconds: Int
        get() = sp.getInt("poll", 60)
        set(v) = sp.edit().putInt("poll", v.coerceIn(20, 600)).apply()

    var telegramToken: String
        get() = sp.getString("tg_token", "") ?: ""
        set(v) = sp.edit().putString("tg_token", v.trim()).apply()

    var telegramChat: String
        get() = sp.getString("tg_chat", "") ?: ""
        set(v) = sp.edit().putString("tg_chat", v.trim()).apply()

    var watchlist: Set<String>
        get() = sp.getStringSet("watch", null)?.toSet()
            ?: setOf("EURUSD", "GBPUSD", "XAUUSD", "BTCUSD", "ETHUSD")
        set(v) = sp.edit().putStringSet("watch", v).apply()

    fun addWatch(name: String) { watchlist = watchlist + name }
    fun removeWatch(name: String) { watchlist = watchlist - name }
    fun isWatched(name: String): Boolean = watchlist.contains(name)



    /** منبع داده‌ی بازار؛ BIQUOTE منبع قبلی و NOBITEX صرافی نوبیتکس است. */
    var marketDataSource: String
        get() = sp.getString("market_data_source", "BIQUOTE") ?: "BIQUOTE"
        set(v) = sp.edit().putString("market_data_source", if (v == "NOBITEX") "NOBITEX" else "BIQUOTE").apply()


    /** بازار مظنه‌ای که اسکنر ۱۰۰ نماد برتر و موتور سیگنال از آن استفاده می‌کنند. */
    var scannerQuoteCurrency: String
        get() = sp.getString("scanner_quote_currency", "usdt") ?: "usdt"
        set(v) = sp.edit().putString("scanner_quote_currency", if (v == "rls") "rls" else "usdt").apply()

    /** منبع مستقل موتور اسکن؛ پیش‌فرض BIQUOTE تا اتصال به نوبیتکس فقط با انتخاب کاربر انجام شود. */
    var signalScanSource: String
        get() = sp.getString("signal_scan_source", "BIQUOTE") ?: "BIQUOTE"
        set(v) = sp.edit().putString("signal_scan_source", if (v == "NOBITEX") "NOBITEX" else "BIQUOTE").apply()

    /** معامله خودکار خاموش است مگر کاربر صریحاً آن را روشن کند. */
    var autoTradingEnabled: Boolean
        get() = sp.getBoolean("auto_trading_enabled", false)
        set(v) = sp.edit().putBoolean("auto_trading_enabled", v).apply()

    var maxConcurrentPositions: Int
        get() = sp.getInt("auto_max_positions", 2).coerceIn(1, 20)
        set(v) = sp.edit().putInt("auto_max_positions", v.coerceIn(1, 20)).apply()

    /** سرمایه هر معامله بر حسب USDT؛ فقط برای بازارهای مظنه USDT مصرف می‌شود. */
    var autoTradeCapitalUsdt: Double
        get() = sp.getString("auto_capital_usdt", "20")?.toDoubleOrNull()?.coerceIn(11.0, 100000.0) ?: 20.0
        set(v) = sp.edit().putString("auto_capital_usdt", v.coerceIn(11.0, 100000.0).toString()).apply()

    /** سود نقدی هدف؛ رسیدن به آن، trailing stop محلی را فعال می‌کند و پوزیشن را فوراً نمی‌بندد. */
    var autoTakeProfitUsd: Double
        get() = sp.getString("auto_take_profit_usd", "1")?.toDoubleOrNull()?.coerceIn(0.1, 100000.0) ?: 1.0
        set(v) = sp.edit().putString("auto_take_profit_usd", v.coerceIn(0.1, 100000.0).toString()).apply()

    var autoTrailingDistanceUsd: Double
        get() = sp.getString("auto_trailing_distance_usd", "0.25")?.toDoubleOrNull()?.coerceIn(0.05, 10000.0) ?: 0.25
        set(v) = sp.edit().putString("auto_trailing_distance_usd", v.coerceIn(0.05, 10000.0).toString()).apply()

    var autoTradeStatus: String
        get() = sp.getString("auto_trade_status", "") ?: ""
        set(v) = sp.edit().putString("auto_trade_status", v.take(1500)).apply()

    fun saveAutoPositions(items: List<ManagedAutoPosition>) {
        val arr = org.json.JSONArray()
        items.take(100).forEach { p ->
            arr.put(org.json.JSONObject().put("id", p.id).put("symbol", p.symbol)
                .put("base", p.base).put("quote", p.quote).put("side", p.side)
                .put("quantity", p.quantity).put("entry", p.entry).put("stop", p.stopPrice)
                .put("stopOrder", p.stopOrderId).put("best", p.bestPrice)
                .put("trailing", p.trailingActive).put("opened", p.openedAt)
                .put("signalId", p.signalId).put("trailingStop", p.trailingStopPrice))
        }
        sp.edit().putString("auto_positions", arr.toString()).apply()
    }

    fun autoPositions(): List<ManagedAutoPosition> = runCatching {
        val arr = org.json.JSONArray(sp.getString("auto_positions", "[]") ?: "[]")
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            ManagedAutoPosition(
                id = o.optString("id"), symbol = o.optString("symbol"), base = o.optString("base"),
                quote = o.optString("quote"), side = o.optString("side"),
                quantity = o.optDouble("quantity"), entry = o.optDouble("entry"),
                stopPrice = o.optDouble("stop"), stopOrderId = o.optLong("stopOrder"),
                bestPrice = o.optDouble("best"), trailingActive = o.optBoolean("trailing"),
                openedAt = o.optLong("opened"), signalId = o.optString("signalId"),
                trailingStopPrice = o.optDouble("trailingStop", o.optDouble("stop"))
            )
        }.filter { it.symbol.isNotBlank() && it.quantity > 0 && it.entry > 0 }
    }.getOrDefault(emptyList())


    /**
     * تایم‌فریم‌های مشترک اسکن سیگنال برای اسکن دستی و سرویس پس‌زمینه.
     * مقدار پیش‌فرض ۵ دقیقه، ۱۵ دقیقه و یک ساعت است.
     */
    private val supportedSignalTimeframes = listOf("1m", "5m", "15m", "30m", "1h", "4h", "1d")
    private val defaultSignalTimeframes = setOf("5m", "15m", "1h")

    var signalScanTimeframes: Set<String>
        get() {
            val saved = sp.getStringSet("signal_scan_timeframes", null)?.toSet()
                ?: return defaultSignalTimeframes
            val valid = supportedSignalTimeframes.filter { it in saved }.toSet()
            return valid.ifEmpty { defaultSignalTimeframes }
        }
        set(value) {
            val valid = supportedSignalTimeframes.filter { it in value }.toSet()
            sp.edit().putStringSet(
                "signal_scan_timeframes",
                (valid.ifEmpty { defaultSignalTimeframes }).toSet()
            ).apply()
        }

    /** ترتیب تایم‌فریم‌ها همیشه ثابت است و فقط گزینه‌های معتبر برگردانده می‌شوند. */
    fun selectedSignalTimeframes(): List<String> =
        supportedSignalTimeframes.filter { it in signalScanTimeframes }

    fun saveSignal(signal: SignalRecord) {
        val current = signals().filterNot { it.id == signal.id }
        val all = (current + signal).sortedBy { it.createdAt }.takeLast(300)
        val array = org.json.JSONArray()
        all.forEach { item ->
            val o = org.json.JSONObject()
                .put("id", item.id).put("name", item.symbol.name)
                .put("description", item.symbol.description).put("type", item.symbol.type)
                .put("exchange", item.symbol.exchange).put("digits", item.symbol.digits)
                .put("active", item.symbol.active).put("base", item.symbol.baseCurrency)
                .put("quote", item.symbol.quoteCurrency).put("marketSymbol", item.symbol.marketSymbol)
                .put("tf", item.timeframe).put("side", item.side).put("entry", item.entry)
                .put("sl", item.stopLoss).put("tp", item.takeProfit).put("confidence", item.confidence)
                .put("candleTime", item.candleTime).put("createdAt", item.createdAt)
            array.put(o)
        }
        sp.edit().putString("signal_records", array.toString()).apply()
    }

    fun signals(): List<SignalRecord> = runCatching {
        val raw = sp.getString("signal_records", "[]") ?: "[]"
        val arr = org.json.JSONArray(raw)
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val symbol = SymbolInfo(
                name = o.optString("name"), description = o.optString("description"),
                type = o.optString("type"), exchange = o.optString("exchange"),
                digits = o.optInt("digits", 4), active = o.optBoolean("active", true),
                baseCurrency = o.optString("base"), quoteCurrency = o.optString("quote"),
                marketSymbol = o.optString("marketSymbol")
            )
            SignalRecord(
                id = o.optString("id"), symbol = symbol, timeframe = o.optString("tf"),
                side = o.optString("side"), entry = o.optDouble("entry"),
                stopLoss = o.optDouble("sl"), takeProfit = o.optDouble("tp"),
                confidence = o.optInt("confidence"), candleTime = o.optLong("candleTime"),
                createdAt = o.optLong("createdAt", System.currentTimeMillis())
            )
        }.sortedByDescending { it.createdAt }
    }.getOrDefault(emptyList())

    fun signalById(id: String): SignalRecord? = signals().firstOrNull { it.id == id }

    fun clearSignals() = sp.edit().putString("signal_records", "[]").apply()


    var lastScanSummary: String
        get() = sp.getString("last_scan_summary", "") ?: ""
        set(value) = sp.edit().putString("last_scan_summary", value.take(4000)).apply()

    var lastScanAt: Long
        get() = sp.getLong("last_scan_at", 0L)
        set(value) = sp.edit().putLong("last_scan_at", value).apply()

    var minSignalConfidence: Int
        get() = sp.getInt("min_signal_confidence", 40).coerceIn(0, 100)
        set(v) = sp.edit().putInt("min_signal_confidence", v.coerceIn(0, 100)).apply()

    var indicator: IndicatorSettings
        get() {
            val loaded = IndicatorSettings.fromJson(sp.getString("ind_settings", null) ?: "")
            // v2.4.2 restores the original Pine-style chart overlay set on existing installs once.
            // Users can still hide any layer manually after this migration.
            if (!sp.getBoolean("chart_overlay_migration_242", false)) {
                val migrated = loaded.copy(
                    showTrailBuy = true,
                    showTrailSell = true,
                    linReg = true,
                    showZones = true,
                    showSR = true,
                    showDashboard = true,
                    showBollinger = true,
                    showVolumeProfile = true,
                    showDivergence = true,
                    hideMainCandles = false
                )
                sp.edit().putString("ind_settings", migrated.toJson())
                    .putBoolean("chart_overlay_migration_242", true).apply()
                return migrated
            }
            return loaded
        }
        set(v) = sp.edit().putString("ind_settings", v.toJson()).apply()

    fun history(context: Context): List<String> =
        (sp.getString("alert_history", "") ?: "").split("\n").filter { it.isNotBlank() }.reversed()

    fun addHistory(context: Context, line: String) {
        val h = ((sp.getString("alert_history", "") ?: "").split("\n").filter { it.isNotBlank() } + line).takeLast(100)
        sp.edit().putString("alert_history", h.joinToString("\n")).apply()
    }

    fun clearHistory() = sp.edit().putString("alert_history", "").apply()

    private fun seenKeys(): MutableSet<String> =
        (sp.getStringSet("seen", null) ?: emptySet()).toMutableSet()

    /** هر سیگنال فقط یک‌بار برای هر کندل بسته‌شده ارسال می‌شود. */
    fun claim(key: String): Boolean {
        val s = seenKeys()
        if (!s.add(key)) return false
        sp.edit().putStringSet("seen", s).apply()
        return true
    }
}
