package com.smsread.app

import android.app.Activity
import android.content.SharedPreferences
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.smsread.app.sync.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant

/** Configuration-only status screen. No SMS parsing or transaction mutation in this increment. */
internal class TemplateProfilePanel(private val activity: Activity, private val scope: CoroutineScope) {
    private val cache = TemplateProfileStore(activity)
    private val credentials = SyncCredentialStore(activity)
    private val status = TextView(activity)
    private val result = TextView(activity)
    private val refresh = Button(activity).apply { text = "دریافت تنظیمات از سرور"; isEnabled = false }
    private var statusJob: Job? = null
    private var refreshing = false
    private var enrolled = false
    private var watching = false
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> updateStatus() }
    val view = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        addView(TextView(activity).apply { text = "تنظیمات بانک‌ها از سرور"; textSize = 20f })
        addView(status)
        addView(refresh)
        addView(result)
        addView(TextView(activity).apply {
            text = "این بخش فقط تنظیمات را دریافت و رمزگذاری می‌کند؛ پردازش پیامک در این نسخه هنوز با روش قبلی انجام می‌شود."
        })
    }

    init {
        refresh.setOnClickListener {
            if (refreshing || !enrolled) return@setOnClickListener
            refreshing = true
            refresh.isEnabled = false
            result.text = "در حال دریافت تنظیمات…"
            scope.launch {
                try {
                    val updated = TemplateProfileRefresh(activity).refresh()
                    result.text = if (updated != null) "تنظیمات دریافت شد" else "ابتدا دستگاه را ثبت کنید"
                } catch (e: CancellationException) {
                    throw e
                } catch (e: SyncHttpException) {
                    result.text = if (e.status == 403) "دسترسی دستگاه به تنظیمات مجاز نیست"
                        else "دریافت تنظیمات انجام نشد؛ اتصال و وضعیت سرور را بررسی کنید"
                } catch (_: Exception) {
                    result.text = "دریافت یا اعتبارسنجی ناموفق؛ آخرین نسخه معتبر تغییر نمی‌کند"
                } finally {
                    refreshing = false
                    updateStatus()
                }
            }
        }
    }

    fun start() {
        if (!watching) {
            watching = true
            cache.addListener(listener)
        }
        updateStatus()
    }

    fun stop() {
        if (watching) cache.removeListener(listener)
        watching = false
        statusJob?.cancel()
    }

    fun updateStatus() {
        statusJob?.cancel()
        statusJob = scope.launch {
            val (registered, message) = withContext(Dispatchers.IO) {
                try {
                    val current = credentials.load()
                    if (current == null) false to "دستگاه ثبت نشده؛ تنظیمات روی سرور دریافت نمی‌شود"
                    else true to when (val state = cache.read(current)) {
                        TemplateCacheRead.Missing, TemplateCacheRead.Foreign -> "تنظیماتی برای این دستگاه دریافت نشده"
                        TemplateCacheRead.Invalid -> "تنظیمات محلی قابل اعتبارسنجی نیست؛ از سرور دوباره دریافت کنید"
                        is TemplateCacheRead.Available -> {
                            val profile = state.value.settings.profile
                            val time = PersianTransactionTime.format(Instant.ofEpochMilli(state.value.fetchedAtMillis).toString())
                                ?: "نامشخص"
                            val activeBanks = profile.templates.filter { it.enabled }.map { it.bankCode }.toSet().size
                            val mode = if (profile.configured) "پروفایل اختصاصی" else "پروفایل هنوز تنظیم نشده"
                            "$mode\nنسخه: ${profile.revision} | قالب فعال: ${profile.activeCount} | بانک فعال: $activeBanks\n" +
                                "آخرین دریافت (ایران): $time"
                        }
                    }
                } catch (_: Exception) {
                    false to "اطلاعات ثبت دستگاه قابل خواندن نیست"
                }
            }
            enrolled = registered
            status.text = message
            refresh.isEnabled = enrolled && !refreshing
        }
    }
}
