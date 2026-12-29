package com.smsread.app

import android.app.Activity
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.text.InputFilter
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.widget.*
import com.smsread.app.data.LocalSmsStats
import com.smsread.app.data.LocalSmsSummary
import com.smsread.app.data.SmsDatabase
import com.smsread.app.data.SmsEventDao
import com.smsread.app.sms.BankSmsParser
import com.smsread.app.sms.Bank
import com.smsread.app.sms.BankTemplateParser
import com.smsread.app.sms.TemplateMoneyUnit
import com.smsread.app.sms.TemplateUnitSettings
import com.smsread.app.sync.PersianTransactionTime
import com.smsread.app.sync.CatalogBank
import com.smsread.app.sms.RecognitionMode
import com.smsread.app.sms.SmsRecognition
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import java.time.Instant
import java.text.NumberFormat
import java.util.Locale

/** Offline, read-only presentation of the encrypted outbox; no enrollment or network dependency. */
internal class LocalSmsPanel(
    private val activity: Activity,
    private val scope: CoroutineScope,
    private val daoProvider: suspend () -> SmsEventDao = {
        withContext(Dispatchers.IO) { SmsDatabase.get(activity.applicationContext).events() }
    }
) {
    private data class Cursor(val millis: Long, val id: String)
    private data class Filter(val bank: String? = null, val direction: String? = null)
    private val pageSize = 25
    private val units = TemplateUnitSettings(activity)
    private val unitStatus = label("")
    private val recognitionStatus = label("در حال بررسی روش پردازش…")
    private var cursor: Cursor? = null
    private var next: Cursor? = null
    private var statsJob: Job? = null
    private var pageJob: Job? = null
    private var countJob: Job? = null
    private var banksJob: Job? = null
    private var bankNames: Map<String,String> = BankDisplay.builtIn
    private var historicalCodes: List<String> = emptyList()
    private var running = false
    private var filter = Filter()

    val view = column()
    private val permission = label("")
    private val stats = label("در حال خواندن آمار محلی…")
    private val status = label("در حال خواندن تراکنش‌ها…")
    private val count = label("در حال شمارش نتایج…")
    private var bankOptions = OfflineSmsPresentation.bankFilters
    private val directionOptions = OfflineSmsPresentation.directionFilters
    private val bankSpinner = filterSpinner(bankOptions, "فیلتر بانک")
    private val directionSpinner = filterSpinner(directionOptions, "فیلتر نوع تراکنش")
    private val rows = column()
    private val first = button("آخرین تراکنش‌ها") { loadPage(null) }
    private val older = button("قدیمی‌تر") { next?.let { loadPage(it) } }
    private val refresh = button("به‌روزرسانی") { start() }

    init {
        view.addView(label("تراکنش‌های روی گوشی", 24f, true))
        view.addView(label("در حالت محلی یا با آخرین تنظیمات معتبر سرور، پردازش آفلاین ممکن است. مبالغ و مانده‌ها گزارش پیامک‌اند، نه اطلاعات تأییدشده بانک."))
        view.addView(permission)
        view.addView(recognitionStatus)
        view.addView(stats)
        view.addView(unitStatus)
        view.addView(button("تنظیم واحد پیامک‌های بدون واحد") { showTemplateUnits() })
        updateUnitStatus()
        view.addView(button("آزمایش متن پیامک (بدون ذخیره)") { showPreview() })
        view.addView(refresh)
        view.addView(label("فیلتر تراکنش‌ها", 18f, true))
        view.addView(bankSpinner)
        view.addView(directionSpinner)
        view.addView(button("حذف فیلترها") {
            bankSpinner.setSelection(0)
            directionSpinner.setSelection(0)
            applySelectedFilter()
        })
        view.addView(count)
        view.addView(status)
        view.addView(rows)
        first.isEnabled = false
        older.isEnabled = false
        view.addView(first)
        view.addView(older)
        val listener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                applySelectedFilter()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        bankSpinner.onItemSelectedListener = listener
        directionSpinner.onItemSelectedListener = listener
    }

    fun updateCatalog(catalog: List<CatalogBank>, modeStatus: String) {
        recognitionStatus.text = modeStatus
        val updated = BankDisplay.names(catalog)
        if (updated == bankNames) return
        bankNames = updated
        refreshBankOptions()
        if (running) loadPage(cursor)
    }

    private fun refreshBankOptions() {
        val selected = bankOptions.getOrNull(bankSpinner.selectedItemPosition)?.first
        val updated = BankDisplay.filters(bankNames, historicalCodes)
        if (updated == bankOptions) return
        bankOptions = updated
        bankSpinner.adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_item, bankOptions.map { it.second }).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        bankSpinner.setSelection(bankOptions.indexOfFirst { it.first == selected }.coerceAtLeast(0))
        applySelectedFilter()
    }

    private fun selectedFilter() = Filter(
        bankOptions.getOrNull(bankSpinner.selectedItemPosition)?.first,
        directionOptions.getOrNull(directionSpinner.selectedItemPosition)?.first
    )

    private fun applySelectedFilter() {
        val selected = selectedFilter()
        if (!running || selected == filter) return
        filter = selected
        loadCount()
        loadPage(null) // A cursor belongs to its filter; never carry it into a different one.
    }

    private fun loadCount() {
        countJob?.cancel()
        count.text = "در حال شمارش نتایج…"
        val selected = filter
        countJob = scope.launch {
            try {
                daoProvider().observeLocalFilteredCount(selected.bank, selected.direction).collect {
                    count.text = OfflineSmsPresentation.filteredCount(it)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                count.text = "شمارش نتایج ناموفق بود؛ به‌روزرسانی را بزنید."
            }
        }
    }

    fun updatePermission() {
        val granted = activity.checkSelfPermission(android.Manifest.permission.RECEIVE_SMS) == PackageManager.PERMISSION_GRANTED
        val telephony = activity.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)
        permission.text = when {
            !telephony -> "این دستگاه قابلیت تلفن همراه را گزارش نکرده است."
            granted -> "مجوز دریافت پیامک: فعال"
            else -> "مجوز دریافت پیامک: غیرفعال (از دکمه اجازه دریافت پیامک استفاده کنید)"
        }
    }

    fun start() {
        stop()
        running = true
        val selected = selectedFilter()
        if (filter != selected) cursor = null
        filter = selected
        updatePermission()
        stats.text = "در حال خواندن آمار محلی…"
        statsJob = scope.launch {
            try {
                daoProvider().observeLocalStats().collect { stats.text = OfflineSmsPresentation.stats(it) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                stats.text = "خواندن دیتابیس محلی ناموفق بود. اطلاعات را حذف نکنید؛ دوباره تلاش کنید."
            }
        }
        banksJob = scope.launch {
            try {
                daoProvider().observeLocalBankCodes().collect { codes ->
                    historicalCodes = codes
                    refreshBankOptions()
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* Initial catalog filters remain available. */ }
        }
        loadCount()
        loadPage(cursor)
    }

    fun stop() {
        running = false
        statsJob?.cancel()
        pageJob?.cancel()
        countJob?.cancel()
        banksJob?.cancel()
        banksJob = null
        statsJob = null
        pageJob = null
        countJob = null
    }

    private fun loadPage(before: Cursor?) {
        pageJob?.cancel()
        cursor = before
        next = null
        older.isEnabled = false
        first.isEnabled = before != null
        rows.removeAllViews()
        status.text = "در حال خواندن تراکنش‌ها…"
        val selected = filter
        pageJob = scope.launch {
            try {
                daoProvider().observeLocalPage(before?.millis, before?.id, pageSize + 1,
                    selected.bank, selected.direction).collect { items ->
                    // Keep the viewport bounded, even with thousands of stored messages.
                    val visible = items.take(pageSize)
                    next = if (items.size > pageSize) visible.last().let { Cursor(it.receivedAtMillis, it.eventId) } else null
                    rows.removeAllViews()
                    visible.forEach { item ->
                        rows.addView(label(OfflineSmsPresentation.row(item, bankNames)).apply {
                            setPadding(dp(4), dp(12), dp(4), dp(12))
                        })
                        rows.addView(View(activity).apply {
                            setBackgroundColor(0x33777777)
                            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
                        })
                    }
                    status.text = if (visible.isEmpty()) {
                        if (before != null) "تراکنش قدیمی دیگری وجود ندارد."
                        else if (selected != Filter()) "تراکنشی مطابق فیلتر یافت نشد."
                        else "هنوز پیامک بانکی ذخیره نشده است."
                    } else "نمایش ${visible.size} تراکنش؛ جدیدترین ابتدا"
                    older.isEnabled = next != null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                rows.removeAllViews()
                next = null
                older.isEnabled = false
                status.text = "خواندن تراکنش‌ها ناموفق بود؛ به‌روزرسانی را بزنید."
            }
        }
    }

    private fun updateUnitStatus() {
        unitStatus.text = "فقط موتور قبلی: واحد تأییدشده برای ${units.read().size} از ۴ بانک دارای قالب بدون واحد. پیش از دریافت پیامک واقعی، واحد را بررسی کنید."
    }

    private fun showTemplateUnits() {
        val box = column().apply { setPadding(dp(16), dp(8), dp(16), dp(8)) }
        box.addView(label("فقط برای قالب‌های واقعی فاقد واحد. واحد را از بانک بررسی کنید؛ انتخاب نامشخص مانع ثبت آن قالب می‌شود. هیچ رکورد قبلی تغییر نمی‌کند."))
        val names = mapOf(Bank.MELLAT to "ملت", Bank.PASARGAD to "پاسارگاد",
            Bank.SADERAT to "صادرات", Bank.REFAH to "رفاه")
        val existing = units.read()
        val choices = BankTemplateParser.supportedBanks.associateWith { bank ->
            box.addView(label("بانک " + names.getValue(bank)))
            Spinner(activity).apply {
                adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item,
                    listOf("نامشخص (عدم ثبت)", "ریال", "تومان"))
                setSelection(when (existing[bank]) {
                    TemplateMoneyUnit.RIAL -> 1
                    TemplateMoneyUnit.TOMAN -> 2
                    null -> 0
                })
                box.addView(this)
            }
        }
        val dialog = AlertDialog.Builder(activity).setTitle("واحد مبلغ و مانده")
            .setView(ScrollView(activity).apply { addView(box) })
            .setNegativeButton("انصراف", null)
            .setPositiveButton("ذخیره تنظیمات") { _, _ ->
                units.save(choices.mapNotNull { (bank, spinner) ->
                    when (spinner.selectedItemPosition) {
                        1 -> bank to TemplateMoneyUnit.RIAL
                        2 -> bank to TemplateMoneyUnit.TOMAN
                        else -> null
                    }
                }.toMap())
                updateUnitStatus()
            }.create()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.show()
    }

    private fun showPreview() {
        val box = column().apply { setPadding(dp(16), dp(8), dp(16), dp(8)) }
        box.addView(label("برای آزمایش فقط متن مصنوعی یا بدون اطلاعات شخصی وارد کنید. این بررسی مستقل از دریافت SMS است و چیزی ذخیره یا ارسال نمی‌کند."))
        val sender = EditText(activity).apply {
            hint = "فرستنده (اختیاری)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            filters = arrayOf(InputFilter.LengthFilter(128))
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        val body = EditText(activity).apply {
            hint = "متن پیامک"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            minLines = 4
            filters = arrayOf(InputFilter.LengthFilter(4096))
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        val result = label("")
        box.addView(sender)
        box.addView(body)
        box.addView(button("قرار دادن متن آزمایشی") {
            sender.setText("test")
            body.setText(OfflineSmsPresentation.SAMPLE)
            result.text = ""
        })
        var previewJob: Job? = null
        box.addView(button("تحلیل متن") {
            previewJob?.cancel()
            val sampleSender = sender.text.toString()
            val sampleBody = body.text.toString()
            result.text = "در حال تحلیل…"
            previewJob = scope.launch {
                try {
                    val shown = withContext(Dispatchers.IO) {
                        val mode = SmsRecognition.mode(activity.applicationContext)
                        OfflineSmsPresentation.preview(sampleSender, sampleBody,
                            templateUnits = if (mode == RecognitionMode.Legacy) units.read() else emptyMap(), mode = mode)
                    }
                    result.text = shown
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { result.text = "تحلیل ناموفق بود؛ تنظیمات را بررسی کنید." }
            }
        })
        box.addView(result)
        val dialog = AlertDialog.Builder(activity).setTitle("آزمایش پردازش پیامک")
            .setView(ScrollView(activity).apply { addView(box) })
            .setPositiveButton("بستن", null).create()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.setOnDismissListener {
            previewJob?.cancel()
            sender.text.clear()
            body.text.clear()
            result.text = ""
        }
        dialog.show()
    }

    private fun filterSpinner(options: List<Pair<String?, String>>, description: String) =
        Spinner(activity).apply {
            adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_item, options.map { it.second }).apply {
                setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            contentDescription = description
        }

    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density + 0.5f).toInt()
    private fun column() = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        layoutDirection = View.LAYOUT_DIRECTION_RTL
    }
    private fun label(value: String, size: Float = 16f, bold: Boolean = false) = TextView(activity).apply {
        text = value
        textSize = size
        setPadding(0, dp(4), 0, dp(4))
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }
    private fun button(value: String, action: () -> Unit) = Button(activity).apply {
        text = value
        setOnClickListener { action() }
    }
}

internal object OfflineSmsPresentation {
    const val SAMPLE = "بانک ملت\nواریز: 500000 ریال\nمانده: 8500000 ریال\nحساب: 1234\n1404/09/27 10:30"
    val bankFilters: List<Pair<String?, String>> = BankDisplay.filters(BankDisplay.builtIn)
    val directionFilters: List<Pair<String?, String>> = listOf(null to "همه انواع تراکنش",
        "DEPOSIT" to "واریز", "WITHDRAWAL" to "برداشت")

    fun filteredCount(value: Long) = "تعداد کل نتایج فیلتر: ${number(value)}"

    private fun number(value: Long) = NumberFormat.getIntegerInstance(Locale.forLanguageTag("fa-IR")).format(value)
    private fun money(value: Long?) = value?.let { number(it) + " ریال" } ?: "نامشخص"
    private fun direction(code: String?) = when (code) {
        "DEPOSIT" -> "واریز"
        "WITHDRAWAL" -> "برداشت"
        else -> "نامشخص"
    }
    private fun hint(value: String?) = value?.takeIf { it.matches(Regex("""\*{4}[0-9]{4}""")) } ?: "نامشخص"
    private fun displayDate(value: String?): String = when {
        value == null -> "نامشخص"
        value.matches(Regex("""[0-9]{2}/[0-9]{2} [0-9]{2}:[0-9]{2}""")) -> "$value (سال ذکر نشده)"
        value.matches(Regex("""[0-9]{2}/[0-9]{2}/[0-9]{2} [0-9]{2}:[0-9]{2}""")) -> "$value (سال دو رقمی)"
        else -> value
    }
    private fun details(bank: String?, type: String?, amount: Long?, balance: Long?, account: String?, date: String?, names: Map<String,String> = BankDisplay.builtIn) =
        "بانک: ${BankDisplay.name(bank, names)} | ${direction(type)}\n" +
            "مبلغ: ${money(amount)}\nمانده اعلامی پیامک: ${money(balance)}\n" +
            "نشانه حساب: ${hint(account)}\nتاریخ گزارش‌شده: ${displayDate(date)}"

    fun stats(value: LocalSmsStats): String =
        "ذخیره‌شده: ${number(value.total)} | پردازش‌شده: ${number(value.parsed)}\n" +
            "در انتظار ارسال: ${number(value.pending)} | تأیید دریافت سرور: ${number(value.acknowledged)} | ردشده: ${number(value.rejected)}"

    fun row(item: LocalSmsSummary, names: Map<String,String> = BankDisplay.builtIn): String {
        val sync = when (item.syncStatus) {
            "PENDING" -> "در انتظار ارسال"
            "ACKED" -> "دریافت سرور تأیید شده"
            "REJECTED" -> "ردشده توسط سرور"
            else -> "نامشخص"
        }
        val receipt = runCatching { PersianTransactionTime.format(Instant.ofEpochMilli(item.receivedAtMillis).toString()) }.getOrNull()
        return details(item.bankCode, item.direction, item.amountIrr, item.balanceIrr, item.accountHint, item.dateText, names) +
            "\nزمان دریافت (ایران): ${receipt ?: "نامشخص"}\n" +
            "پردازش: ${if (item.parseStatus == "PARSED") "شناسایی‌شده" else "شناسایی‌نشده"} | $sync | تلاش ارسال: ${number(item.attemptCount.toLong())}"
    }

    fun preview(sender: String, body: String, now: Instant = Instant.now(),
                templateUnits: Map<Bank, TemplateMoneyUnit> = emptyMap(),
                mode: RecognitionMode = RecognitionMode.Legacy): String {
        if (mode == RecognitionMode.Unavailable) return "تنظیمات معتبر دریافت نشده؛ ابتدا تنظیمات سرور را دریافت کنید."
        val parsed = SmsRecognition.parse(sender, body, now, mode, templateUnits)
        if (parsed == null) {
            if (mode is RecognitionMode.Managed) return "شناسایی نشد: هیچ قالب فعال یکتا با فرستنده و کل متن تطبیق ندارد."
            val probe = BankSmsParser.parse(sender, body,
                BankTemplateParser.supportedBanks.associateWith { TemplateMoneyUnit.RIAL })
            if (probe?.parserVersion == BankTemplateParser.VERSION && probe.bank !in templateUnits)
                return "قالب شناسایی شد؛ ابتدا واحد مبلغ و مانده این بانک را در تنظیمات تأیید کنید. ذخیره نشده است."
            return "شناسایی نشد: قالب پیامک مبهم است یا پشتیبانی نمی‌شود."
        }
        val names = if (mode is RecognitionMode.Managed) BankDisplay.names(mode.settings.banks) else BankDisplay.builtIn
        return "شناسایی شد (فقط پیش‌نمایش، ذخیره نشده)\n" +
            details(parsed.bankCode, parsed.direction, parsed.amountIrr, parsed.balanceIrr, parsed.accountHint, parsed.dateText, names)
    }
}
