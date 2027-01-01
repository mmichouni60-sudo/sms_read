package com.smsread.app.data

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.smsread.app.OfflineSmsPresentation
import com.smsread.app.BankDisplay
import com.smsread.app.sms.*
import com.smsread.app.sync.*
import java.security.KeyStore
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.security.SecureRandom
import java.time.Instant
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class OfflineSmsTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "offline-list-" + UUID.randomUUID() + ".db"
    private val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
    private lateinit var db: SmsDatabase
    private lateinit var dao: SmsEventDao

    @Before fun setup() {
        System.loadLibrary("sqlcipher")
        db = Room.databaseBuilder(context, SmsDatabase::class.java, name)
            .openHelperFactory(SupportOpenHelperFactory(key.copyOf())).build()
        dao = db.events()
    }
    @After fun cleanup() {
        db.close()
        context.deleteDatabase(name)
        key.fill(0)
    }
    private fun event(id: String, millis: Long, sync: String = "PENDING", parsed: String = "PARSED") =
        SmsEvent(id, "test", "synthetic raw", millis, "MELLAT", "DEPOSIT", 500000L, 8500000L,
            "****1234", "1404/09/27 10:30", parsed, syncStatus = sync, parserVersion = "prototype-2")

    @Test fun emptyDatabaseHasZeroCounts() = runBlocking {
        assertEquals(LocalSmsStats(0, 0, 0, 0, 0), dao.observeLocalStats().first())
        assertTrue(dao.observeLocalPage(null, null, 26).first().isEmpty())
    }

    @Test fun localReadWorksWithoutEnrollmentAndPreservesWirePayload() = runBlocking {
        val pending = event("a", 100)
        dao.insert(pending)
        dao.insert(event("b", 200, "ACKED"))
        dao.insert(event("c", 300, "REJECTED"))
        dao.insert(event("d", 400, "PENDING", "UNPARSED"))
        assertEquals(LocalSmsStats(4, 3, 2, 1, 1), dao.observeLocalStats().first())
        val items = dao.observeLocalPage(null, null, 26).first()
        assertEquals(listOf("d", "c", "b", "a"), items.map { it.eventId })
        val row = items.last()
        assertEquals("MELLAT", row.bankCode)
        assertEquals(500000L, row.amountIrr)
        assertEquals(8500000L, row.balanceIrr)
        assertEquals("****1234", row.accountHint)
        assertEquals(listOf(pending), dao.pending())
        dao.acknowledge(listOf("a"))
        assertEquals(LocalSmsStats(4, 3, 1, 2, 1), dao.observeLocalStats().first())
        assertTrue(dao.pending().isEmpty())
        assertEquals("ACKED", dao.observeLocalPage(null, null, 26).first().last().syncStatus)
    }

    @Test fun keysetPagingHandlesEqualTimestampsAndNewMessages() = runBlocking {
        listOf(event("a", 100), event("b", 200), event("c", 200), event("d", 200), event("e", 300))
            .forEach { dao.insert(it) }
        val first = dao.observeLocalPage(null, null, 2).first()
        assertEquals(listOf("e", "d"), first.map { it.eventId })
        dao.insert(event("new", 400))
        val anchor = first.last()
        val second = dao.observeLocalPage(anchor.receivedAtMillis, anchor.eventId, 2).first()
        assertEquals(listOf("c", "b"), second.map { it.eventId })
        val last = second.last()
        assertEquals(listOf("a"), dao.observeLocalPage(last.receivedAtMillis, last.eventId, 2).first().map { it.eventId })
        assertEquals("new", dao.observeLocalPage(null, null, 2).first().first().eventId)
    }

    @Test fun filtersCombineAcrossAllStoredRowsBeforePagination() = runBlocking {
        listOf(
            event("a", 100).copy(bankCode = "REFAH", direction = "WITHDRAWAL"),
            event("b", 200).copy(bankCode = "REFAH", direction = "WITHDRAWAL"),
            event("c", 200).copy(bankCode = "REFAH", direction = "WITHDRAWAL"),
            event("d", 200).copy(bankCode = "REFAH", direction = "DEPOSIT"),
            event("e", 300).copy(bankCode = "MELLAT", direction = "WITHDRAWAL"),
            event("f", 400)
        ).forEach { dao.insert(it) }
        assertEquals(6L, dao.observeLocalFilteredCount(null, null).first())
        assertEquals(4L, dao.observeLocalFilteredCount("REFAH", null).first())
        assertEquals(4L, dao.observeLocalFilteredCount(null, "WITHDRAWAL").first())
        assertEquals(3L, dao.observeLocalFilteredCount("REFAH", "WITHDRAWAL").first())
        val page = dao.observeLocalPage(null, null, 2, "REFAH", "WITHDRAWAL").first()
        assertEquals(listOf("c", "b"), page.map { it.eventId })
        val anchor = page.last()
        assertEquals(listOf("a"), dao.observeLocalPage(anchor.receivedAtMillis, anchor.eventId, 2,
            "REFAH", "WITHDRAWAL").first().map { it.eventId })
        assertEquals(0L, dao.observeLocalFilteredCount("MELLI", null).first())
        assertTrue(dao.observeLocalPage(null, null, 25, "MELLI", null).first().isEmpty())
        assertEquals(6L, dao.observeLocalStats().first().total)
        assertEquals(6, dao.pending().size)
    }

    @Test fun filterCountAndPageUpdateForMatchingNewSms() = runBlocking {
        dao.insert(event("ignored", 100))
        val count = async { withTimeout(10000) {
            dao.observeLocalFilteredCount("REFAH", "WITHDRAWAL").first { it == 1L }
        } }
        val rows = async { withTimeout(10000) {
            dao.observeLocalPage(null, null, 25, "REFAH", "WITHDRAWAL").first { it.size == 1 }
        } }
        dao.insert(event("matching", 200).copy(bankCode = "REFAH", direction = "WITHDRAWAL"))
        assertEquals(1L, count.await())
        assertEquals("matching", rows.await().single().eventId)
        assertEquals(2L, dao.observeLocalStats().first().total)
    }

    @Test fun observingStatsAndRowsDetectsNewSmsAndSyncChanges() = runBlocking {
        val changedStats = async { withTimeout(10000) { dao.observeLocalStats().first { it.total == 1L } } }
        val changedPage = async { withTimeout(10000) { dao.observeLocalPage(null, null, 26).first { it.size == 1 } } }
        dao.insert(event("a", 100))
        assertEquals(1L, changedStats.await().parsed)
        assertEquals("PENDING", changedPage.await().single().syncStatus)
        val synced = async { withTimeout(10000) {
            dao.observeLocalPage(null, null, 26).first { it.singleOrNull()?.syncStatus == "ACKED" }
        } }
        dao.recordAttempt(listOf("a"))
        dao.acknowledge(listOf("a"))
        assertEquals(1, synced.await().single().attemptCount)
    }

    @Test fun previewUsesRealParserButNeverPersistsOrQueues() = runBlocking {
        val now = Instant.parse("2026-12-18T12:00:00Z")
        val preview = OfflineSmsPresentation.preview("test", OfflineSmsPresentation.SAMPLE, now)
        assertTrue(preview.contains("شناسایی شد"))
        assertTrue(preview.contains("بانک: ملت"))
        assertTrue(preview.contains("واریز"))
        assertTrue(preview.contains("****1234"))
        assertTrue(preview.contains("1404/09/27 10:30"))
        assertTrue(preview.contains("ذخیره نشده"))
        assertTrue(OfflineSmsPresentation.preview("test", "بانک ملت رمز 1234", now).contains("شناسایی نشد"))
        assertTrue(OfflineSmsPresentation.preview("", "پیام عادی", now).contains("شناسایی نشد"))
        assertEquals(LocalSmsStats(0, 0, 0, 0, 0), dao.observeLocalStats().first())
        assertTrue(dao.pending().isEmpty())
    }

    @Test fun managedOfflineCaptureAndPreviewPreservePendingPayloadAcrossProfileChanges() = runBlocking {
        val prefs = "managed_capture_ci_" + UUID.randomUUID().toString()
        val alias = prefs + "_key"
        val cache = TemplateProfileStore(context, prefs, alias)
        val credentials = SyncCredentials("https://example.invalid", UUID.randomUUID().toString(), "synthetic-token")
        val bank = CatalogBank("CUSTOM" + "C".repeat(26), "بانک ساختگی", true)
        val template = ManagedSmsTemplate(UUID.randomUUID().toString(), bank.code, "TEST.BANK",
            "DEPOSIT", "TOMAN", "واریز{amount}\nمانده{balance}\nحساب{account}", null, true)
        val profile = TemplateSettings(TemplateProfile(1, true, listOf(template)), listOf(bank))
        try {
            cache.save(credentials, profile, 100L)
            val mode = SmsRecognition.modeFor(true,cache.read(credentials))
            val body = "واریز۱۲۳,۴۰۰\nمانده۵۶۷,۸۰۰\nحساب12345678"
            val at = Instant.parse("2026-12-18T12:00:00Z")
            val shown = OfflineSmsPresentation.preview("TEST.BANK",body,at,mode=mode)
            assertTrue(shown.contains("بانک ساختگی"))
            assertTrue(shown.contains("****5678"))
            assertEquals(0L,dao.observeLocalStats().first().total)
            val recognized = requireNotNull(SmsRecognition.event("TEST.BANK",body,at.toEpochMilli(),mode,emptyMap()))
            assertEquals(1234000L,recognized.amountIrr)
            assertEquals(5678000L,recognized.balanceIrr)
            dao.insert(recognized)
            val payload = SyncPayload.transaction(recognized).toString()
            cache.save(credentials,TemplateSettings(TemplateProfile(2,true,emptyList()),listOf(bank)),200L)
            val disabled = SmsRecognition.modeFor(true,cache.read(credentials))
            assertNull(SmsRecognition.event("TEST.BANK",body,at.toEpochMilli(),disabled,emptyMap()))
            assertNull(SmsRecognition.event("TEST.BANK",body,at.toEpochMilli(),
                SmsRecognition.modeFor(true,TemplateCacheRead.Invalid),emptyMap()))
            assertEquals(listOf(recognized),dao.pending())
            assertEquals(payload,SyncPayload.transaction(dao.pending().single().copy(attemptCount=5)).toString())
            assertEquals(listOf(bank.code),dao.observeLocalBankCodes().first())
            val row = dao.observeLocalPage(null,null,25,bank.code,"DEPOSIT").first().single()
            assertTrue(OfflineSmsPresentation.row(row,BankDisplay.names(listOf(bank))).contains("بانک ساختگی"))
            assertTrue(BankDisplay.filters(BankDisplay.names(listOf(bank))).any { it.first == bank.code && it.second == bank.displayName })
            assertTrue(BankDisplay.filters(BankDisplay.builtIn,listOf(bank.code)).any { it.first == bank.code })
        } finally {
            context.getSharedPreferences(prefs, android.content.Context.MODE_PRIVATE).edit().clear().commit()
            KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(alias) }
        }
        Unit
    }

    @Test fun presentationNeverShowsFullAccountHintOrClaimsBankVerification() {
        val item = LocalSmsSummary("a", 100, "MELLAT", "DEPOSIT", 500000, 8500000,
            "1234567890123456", null, "PARSED", "PENDING", 0)
        val shown = OfflineSmsPresentation.row(item)
        assertFalse(shown.contains("1234567890123456"))
        assertTrue(shown.contains("مانده اعلامی پیامک"))
        assertTrue(shown.contains("در انتظار ارسال"))
        assertTrue(shown.contains("نشانه حساب: نامشخص"))
    }
}
