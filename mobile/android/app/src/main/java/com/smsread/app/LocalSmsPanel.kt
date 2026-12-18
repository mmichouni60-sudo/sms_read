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
import com.smsread.app.sync.PersianTransactionTime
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
    private val pageSize = 25
    private var cursor: Cursor? = null
    private var next: Cursor? = null
    private var statsJob: Job? = null
    private var pageJob: Job? = null

    val view = column()
    private val permission = label("")
    private val stats = label("در حال خواندن آمار محلی…")
    private val status = label("در حال خواندن تراکنش‌ها…")
    private val rows = column()
    private val first = button("آخرین تراکنش‌ها") { loadPage(null) }
    private val older = button("قدیمی‌تر") { next?.let { loadPage(it) } }
    private val refresh = button("به‌روزرسانی") { start() }

    init {
        view.addView(label("تراکنش‌های روی گوشی", 24f, true))
        view.addView(label("بدون نیاز به ثبت دستگاه یا اینترنت. مبالغ و مانده‌ها گزارش پیامک‌اند، نه اطلاعات تأییدشده بانک."))
        view.addView(permission)
        view.addView(stats)
        view.addView(button("آزمایش متن پیامک (بدون ذخیره)") { showPreview() })
        view.addView(refresh)
        view.addView(status)
        view.addView(rows)
        first.isEnabled = false
        older.isEnabled = false
        view.addView(first)
        view.addView(older)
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
        loadPage(cursor)
    }

    fun stop() {
        statsJob?.cancel()
        pageJob?.cancel()
        statsJob = null
        pageJob = null
    }

    private fun loadPage(before: Cursor?) {
        pageJob?.cancel()
        cursor = before
        next = null
        older.isEnabled = false
        first.isEnabled = before != null
        rows.removeAllViews()
        status.text = "در حال خواندن تراکنش‌ها…"
        pageJob = scope.launch {
            try {
                daoProvider().observeLocalPage(before?.millis, before?.id, pageSize + 1).collect { items ->
                    // Keep the viewport bounded, even with thousands of stored messages.
                    val visible = items.take(pageSize)
                    next = if (items.size > pageSize) visible.last().let { Cursor(it.receivedAtMillis, it.eventId) } else null
                    rows.removeAllViews()
                    visible.forEach { item ->
                        rows.addView(label(OfflineSmsPresentation.row(item)).apply {
                            setPadding(dp(4), dp(12), dp(4), dp(12))
                        })
                        rows.addView(View(activity).apply {
                            setBackgroundColor(0x33777777)
                            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
                        })
                    }
                    status.text = if (visible.isEmpty()) {
                        if (before == null) "هنوز پیامک بانکی ذخیره نشده است." else "تراکنش قدیمی دیگری وجود ندارد."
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
        box.addView(button("تحلیل متن") {
            result.text = OfflineSmsPresentation.preview(sender.text.toString(), body.text.toString())
        })
        box.addView(result)
        val dialog = AlertDialog.Builder(activity).setTitle("آزمایش پردازش پیامک")
            .setView(ScrollView(activity).apply { addView(box) })
            .setPositiveButton("بستن", null).create()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.setOnDismissListener {
            sender.text.clear()
            body.text.clear()
            result.text = ""
        }
        dialog.show()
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
    private val banks = mapOf("MELLI" to "ملی", "MELLAT" to "ملت", "SADERAT" to "صادرات",
        "PARSIAN" to "پارسیان", "SAMAN" to "سامان", "PASARGAD" to "پاسارگاد",
        "TEJARAT" to "تجارت", "KESHAVARZI" to "کشاورزی")

    private fun number(value: Long) = NumberFormat.getIntegerInstance(Locale.forLanguageTag("fa-IR")).format(value)
    private fun money(value: Long?) = value?.let { number(it) + " ریال" } ?: "نامشخص"
    private fun direction(code: String?) = when (code) {
        "DEPOSIT" -> "واریز"
        "WITHDRAWAL" -> "برداشت"
        else -> "نامشخص"
    }
    private fun hint(value: String?) = value?.takeIf { it.matches(Regex("""\*{4}[0-9]{4}""")) } ?: "نامشخص"
    private fun details(bank: String?, type: String?, amount: Long?, balance: Long?, account: String?, date: String?) =
        "بانک: ${bank?.let { banks[it] } ?: "نامشخص"} | ${direction(type)}\n" +
            "مبلغ: ${money(amount)}\nمانده اعلامی پیامک: ${money(balance)}\n" +
            "نشانه حساب: ${hint(account)}\nتاریخ گزارش‌شده: ${date ?: "نامشخص"}"

    fun stats(value: LocalSmsStats): String =
        "ذخیره‌شده: ${number(value.total)} | پردازش‌شده: ${number(value.parsed)}\n" +
            "در انتظار ارسال: ${number(value.pending)} | تأیید دریافت سرور: ${number(value.acknowledged)} | ردشده: ${number(value.rejected)}"

    fun row(item: LocalSmsSummary): String {
        val sync = when (item.syncStatus) {
            "PENDING" -> "در انتظار ارسال"
            "ACKED" -> "دریافت سرور تأیید شده"
            "REJECTED" -> "ردشده توسط سرور"
            else -> "نامشخص"
        }
        val receipt = runCatching { PersianTransactionTime.format(Instant.ofEpochMilli(item.receivedAtMillis).toString()) }.getOrNull()
        return details(item.bankCode, item.direction, item.amountIrr, item.balanceIrr, item.accountHint, item.dateText) +
            "\nزمان دریافت (ایران): ${receipt ?: "نامشخص"}\n" +
            "پردازش: ${if (item.parseStatus == "PARSED") "شناسایی‌شده" else "شناسایی‌نشده"} | $sync | تلاش ارسال: ${number(item.attemptCount.toLong())}"
    }

    fun preview(sender: String, body: String, now: Instant = Instant.now()): String {
        val parsed = BankSmsParser.parse(sender, body) ?: return "شناسایی نشد: قالب پیامک مبهم است یا پشتیبانی نمی‌شود."
        val date = PersianTransactionTime.validatedReportedDate(parsed.dateText, now)
        return "شناسایی شد (فقط پیش‌نمایش، ذخیره نشده)\n" +
            details(parsed.bank.name, parsed.direction.name, parsed.amountIrr, parsed.balanceIrr, parsed.accountHint, date)
    }
}
