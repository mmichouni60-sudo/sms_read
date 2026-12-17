package com.smsread.app

import android.Manifest
import android.app.Activity
import android.os.Bundle
import android.text.InputType
import android.widget.*
import com.smsread.app.sync.*
import kotlinx.coroutines.*
import java.util.UUID

class MainActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        val store = SyncCredentialStore(applicationContext)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
        }
        val accounts = AccountsPanel(this, scope)
        val status = TextView(this)
        val endpoint = EditText(this).apply {
            hint = "https://server.example"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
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
        listOf(status, endpoint, token, consent, register, permission).forEach { layout.addView(it) }
        layout.addView(accounts.view)
        setContentView(ScrollView(this).apply { addView(layout) })
        fun lockRegistration() {
            endpoint.isEnabled = false
            token.isEnabled = false
            consent.isEnabled = false
            register.isEnabled = false
        }
        try {
            val existing = store.load()
            if (existing != null) {
                endpoint.setText(existing.endpoint)
                status.text = "دستگاه ثبت شده است"
                lockRegistration()
                accounts.show()
                SyncWorker.enqueue(applicationContext)
            }
        } catch (_: Exception) {
            status.text = "خطای خواندن اطلاعات اتصال؛ بازیابی توسط مدیر لازم است"
            lockRegistration()
        }
        register.setOnClickListener {
            if (!consent.isChecked) {
                status.text = "ابتدا رضایت ارسال اطلاعات را تأیید کنید"
                return@setOnClickListener
            }
            val address = endpoint.text.toString().trim()
            val code = token.text.toString().trim()
            register.isEnabled = false
            scope.launch {
                try {
                    check(store.load() == null)
                    val credentials = DeviceAuthClient().register(address, UUID.randomUUID().toString(), code)
                    withContext(NonCancellable + Dispatchers.IO) { store.save(credentials) }
                    token.text.clear()
                    status.text = "ثبت دستگاه موفق بود"
                    lockRegistration()
                    accounts.show()
                    SyncWorker.enqueue(applicationContext)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    status.text = "ثبت دستگاه ناموفق؛ اتصال و کد ثبت را بررسی کنید"
                    register.isEnabled = true
                }
            }
        }
    }
    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
