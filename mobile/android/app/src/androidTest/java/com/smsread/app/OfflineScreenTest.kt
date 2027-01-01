package com.smsread.app

import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.TextView
import android.widget.Spinner
import android.widget.Button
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
    private fun allViews(view: View): List<View> =
        listOf(view) + if (view is ViewGroup) (0 until view.childCount).flatMap { allViews(view.getChildAt(it)) }
        else emptyList()

    @Test fun filterControlsOfferBankAndDirectionAndReset() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val controls = allViews(activity.findViewById(android.R.id.content))
                val bank = controls.filterIsInstance<Spinner>().single { it.contentDescription == "فیلتر بانک" }
                val direction = controls.filterIsInstance<Spinner>().single { it.contentDescription == "فیلتر نوع تراکنش" }
                val refah = (0 until bank.count).first { bank.getItemAtPosition(it) == "بانک رفاه" }
                val withdrawal = (0 until direction.count).first { direction.getItemAtPosition(it) == "برداشت" }
                bank.setSelection(refah)
                direction.setSelection(withdrawal)
                assertEquals(refah, bank.selectedItemPosition)
                assertEquals(withdrawal, direction.selectedItemPosition)
                controls.filterIsInstance<Button>().single { it.text == "حذف فیلترها" }.performClick()
                assertEquals(0, bank.selectedItemPosition)
                assertEquals(0, direction.selectedItemPosition)
            }
        }
    }

    @Test fun offlinePanelAndParserTestAreVisibleInMainActivityWithoutEnrollment() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val labels = texts(activity.findViewById(android.R.id.content))
                assertTrue(labels.contains("تراکنش‌های روی گوشی"))
                assertTrue(labels.contains("آزمایش متن پیامک (بدون ذخیره)"))
                assertTrue(labels.contains("فیلتر تراکنش‌ها"))
                assertTrue(labels.contains("حذف فیلترها"))
                assertTrue(labels.contains("اجازه دریافت پیامک"))
                assertTrue(labels.contains("ثبت دستگاه"))
                assertTrue(labels.contains("تنظیمات بانک‌ها از سرور"))
                assertTrue(labels.contains("دریافت تنظیمات از سرور"))
                assertTrue(activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
            }
        }
    }
}
