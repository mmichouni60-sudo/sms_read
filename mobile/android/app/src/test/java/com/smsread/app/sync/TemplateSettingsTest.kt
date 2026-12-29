package com.smsread.app.sync

import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class TemplateSettingsTest {
    private val customCode = "CUSTOM" + "A".repeat(26)
    private val bank = CatalogBank(customCode, "بانک آزمایشی", true)
    private val refah = CatalogBank("REFAH", "رفاه", false)
    private val template = ManagedSmsTemplate(UUID.randomUUID().toString(), customCode, "TEST.BANK",
        "WITHDRAWAL", "RIAL", "حساب{account}\nبرداشت{amount}\nمانده{balance}\n{date}",
        "JALALI_MONTH_DAY_DASH", true)

    private fun settings(revision: Long = 1, templates: List<ManagedSmsTemplate> = listOf(template),
                         banks: List<CatalogBank> = listOf(bank)) =
        TemplateSettings(TemplateProfile(revision, revision != 0L, templates), banks)

    @Test fun configuredEmptyIsDistinctFromNotConfigured() {
        val missing = settings(0, emptyList())
        val disabled = settings(2, emptyList())
        assertFalse(missing.profile.configured)
        assertTrue(disabled.profile.configured)
        assertEquals(0, disabled.profile.activeCount)
        disabled.requireSuccessorOf(missing)
    }

    @Test fun rejectsUnknownBanksAndDuplicateTemplates() {
        assertThrows(IllegalArgumentException::class.java) { settings(banks = listOf(refah)) }
        assertThrows(IllegalArgumentException::class.java) { settings(templates = listOf(template, template)) }
        assertThrows(IllegalArgumentException::class.java) { settings(templates = listOf(template,
            template.copy(id = UUID.randomUUID().toString(), sender = "test.bank"))) }
        assertThrows(IllegalArgumentException::class.java) { settings(banks = listOf(bank, bank)) }
        assertThrows(IllegalArgumentException::class.java) { settings(MAX_TEMPLATE_REVISION + 1) }
    }

    @Test fun rejectsUnsafeTemplateAndInvalidDateOrSign() {
        for (invalid in listOf(
            "رمز{amount}\nمانده{balance}\n{date}",
            "برداشت{amount}{balance}\nمانده{date}",
            "برداشت{amount}\nمانده{balance}\n{unknown}\n{date}",
            "برداشت+{amount}\nمانده{balance}\n{date}",
            "حساب12345678\nبرداشت{amount}\nمانده{balance}\n{date}"
        )) assertThrows(IllegalArgumentException::class.java) { template.copy(pattern = invalid) }
        assertThrows(IllegalArgumentException::class.java) { template.copy(dateLayout = null) }
        assertThrows(IllegalArgumentException::class.java) { template.copy(sender = " TEST.BANK") }
    }

    @Test fun rejectsStaleAndConflictingSameRevisionButAcceptsCatalogGrowth() {
        val current = settings(3)
        assertThrows(IllegalArgumentException::class.java) { settings(2).requireSuccessorOf(current) }
        assertThrows(IllegalArgumentException::class.java) {
            settings(3, listOf(template.copy(enabled = false))).requireSuccessorOf(current)
        }
        assertThrows(IllegalArgumentException::class.java) {
            settings(4, emptyList(), listOf(refah)).requireSuccessorOf(current)
        }
        settings(3, banks = listOf(bank, refah)).requireSuccessorOf(current)
        settings(4, listOf(template.copy(enabled = false))).requireSuccessorOf(current)
    }
}
