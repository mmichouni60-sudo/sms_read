package com.smsread.app

import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class OfflineScreenTest {
    private fun texts(view: View): List<String> {
        val own = if (view is TextView) listOf(view.text.toString()) else emptyList()
        return if (view is ViewGroup) own + (0 until view.childCount).flatMap { texts(view.getChildAt(it)) } else own
    }
    @Test fun offlinePanelAndParserTestAreVisibleInMainActivityWithoutEnrollment() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val labels = texts(activity.findViewById(android.R.id.content))
                assertTrue(labels.contains("تراکنش‌های روی گوشی"))
                assertTrue(labels.contains("آزمایش متن پیامک (بدون ذخیره)"))
                assertTrue(labels.contains("اجازه دریافت پیامک"))
                assertTrue(labels.contains("ثبت دستگاه"))
                assertTrue(activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
            }
        }
    }
}
