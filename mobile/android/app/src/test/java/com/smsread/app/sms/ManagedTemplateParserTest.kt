package com.smsread.app.sms

import com.smsread.app.sync.*
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class ManagedTemplateParserTest {
    private val code = "CUSTOM" + "A".repeat(26)
    private val bank = CatalogBank(code, "بانک ساختگی", true)
    private val template = ManagedSmsTemplate(UUID.randomUUID().toString(), code, "TEST.BANK",
        "WITHDRAWAL", "RIAL", "حساب{account}\nبرداشت{amount}\nمانده{balance}\n{date}",
        "JALALI_MONTH_DAY_DASH", true)
    private val body = "حساب۱۲۳۴۵۶۷۸\nبرداشت۲٬۱۳۵٬۰۰۰\nمانده۵۰,۸۱۲,۴۰۰\n09/27-10:51"
    private fun settings(vararg templates: ManagedSmsTemplate, revision: Long = 1L) =
        TemplateSettings(TemplateProfile(revision, true, templates.toList()), listOf(bank))

    @Test fun exactSenderFullTextAndPersianDigits() {
        val result = requireNotNull(ManagedTemplateParser.parse("test.bank",body,settings(template, revision=17)))
        assertEquals(code,result.bankCode)
        assertEquals("WITHDRAWAL",result.direction)
        assertEquals(2135000L,result.amountIrr)
        assertEquals(50812400L,result.balanceIrr)
        assertEquals("****5678",result.accountHint)
        assertEquals("09/27 10:51",result.dateText)
        assertTrue(ManagedTemplateVersion.valid(result.parserVersion))
        assertTrue(result.parserVersion.startsWith("managed-1:17:"))
        assertNull(ManagedTemplateParser.parse("OTHER",body,settings(template)))
        assertNull(ManagedTemplateParser.parse("TEST.BANK ",body,settings(template)))
        assertNull(ManagedTemplateParser.parse("TEST.BANK",body+"\nextra",settings(template)))
        assertNull(ManagedTemplateParser.parse("TEST.BANK",body.replace("۲٬۱۳۵٬۰۰۰","۲٬۱۳٬۰۰۰"),settings(template)))
        assertNull(ManagedTemplateParser.parse("TEST.BANK",body.replace("09/27","07/31"),settings(template)))
        assertNull(ManagedTemplateParser.parse("TEST.BANK",body.replace("10:51","24:51"),settings(template)))
        assertNull(ManagedTemplateParser.parse("TEST.BANK",body.replace("۱۲۳۴۵۶۷۸","۱۲"),settings(template)))
        assertNull(ManagedTemplateParser.parse("TEST.BANK","رمز پویا 123456",settings(template)))
        assertNull(ManagedTemplateParser.parse("TEST.BANK",body,settings(template.copy(enabled=false))))
        assertNull(ManagedTemplateParser.parse("TEST.BANK",body,settings()))
    }

    @Test fun realLayoutsWithSyntheticValues() {
        val layouts = listOf(
            Triple("حساب12345678\nواریز45,100,000\nمانده56,100,000\n05/09/26-12:15",
                template.copy(pattern="حساب{account}\nواریز{amount}\nمانده{balance}\n{date}",
                    direction="DEPOSIT",dateLayout="JALALI_SHORT_YEAR_DASH"),"05/09/26 12:15"),
            Triple("777.888.1134.1\n+390,000,000\n09/27_13:03\nمانده: 1,111,200,000",
                template.copy(pattern="{account}\n+{amount}\n{date}\nمانده: {balance}",
                    direction="DEPOSIT",dateLayout="JALALI_MONTH_DAY_UNDERSCORE"),"09/27 13:03"),
            Triple("بانک رفاه\nحساب 12345678\nکارت10,123,000-\nمانده1,280,000,000\n09/29-10:21",
                template.copy(pattern="بانک رفاه\nحساب {account}\nکارت{amount}-\nمانده{balance}\n{date}"),"09/29 10:21"),
            Triple("بانك صادرات ايران\n 410,090,000-\n حساب:55000\n مانده:82,720,000\n 0927 - 13:03",
                template.copy(pattern="بانک صادرات ایران\n {amount}-\n حساب:{account}\n مانده:{balance}\n {date}",
                    dateLayout="JALALI_COMPACT_MONTH_DAY_DASH"),"09/27 13:03")
        )
        layouts.forEach { (text,t,date) ->
            assertEquals(date,ManagedTemplateParser.parse("TEST.BANK",text,settings(t))?.dateText)
        }
    }

    @Test fun ambiguousSplitsOrOverlappingActiveTemplatesAreRejected() {
        val t = template.copy(pattern="واریز{amount}\nمانده{balance}",direction="DEPOSIT",dateLayout=null)
        val overlapping = t.copy(id=UUID.randomUUID().toString(),pattern="واریز1{amount}\nمانده{balance}")
        val input = "واریز123\nمانده50"
        assertNull(ManagedTemplateParser.parse("TEST.BANK",input,settings(t,overlapping)))
        assertEquals(123L,ManagedTemplateParser.parse("TEST.BANK",input,settings(t,overlapping.copy(enabled=false)))?.amountIrr)
        val ambiguous = t.copy(pattern="واریز{amount}0{balance}\nمانده")
        assertNull(ManagedTemplateParser.parse("TEST.BANK","واریز10203\nمانده",settings(ambiguous)))
    }

    @Test fun rejectsUnsafeTextAndExactMoneyOverflow() {
        val t = template.copy(pattern="واریز{amount}\nمانده{balance}",direction="DEPOSIT",dateLayout=null,unit="TOMAN")
        assertEquals(9007199254740990L,ManagedTemplateParser.parse("TEST.BANK",
            "واریز900719925474099\nمانده0",settings(t))?.amountIrr)
        assertNull(ManagedTemplateParser.parse("TEST.BANK","واریز922337203685477581\nمانده0",settings(t)))
        assertNull(ManagedTemplateParser.parse("TEST.BANK","واریز0\nمانده0",settings(t)))
        val failed = t.copy(pattern="واریز ناموفق{amount}\nمانده{balance}")
        assertNull(ManagedTemplateParser.parse("TEST.BANK","واریز ناموفق10\nمانده99",settings(failed)))
    }

    @Test fun parserVersionContainsRevisionAndTemplateIdentifierWithinWireLimit() {
        val value = ManagedTemplateVersion.forTemplate(MAX_TEMPLATE_REVISION, template.id)
        assertTrue(value.length <= 50)
        assertTrue(ManagedTemplateVersion.valid(value))
        assertFalse(ManagedTemplateVersion.valid("managed-1:0:AAAAAAAAAAAAAAAAAAAAAA"))
        assertFalse(ManagedTemplateVersion.valid("managed-1:9999999999999999:AAAAAAAAAAAAAAAAAAAAAA"))
        assertNotEquals(value,ManagedTemplateVersion.forTemplate(MAX_TEMPLATE_REVISION,UUID.randomUUID().toString()))
    }

    @Test fun enrolledMissingOrCorruptSettingsDoNotFallBack() {
        val unconfigured = TemplateSettings(TemplateProfile(0,false,emptyList()),listOf(bank))
        assertSame(RecognitionMode.Legacy,SmsRecognition.modeFor(false,TemplateCacheRead.Missing))
        assertSame(RecognitionMode.Legacy,SmsRecognition.modeFor(true,
            TemplateCacheRead.Available(CachedTemplateSettings(unconfigured,1))))
        for (invalid in listOf(TemplateCacheRead.Missing,TemplateCacheRead.Foreign,TemplateCacheRead.Invalid))
            assertSame(RecognitionMode.Unavailable,SmsRecognition.modeFor(true,invalid))
        val configuredEmpty = settings()
        assertTrue(SmsRecognition.modeFor(true,TemplateCacheRead.Available(
            CachedTemplateSettings(configuredEmpty,1))) is RecognitionMode.Managed)
    }
}
