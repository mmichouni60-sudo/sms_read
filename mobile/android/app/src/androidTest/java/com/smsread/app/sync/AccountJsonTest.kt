package com.smsread.app.sync

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class AccountJsonTest {
    private val id = "3b7c8ccc-99c0-45b2-bb2c-17686d2bd4b0"

    @Test fun conflictNeverShowsNumericBalance() {
        val page = AccountJson.accounts(JSONObject("""{
          "accounts":[{"account_id":"$id","bank_code":"MELLI","label":"اصلی",
          "balance_status":"CONFLICT","balance_irr":1234,"as_of_utc":null}],
          "next_cursor":"$id"}"""))
        assertNull(page.items.single().balance)
        assertEquals("CONFLICT", page.items.single().status)
        assertEquals(UUID.fromString(id), page.nextCursor)
    }

    @Test fun confirmedBalanceRetainsLongPrecision() {
        val page = AccountJson.accounts(JSONObject("""{
          "accounts":[{"account_id":"$id","bank_code":"MELLI","label":null,
          "balance_status":"CONFIRMED_SMS","balance_irr":9007199254740993,"as_of_utc":"2025-01-01T10:00:00Z"}],
          "next_cursor":null}"""))
        assertEquals(9007199254740993L, page.items.single().balance)
        assertNull(page.items.single().label)
        assertNull(page.nextCursor)
    }

    @Test fun unassignedTransactionDoesNotInferAccountFromMask() {
        val page = AccountJson.transactions(JSONObject("""{
          "transactions":[{"event_id":"$id","bank_code":"MELLI","direction":"DEPOSIT",
          "amount_irr":1,"balance_irr":null,"account_hint":"****1234","received_at_utc":"2025-01-01T00:00:00Z",
          "occurred_at_utc":null,"occurred_at_jalali":null,"timestamp_source":"RECEIVED",
          "parse_status":"PARSED","account_id":null,"confirmed_occurred_at_utc":null,
          "assignment_revision":3,"account_confirmed":false}],"next_cursor":null}"""))
        val item = page.items.single()
        assertEquals("****1234", item.hint)
        assertNull(item.accountId)
        assertNull(item.bankTime)
        assertNull(item.balance)
        assertEquals(3L, item.assignmentRevision)
        assertFalse(item.accountConfirmed)
    }

    @Test fun blankConfirmationDoesNotSubstituteReceiptTime() {
        assertEquals(0, AccountJson.confirmation(" ").length())
    }

    @Test fun confirmationConvertsExplicitOffsetToUtc() {
        assertEquals("2025-01-01T06:30:00Z", AccountJson.confirmation("2025-01-01T10:00:00+03:30")
            .getString("confirmed_occurred_at_utc"))
    }

    @Test fun confirmationRejectsTimeWithoutOffsetAndFutureTime() {
        for (invalid in listOf("2025-01-01T10:00:00", "2999-01-01T00:00:00Z")) {
            try {
                AccountJson.confirmation(invalid)
                fail("Expected validation failure")
            } catch (_: IllegalArgumentException) {
                // Invalid input.
            } catch (_: java.time.format.DateTimeParseException) {
                // Missing timezone.
            }
        }
    }

    @Test fun accountCreateRetainsExplicitIdAndTrimsLabel() {
        val payload = AccountJson.create(UUID.fromString(id), "MELLI", "  حساب اصلی ")
        assertEquals(id, payload.getString("account_id"))
        assertEquals("حساب اصلی", payload.getString("label"))
        assertEquals("MELLI", payload.getString("bank_code"))
        assertEquals(3, payload.length())
    }

    @Test(expected = IllegalArgumentException::class)
    fun accountCreateRejectsEmptyLabel() {
        AccountJson.create(UUID.fromString(id), "MELLI", " ")
    }

    @Test fun correctionPayloadIncludesExpectedSourceAndRevision() {
        val source = UUID.fromString(id)
        val target = UUID.randomUUID()
        val payload = AccountJson.correction(source, target, 4)
        assertEquals(id, payload.getString("expected_account_id"))
        assertEquals(target.toString(), payload.getString("destination_account_id"))
        assertEquals(4L, payload.getLong("expected_revision"))
        val unlink = AccountJson.correction(source, null, 4)
        assertTrue(unlink.has("destination_account_id"))
        assertTrue(unlink.isNull("destination_account_id"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun correctionRejectsSameAccount() {
        AccountJson.correction(UUID.fromString(id), UUID.fromString(id), 1)
    }

    @Test fun confirmationCarriesRevisionEvenWithoutTime() {
        val payload = AccountJson.confirmation("", 8)
        assertEquals(8L, payload.getLong("expected_revision"))
        assertFalse(payload.has("confirmed_occurred_at_utc"))
    }
}
