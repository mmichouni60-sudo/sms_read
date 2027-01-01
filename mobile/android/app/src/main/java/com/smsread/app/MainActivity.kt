package com.smsread.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.text.InputType
import android.widget.*
import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.smsread.app.sync.*
import com.smsread.app.data.LegacyRetirement
import kotlinx.coroutines.*
import java.util.UUID

class MainActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var localSms: LocalSmsPanel
    private lateinit var templateProfile: TemplateProfilePanel
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        val store = SyncCredentialStore(applicationContext)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            val padding = (16 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding, padding, padding)
        }
        val accounts = AccountsPanel(this, scope)
        val status = TextView(this)
        val endpoint = EditText(this).apply {
            hint = "https://server.example"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        val fingerprint = EditText(this).apply {
            hint = "اثر انگشت SHA-256 گواهی سرور اختصاصی (در صورت نیاز)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            isSaveEnabled = false
        }
        val renewCertificate = Button(this).apply {
            text = "تغییر گواهی اختصاصی سرور"
            visibility = View.GONE
        }
        val token = EditText(this).apply {
            hint = "کد ثبت دستگاه"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSaveEnabled = false
        }
        val consent = CheckBox(this).apply {
            text = "با ارسال تراکنش‌های بانکی ذخیره‌شده به این سرور موافقم"
        }
        val register = Button(this).apply { text = "ثبت دستگاه" }
        val permission = Button(this).apply {
            text = "اجازه دریافت پیامک"
            setOnClickListener {
                requestPermissions(arrayOf(Manifest.permission.RECEIVE_SMS), 100)
            }
        }
        localSms = LocalSmsPanel(this, scope)
        layout.addView(permission)
        layout.addView(localSms.view)
        layout.addView(TextView(this).apply { text = "اتصال به سرور (اختیاری برای آزمایش آفلاین)"; textSize = 20f })
        listOf(status, endpoint, fingerprint, token, consent, register, renewCertificate).forEach { layout.addView(it) }
        templateProfile = TemplateProfilePanel(this, scope) { catalog, modeStatus ->
            localSms.updateCatalog(catalog, modeStatus)
            accounts.updateCatalog(catalog)
        }
        layout.addView(templateProfile.view)
        val storageStatus = TextView(this)
        val retireLegacy = Button(this).apply {
            text = "بررسی و حذف دیتابیس قدیمی"
            isEnabled = false
        }
        layout.addView(storageStatus)
        layout.addView(retireLegacy)
        layout.addView(accounts.view)
        fun inspectLegacyStorage() {
            scope.launch {
                try {
                    val exists = withContext(Dispatchers.IO) { LegacyRetirement.hasArtifacts(applicationContext) }
                    storageStatus.text = if (exists) "نسخه قدیمی بدون رمزنگاری یافت شد" else "فایل دیتابیس قدیمی یافت نشد"
                    retireLegacy.isEnabled = exists
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    storageStatus.text = "بررسی فایل‌های قدیمی ناموفق بود؛ اطلاعات را دستی حذف نکنید"
                    retireLegacy.isEnabled = false
                }
            }
        }
        inspectLegacyStorage()
        retireLegacy.setOnClickListener {
            val dialog = AlertDialog.Builder(this).setTitle("حذف نسخه قدیمی؟")
                .setMessage("پس از بررسی مجدد تمام رکوردها در دیتابیس رمزگذاری‌شده، فقط فایل‌های قدیمی برنامه حذف می‌شوند. پیامک‌های گوشی و داده‌های فعلی حذف نمی‌شوند. این عملیات برگشت‌پذیر نیست و حذف فیزیکی غیرقابل‌بازیابی از حافظه فلش را تضمین نمی‌کند.")
                .setNegativeButton("انصراف", null)
                .setPositiveButton("بررسی و حذف", null).create()
            dialog.setOnShowListener {
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    dialog.dismiss()
                    retireLegacy.isEnabled = false
                    storageStatus.text = "در حال بررسی نسخه رمزگذاری‌شده و فایل‌های قدیمی…"
                    scope.launch {
                        try {
                            val result = withContext(NonCancellable + Dispatchers.IO) {
                                LegacyRetirement.retire(applicationContext)
                            }
                            storageStatus.text = if (result.removedArtifacts > 0) {
                                "پاک‌سازی فایل‌های قدیمی انجام شد؛ ${result.rows} رکورد بررسی شد"
                            } else "فایل قدیمی یافت نشد"
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            storageStatus.text = "پاک‌سازی تأیید یا کامل نشد. دوباره تلاش کنید؛ اطلاعات را دستی حذف نکنید."
                            retireLegacy.isEnabled = true
                        }
                    }
                }
            }
            dialog.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            dialog.show()
        }
        val scroll = ScrollView(this).apply { addView(layout) }
        // Android 15 edge-to-edge: keep controls away from system bars and keyboard.
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { view, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or
                WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }
        setContentView(scroll)
        ViewCompat.requestApplyInsets(scroll)
        fun lockRegistration() {
            endpoint.isEnabled = false
            fingerprint.isEnabled = false
            token.isEnabled = false
            consent.isEnabled = false
            register.isEnabled = false
        }
        try {
            val existing = store.load()
            if (existing != null) {
                endpoint.setText(existing.endpoint)
                fingerprint.setText(existing.tlsFingerprint.orEmpty())
                renewCertificate.visibility = View.VISIBLE
                status.text = "دستگاه ثبت شده است"
                lockRegistration()
                accounts.show()
                SyncWorker.enqueue(applicationContext)
                TemplateProfileWorker.enqueue(applicationContext)
                templateProfile.updateStatus()
            }
        } catch (_: Exception) {
            status.text = "خطای خواندن اطلاعات اتصال؛ بازیابی توسط مدیر لازم است"
            lockRegistration()
        }
        renewCertificate.setOnClickListener {
            val field = EditText(this).apply {
                hint = "SHA-256"
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                isSaveEnabled = false
            }
            val dialog = AlertDialog.Builder(this).setTitle("تغییر گواهی همین سرور")
                .setMessage("فقط اثر انگشت جدید را از ترمینال مورد اعتماد مدیر سرور وارد کنید. ابتدا اتصال امن بررسی می‌شود؛ دستگاه، تراکنش‌ها و تنظیمات حذف نمی‌شوند.")
                .setView(field).setNegativeButton("انصراف", null).setPositiveButton("بررسی و ذخیره") { _, _ ->
                    val input = field.text.toString()
                    renewCertificate.isEnabled = false
                    scope.launch {
                        try {
                            val updated = AuthenticatedSession(applicationContext).renewPrivateCertificate(input)
                            fingerprint.setText(updated.tlsFingerprint.orEmpty())
                            status.text = "گواهی اختصاصی تأیید و ذخیره شد"
                            SyncWorker.enqueue(applicationContext)
                            TemplateProfileWorker.enqueue(applicationContext)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            status.text = "گواهی جدید تأیید نشد؛ تنظیم قبلی حفظ شد"
                        } finally {
                            renewCertificate.isEnabled = true
                        }
                    }
                }.create()
            dialog.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            dialog.show()
        }
        register.setOnClickListener {
            if (!consent.isChecked) {
                status.text = "ابتدا رضایت ارسال اطلاعات را تأیید کنید"
                return@setOnClickListener
            }
            val address = endpoint.text.toString().trim()
            val code = token.text.toString().trim()
            val pin = fingerprint.text.toString().trim().takeIf { it.isNotEmpty() }
            register.isEnabled = false
            scope.launch {
                try {
                    check(store.load() == null)
                    val credentials = DeviceAuthClient(applicationContext).register(address, UUID.randomUUID().toString(), code, pin)
                    withContext(NonCancellable + Dispatchers.IO) { store.save(credentials) }
                    token.text.clear()
                    fingerprint.setText(credentials.tlsFingerprint.orEmpty())
                    renewCertificate.visibility = View.VISIBLE
                    status.text = "ثبت دستگاه موفق بود"
                    lockRegistration()
                    accounts.show()
                    SyncWorker.enqueue(applicationContext)
                    TemplateProfileWorker.enqueue(applicationContext)
                    templateProfile.updateStatus()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    status.text = "ثبت دستگاه ناموفق؛ اتصال، اثر انگشت گواهی و کد ثبت را بررسی کنید"
                    register.isEnabled = true
                }
            }
        }
    }
    override fun onStart() {
        super.onStart()
        localSms.start()
        templateProfile.start()
    }
    override fun onResume() {
        super.onResume()
        localSms.updatePermission()
    }
    override fun onStop() {
        templateProfile.stop()
        localSms.stop()
        super.onStop()
    }
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 100) localSms.updatePermission()
    }
    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
