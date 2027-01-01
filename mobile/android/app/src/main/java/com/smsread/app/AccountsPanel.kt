package com.smsread.app

import android.app.Activity
import android.app.AlertDialog
import android.text.InputType
import android.view.View
import android.widget.*
import com.smsread.app.sync.*
import kotlinx.coroutines.*
import java.text.NumberFormat
import java.util.Locale
import java.util.UUID

/** Server-backed, explicit user review. No automatic association from masked hints. */
class AccountsPanel(private val activity: Activity, private val scope: CoroutineScope) {
    private val session = AuthenticatedSession(activity.applicationContext)
    private var banks: Map<String,String> = BankDisplay.builtIn
    val view = column().apply { visibility = View.GONE }
    private val status = TextView(activity)
    private val accountRows = column()
    private val transactionRows = column()
    private val filter = CheckBox(activity).apply { text = "فقط تراکنش‌های بدون حساب"; isChecked = true }
    private var accounts = AccountPage<AccountSummary>(emptyList(), null)
    private var transactions = AccountPage<ReviewTransaction>(emptyList(), null)
    private var busy = false
    private var pendingCreate: Triple<String, String, UUID>? = null
    private val numberFormat = NumberFormat.getIntegerInstance(Locale.forLanguageTag("fa-IR"))

    init {
        view.addView(TextView(activity).apply { text = "حساب‌های بانکی"; textSize = 22f })
        view.addView(status)
        view.addView(button("دریافت اطلاعات از سرور") { refresh() })
        view.addView(button("افزودن حساب") { createDialog() })
        view.addView(accountRows)
        view.addView(button("صفحه اول حساب‌ها") { runAction { loadAccounts(null) } })
        view.addView(button("صفحه بعد حساب‌ها") {
            accounts.nextCursor?.let { cursor -> runAction { loadAccounts(cursor) } }
                ?: Toast.makeText(activity, "صفحه دیگری وجود ندارد", Toast.LENGTH_SHORT).show()
        })
        view.addView(TextView(activity).apply { text = "تراکنش‌ها"; textSize = 22f })
        view.addView(filter)
        view.addView(button("صفحه اول تراکنش‌ها") { runAction { loadTransactions(null) } })
        view.addView(button("صفحه بعد تراکنش‌ها") {
            transactions.nextCursor?.let { cursor -> runAction { loadTransactions(cursor) } }
                ?: Toast.makeText(activity, "صفحه دیگری وجود ندارد", Toast.LENGTH_SHORT).show()
        })
        view.addView(transactionRows)
        filter.setOnCheckedChangeListener { _, _ ->
            transactions = AccountPage(emptyList(), null)
            transactionRows.removeAllViews()
            runAction { loadTransactions(null) }
        }
        status.text = "مانده‌ها از پیامک و تأیید شما به دست می‌آیند؛ مانده زنده بانک نیستند. زمان‌ها به وقت ایران هستند."
    }

    fun show() { view.visibility = View.VISIBLE }

    internal fun updateCatalog(catalog: List<CatalogBank>) {
        val updated = BankDisplay.names(catalog)
        if (updated == banks) return
        banks = updated
        if (accounts.items.isNotEmpty()) renderAccounts()
        if (transactions.items.isNotEmpty()) renderTransactions()
    }

    private fun column() = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        layoutDirection = View.LAYOUT_DIRECTION_RTL
    }
    private fun button(label: String, onClick: () -> Unit) = Button(activity).apply {
        text = label
        setOnClickListener { if (!busy) onClick() }
    }
    private fun bank(code: String?) = BankDisplay.name(code, banks)
    private fun date(value: String?) = PersianTransactionTime.format(value) ?: "نامشخص"
    private fun money(amount: Long?) = amount?.let { numberFormat.format(it) + " ریال" } ?: "نامشخص"
    private fun accountName(a: AccountSummary) =
        "${bank(a.bank)} — ${a.label ?: "بدون عنوان"} (${a.id.toString().take(8)})"
    private fun balanceText(a: AccountSummary) = when (a.status) {
        "CONFIRMED_SMS" -> "${money(a.balance)} | زمان ایران: ${date(a.asOf)}"
        "CONFLICT" -> "تعارض مانده؛ نیازمند بررسی"
        "UNCONFIRMED" -> "مانده تأیید نشده"
        else -> "مانده تأییدشده موجود نیست"
    }
    private fun runAction(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        filter.isEnabled = false
        status.text = "در حال ارتباط با سرور…"
        scope.launch {
            try {
                block()
                if (status.text == "در حال ارتباط با سرور…") status.text = "اطلاعات دریافت شد"
            } catch (e: CancellationException) {
                throw e
            } catch (e: SyncHttpException) {
                status.text = when (e.status) {
                    401, 403 -> "دسترسی دستگاه معتبر نیست؛ با مدیر تماس بگیرید"
                    409 -> "تعارض اطلاعات؛ دوباره فهرست را دریافت کنید"
                    422 -> "اطلاعات واردشده معتبر نیست"
                    else -> "ارتباط ناموفق؛ اطلاعات قبلی ممکن است قدیمی باشد"
                }
            } catch (_: Exception) {
                status.text = "عملیات ناموفق؛ اتصال را بررسی کنید. اطلاعات قبلی ممکن است قدیمی باشد."
            } finally {
                busy = false
                filter.isEnabled = true
            }
        }
    }

    private fun refresh() = runAction { loadAccounts(null); loadTransactions(null) }

    private suspend fun loadAccounts(cursor: UUID?) {
        accounts = session.request { AccountApiClient(it, activity.applicationContext).accounts(cursor) }
        renderAccounts()
    }

    private fun renderAccounts() {
        accountRows.removeAllViews()
        if (accounts.items.isEmpty()) accountRows.addView(TextView(activity).apply { text = "حسابی یافت نشد" })
        accounts.items.forEach { item ->
            accountRows.addView(TextView(activity).apply {
                text = accountName(item) + "\n" + balanceText(item)
                setPadding(0, 12, 0, 12)
            })
        }
    }

    private suspend fun loadTransactions(cursor: UUID?) {
        val unassigned = filter.isChecked
        transactions = session.request { AccountApiClient(it, activity.applicationContext).transactions(cursor, unassigned) }
        renderTransactions()
    }

    private fun renderTransactions() {
        transactionRows.removeAllViews()
        if (transactions.items.isEmpty()) transactionRows.addView(TextView(activity).apply { text = "تراکنشی یافت نشد" })
        transactions.items.forEach { item ->
            val details = transactionText(item)
            transactionRows.addView(TextView(activity).apply { text = details; setPadding(0, 12, 0, 4) })
            if (item.parseStatus == "PARSED") {
                if (item.accountId == null) {
                    transactionRows.addView(button("بررسی و انتخاب حساب") { confirmationDialog(item, details) })
                } else {
                    if (!item.accountConfirmed || item.confirmedTime == null)
                        transactionRows.addView(button("تأیید حساب یا ثبت زمان") { confirmationDialog(item, details) })
                    if (item.accountConfirmed)
                        transactionRows.addView(button("اصلاح حساب / حذف انتساب") { correctionDialog(item, details) })
                }
            }
        }
    }

    private fun transactionText(item: ReviewTransaction): String {
        val direction = when (item.direction) {
            "DEPOSIT" -> "واریز"
            "WITHDRAWAL" -> "برداشت"
            else -> "نامشخص"
        }
        return "${bank(item.bank)} | $direction | ${money(item.amount)}\n" +
            "مانده پیامک: ${money(item.balance)} | نشانه حساب: ${item.hint ?: "نامشخص"}\n" +
            "دریافت پیامک: ${date(item.receivedAt)}\n" +
            "زمان بانک: ${if (item.timestampSource == "BANK") date(item.bankTime) else "نامشخص"}\n" +
            "تاریخ گزارش‌شده در پیامک: ${item.jalali ?: "نامشخص"}\n" +
            "زمان تأییدشده تراکنش: ${date(item.confirmedTime)}\n" +
            if (item.accountId == null) "بدون حساب" else "حساب: ${item.accountId.toString().take(8)}" +
                if (item.accountConfirmed) " (تأییدشده)" else " (تأیید نشده)"
    }

    private fun createDialog() {
        val choices = banks.entries.toList()
        val box = column()
        val spinner = Spinner(activity).apply {
            adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item, choices.map { it.value })
        }
        val label = EditText(activity).apply {
            hint = "عنوان دلخواه (بدون شماره کامل حساب)"
            inputType = InputType.TYPE_CLASS_TEXT
            isSaveEnabled = false
        }
        box.addView(spinner); box.addView(label)
        val dialog = AlertDialog.Builder(activity).setTitle("حساب جدید").setView(box)
            .setNegativeButton("انصراف", null).setPositiveButton("ثبت", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val value = label.text.toString().trim()
                if (value.isEmpty() || value.codePointCount(0, value.length) > 32) {
                    label.error = "عنوان باید بین ۱ تا ۳۲ نویسه باشد"
                    return@setOnClickListener
                }
                val code = choices.getOrNull(spinner.selectedItemPosition)?.key ?: return@setOnClickListener
                val id = pendingCreate?.takeIf { it.first == code && it.second == value }?.third ?: UUID.randomUUID()
                pendingCreate = Triple(code, value, id)
                dialog.dismiss()
                runAction {
                    session.request { AccountApiClient(it, activity.applicationContext).create(id, code, value) }
                    pendingCreate = null
                    loadAccounts(null)
                    status.text = "حساب ثبت شد"
                }
            }
        }
        dialog.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        dialog.show()
    }

    private fun confirmationDialog(item: ReviewTransaction, details: String) {
        val choices = accounts.items.filter { it.bank == item.bank && (item.accountId == null || it.id == item.accountId) }
        if (choices.isEmpty()) {
            status.text = "حساب هم‌بانک در صفحه فعلی نیست؛ حساب‌ها را دریافت یا صفحه را عوض کنید"
            return
        }
        val box = column()
        box.addView(TextView(activity).apply { text = details })
        val spinner = Spinner(activity).apply {
            adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item,
                listOf("حساب را انتخاب کنید") + choices.map(::accountName))
        }
        val time = EditText(activity).apply {
            hint = "۱۴۰۴/۰۱/۰۱ ۱۰:۳۰ (اختیاری)"
            inputType = InputType.TYPE_CLASS_TEXT
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            isSaveEnabled = false
        }
        val consent = CheckBox(activity).apply {
            text = "حساب و زمان را بررسی کردم؛ زمان دریافت پیامک جایگزین زمان تراکنش نشود."
        }
        box.addView(spinner); box.addView(time); box.addView(consent)
        box.addView(TextView(activity).apply {
            text = "تاریخ شمسی و ساعت واقعی به وقت ایران را وارد کنید؛ در صورت نامشخص بودن، خالی بگذارید. فقط زمان معتبر بانک یا زمان تأییدشده برای مانده استفاده می‌شود."
        })
        val dialog = AlertDialog.Builder(activity).setTitle("تأیید انتساب تراکنش")
            .setView(ScrollView(activity).apply { addView(box) })
            .setNegativeButton("انصراف", null).setPositiveButton("تأیید", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (spinner.selectedItemPosition <= 0 || !consent.isChecked) {
                    consent.error = "حساب را انتخاب و بررسی را تأیید کنید"
                    return@setOnClickListener
                }
                val input = try { PersianTransactionTime.toUtc(time.text.toString()) } catch (_: Exception) {
                    time.error = "تاریخ شمسی و ساعت معتبر و غیرآینده وارد کنید؛ زمان مبهم پذیرفته نمی‌شود"
                    return@setOnClickListener
                }
                val selected = choices[spinner.selectedItemPosition - 1]
                dialog.dismiss()
                runAction {
                    val action = session.request { AccountApiClient(it, activity.applicationContext).confirm(selected.id, item.id, input, item.assignmentRevision) }
                    clearFinancialPages()
                    loadAccounts(null)
                    loadTransactions(null)
                    status.text = when (action) {
                        "updated" -> "تراکنش تأیید شد؛ مانده به‌روزرسانی شد"
                        "conflict" -> "تراکنش تأیید شد؛ تعارض مانده وجود دارد"
                        "ignored_older" -> "تراکنش قدیمی تأیید شد؛ مانده تغییر نکرد"
                        "no_confirmed_time" -> "تراکنش تأیید شد؛ زمان معتبر برای مانده موجود نیست"
                        "no_balance" -> "تراکنش تأیید شد؛ پیامک فاقد مانده است"
                        else -> "تراکنش تأیید شد"
                    }
                }
            }
        }
        dialog.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        dialog.show()
    }

    private fun clearFinancialPages() {
        accounts = AccountPage(emptyList(), null)
        transactions = AccountPage(emptyList(), null)
        accountRows.removeAllViews()
        transactionRows.removeAllViews()
    }

    private fun correctionDialog(item: ReviewTransaction, details: String) {
        val source = item.accountId ?: return
        val choices = accounts.items.filter { it.bank == item.bank && it.id != source }
        val box = column()
        box.addView(TextView(activity).apply { text = details })
        val spinner = Spinner(activity).apply {
            adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item,
                listOf("نوع اصلاح را انتخاب کنید", "حذف انتساب (انتقال به فهرست بدون حساب)") +
                    choices.map { "انتقال به " + accountName(it) })
        }
        val consent = CheckBox(activity).apply {
            text = "اصلاح را تأیید می‌کنم؛ مانده حساب‌های درگیر مجدداً محاسبه شود."
        }
        box.addView(spinner)
        box.addView(TextView(activity).apply {
            text = "با انتقال، زمان تأییدشده قبلی حفظ می‌شود. با حذف انتساب، تأیید حساب و زمان برداشته می‌شود؛ اصل تراکنش و پیامک حذف نمی‌شوند. مقصد فقط از حساب‌های همین بانک در صفحه فعلی قابل انتخاب است."
        })
        box.addView(consent)
        val dialog = AlertDialog.Builder(activity).setTitle("اصلاح انتساب تراکنش")
            .setView(ScrollView(activity).apply { addView(box) })
            .setNegativeButton("انصراف", null).setPositiveButton("ثبت اصلاح", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (spinner.selectedItemPosition <= 0 || !consent.isChecked) {
                    consent.error = "نوع اصلاح را انتخاب و تأیید کنید"
                    return@setOnClickListener
                }
                val target = if (spinner.selectedItemPosition == 1) null else choices[spinner.selectedItemPosition - 2].id
                dialog.dismiss()
                runAction {
                    session.request { AccountApiClient(it, activity.applicationContext).correct(item.id, source, target, item.assignmentRevision) }
                    clearFinancialPages()
                    loadAccounts(null)
                    loadTransactions(null)
                    status.text = "اصلاح ثبت شد؛ مانده حساب‌ها دوباره محاسبه شد"
                }
            }
        }
        dialog.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        dialog.show()
    }
}
