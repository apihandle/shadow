package com.shadow.agent

import com.shadow.agent.contacts.CallLogEntry
import com.shadow.agent.contacts.ContactEntry
import com.shadow.agent.contacts.ContactsAndCommsEngine
import com.shadow.agent.contacts.RelationshipHint
import com.shadow.agent.contacts.ResolveStatus
import com.shadow.agent.contacts.SmsEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class V1520ContactsCommsTest {

    private val contacts = listOf(
        ContactEntry(1, "Vikash Kushwaha", listOf("9876543210")),
        ContactEntry(2, "Rahul Sharma", listOf("9812344321")),
        ContactEntry(3, "Rahul Verma", listOf("9898769876")),
        ContactEntry(4, "Sunita Devi", listOf("9000011111")),
        ContactEntry(5, "Mummy", listOf("9000022222")),
        ContactEntry(6, "Rohit Kumar", listOf("9000033333"))
    )

    // -- Fuzzy / phonetic Hinglish matching ---------------------------

    @Test
    fun `vikas resolves to vikash phonetically`() {
        val result = ContactsAndCommsEngine.resolve(
            "Vikas ko call karo", listOf(contacts[0])
        )
        assertEquals(ResolveStatus.RESOLVED, result.status)
        assertEquals(
            "Vikash Kushwaha",
            result.match!!.contact.displayName
        )
        assertEquals(
            ContactsAndCommsEngine.phoneticKey("Vikash"),
            ContactsAndCommsEngine.phoneticKey("Vikas")
        )
    }

    @Test
    fun `exact full name beats same first name`() {
        val result = ContactsAndCommsEngine.resolve(
            "Rahul Sharma", contacts
        )
        assertEquals(ResolveStatus.RESOLVED, result.status)
        assertEquals("9812344321", result.match!!.phone)
    }

    @Test
    fun `unknown name is not found never guessed`() {
        val result = ContactsAndCommsEngine.resolve(
            "Zxqwv", contacts
        )
        assertEquals(ResolveStatus.NOT_FOUND, result.status)
        assertNull(result.match)
    }

    // -- Disambiguation: 2+ matches stop ------------------------------

    @Test
    fun `two rahuls are ambiguous with name and last4 prompt`() {
        val result = ContactsAndCommsEngine.resolve(
            "Rahul ko call karo", contacts
        )
        assertEquals(ResolveStatus.AMBIGUOUS, result.status)
        assertNull(result.match)
        assertTrue(result.prompt.contains("Rahul Sharma"))
        assertTrue(result.prompt.contains("…4321"))
        assertTrue(result.prompt.contains("Rahul Verma"))
        assertTrue(result.prompt.contains("…9876"))
        // And a call plan from it is a hard stop.
        val plan = ContactsAndCommsEngine.callPlan(
            result, explicitUserRequest = true
        )
        assertTrue(plan.isBlocked)
    }

    @Test
    fun `last4 hint disambiguates`() {
        val result = ContactsAndCommsEngine.resolve(
            "Rahul", contacts, last4Hint = "9876"
        )
        assertEquals(ResolveStatus.RESOLVED, result.status)
        assertEquals(
            "Rahul Verma", result.match!!.contact.displayName
        )
    }

    @Test
    fun `one contact two numbers is ambiguous`() {
        val twoNumbers = listOf(
            ContactEntry(
                9, "Amit", listOf("9811111111", "9822222222")
            )
        )
        val result = ContactsAndCommsEngine.resolve(
            "Amit", twoNumbers
        )
        assertEquals(ResolveStatus.AMBIGUOUS, result.status)
        assertEquals(2, result.candidates.size)
    }

    // -- Relationship words ---------------------------------------------

    @Test
    fun `mummy resolves via alias saved contact`() {
        val result = ContactsAndCommsEngine.resolve(
            "mummy ko call karo", contacts
        )
        assertEquals(ResolveStatus.RESOLVED, result.status)
        assertEquals("9000022222", result.match!!.phone)
    }

    @Test
    fun `mom and mummy are the same relation`() {
        assertEquals(
            "mother",
            ContactsAndCommsEngine.canonicalRelation("mom")
        )
        assertEquals(
            "mother",
            ContactsAndCommsEngine.canonicalRelation(
                "mummy ko call karo"
            )
        )
        assertEquals(
            "brother",
            ContactsAndCommsEngine.canonicalRelation("bhai")
        )
        // A name containing a relation word is still a name.
        assertNull(
            ContactsAndCommsEngine.canonicalRelation("Rahul bhai")
        )
    }

    @Test
    fun `bhai resolves only through brain relationship hint`() {
        val withoutHint = ContactsAndCommsEngine.resolve(
            "bhai ko call karo", contacts
        )
        assertEquals(ResolveStatus.NOT_FOUND, withoutHint.status)

        val hints = ContactsAndCommsEngine
            .relationshipsFromBrainTexts(
                listOf("User's bhai is named Rohit Kumar")
            )
        assertEquals(1, hints.size)
        val withHint = ContactsAndCommsEngine.resolve(
            "bhai ko call karo", contacts, hints
        )
        assertEquals(ResolveStatus.RESOLVED, withHint.status)
        assertEquals(
            "Rohit Kumar", withHint.match!!.contact.displayName
        )
    }

    @Test
    fun `relationship hint with two same names still stops`() {
        val dupes = contacts + ContactEntry(
            7, "Rohit Singh", listOf("9000044444")
        )
        val result = ContactsAndCommsEngine.resolve(
            "bhai", dupes,
            listOf(RelationshipHint("brother", "Rohit"))
        )
        assertEquals(ResolveStatus.AMBIGUOUS, result.status)
    }

    // -- Resolve by number ----------------------------------------------

    @Test
    fun `resolve by number ignores country and trunk prefix`() {
        for (raw in listOf(
            "+91 98765 43210", "09876543210", "9876543210"
        )) {
            val result = ContactsAndCommsEngine
                .resolveByNumber(raw, contacts)
            assertEquals(
                raw, ResolveStatus.RESOLVED, result.status
            )
            assertEquals(
                "Vikash Kushwaha",
                result.match!!.contact.displayName
            )
        }
        val unknown = ContactsAndCommsEngine.resolveByNumber(
            "9000099999", contacts
        )
        assertEquals(ResolveStatus.NOT_FOUND, unknown.status)
        assertFalse(unknown.prompt.contains("9000099999"))
    }

    // -- Save/edit intents, call/sms plans -------------------------------

    @Test
    fun `save and edit contact intents validate input`() {
        val save = ContactsAndCommsEngine.saveContactIntent(
            "New Dost", "9812345678"
        )
        assertNotNull(save)
        assertEquals("android.intent.action.INSERT", save!!.action)
        assertEquals("New Dost", save.extras["name"])
        assertNull(
            ContactsAndCommsEngine.saveContactIntent("", "98123")
        )
        assertNull(
            ContactsAndCommsEngine.saveContactIntent("X", "abc")
        )
        val edit = ContactsAndCommsEngine.editContactIntent(
            42, newPhone = "9812345678"
        )
        assertNotNull(edit)
        assertTrue(edit!!.uri!!.endsWith("/42"))
        assertNull(ContactsAndCommsEngine.editContactIntent(0))
        // Save plan confirms first, never silent.
        assertTrue(
            ContactsAndCommsEngine
                .saveContactPlan("New Dost", "9812345678")
                .requiresConfirmation
        )
    }

    @Test
    fun `direct call only on explicit request else dialler`() {
        val resolved = ContactsAndCommsEngine.resolve(
            "Vikash Kushwaha", contacts
        )
        val direct = ContactsAndCommsEngine.callPlan(
            resolved, explicitUserRequest = true
        )
        assertEquals(
            "android.intent.action.CALL",
            direct.steps.first().intent!!.action
        )
        assertTrue(direct.isExecutable)
        val draft = ContactsAndCommsEngine.callPlan(
            resolved, explicitUserRequest = false
        )
        assertEquals(
            "android.intent.action.DIAL",
            draft.steps.first().intent!!.action
        )
        assertTrue(draft.requiresConfirmation)
    }

    @Test
    fun `sms is always a draft and secret text confirms`() {
        val resolved = ContactsAndCommsEngine.resolve(
            "Sunita Devi", contacts
        )
        val plan = ContactsAndCommsEngine.smsPlan(
            resolved, "kal aa raha hu"
        )
        assertEquals(
            "android.intent.action.SENDTO",
            plan.steps.first().intent!!.action
        )
        assertTrue(plan.requiresConfirmation)
        val secret = ContactsAndCommsEngine.smsPlan(
            resolved, "mera OTP is 482910"
        )
        assertTrue(secret.summary.contains("confirm"))
    }

    @Test
    fun `call control plans validate action`() {
        assertTrue(
            ContactsAndCommsEngine
                .callControlPlan("speaker_on").isExecutable
        )
        assertTrue(
            ContactsAndCommsEngine
                .callControlPlan("mute").isExecutable
        )
        // End call without explicit request confirms first.
        assertTrue(
            ContactsAndCommsEngine.callControlPlan("end_call")
                .requiresConfirmation
        )
        assertTrue(
            ContactsAndCommsEngine.callControlPlan(
                "end_call", explicitUserRequest = true
            ).isExecutable
        )
        assertTrue(
            ContactsAndCommsEngine
                .callControlPlan("explode").isBlocked
        )
    }

    // -- Call log + SMS redaction -----------------------------------------

    @Test
    fun `call log formats name or masked number`() {
        val lines = ContactsAndCommsEngine.formatCallLog(
            listOf(
                CallLogEntry(
                    "9876543210", "", type = 3, dateMs = 2000
                ),
                CallLogEntry(
                    "9000099999", "", type = 1, dateMs = 1000,
                    durationSec = 95
                )
            ),
            contacts
        )
        assertEquals(2, lines.size)
        assertTrue(lines[0].contains("Vikash Kushwaha"))
        assertTrue(lines[0].contains("missed"))
        assertTrue(lines[1].contains("…9999"))
        assertFalse(lines[1].contains("9000099999"))
        assertTrue(lines[1].contains("1m 35s"))
    }

    @Test
    fun `sms redaction hides otp banking and phone numbers`() {
        val otp = ContactsAndCommsEngine.redactSms(
            "Your OTP is 482910. Do not share."
        )
        assertFalse(otp.contains("482910"))
        val bank = ContactsAndCommsEngine.redactSms(
            "Rs.1,250.00 debited from a/c XX4321"
        )
        assertFalse(bank.contains("1,250"))
        assertFalse(bank.contains("4321"))
        val withPhone = ContactsAndCommsEngine.redactSms(
            "call me on 9876543210 tomorrow"
        )
        assertFalse(withPhone.contains("9876543210"))
        assertTrue(withPhone.contains("…3210"))
    }

    @Test
    fun `sms list withholds sensitive bodies`() {
        val lines = ContactsAndCommsEngine.formatSmsList(
            listOf(
                SmsEntry(
                    "VM-BANK", "OTP is 482910", dateMs = 2,
                    read = false
                ),
                SmsEntry(
                    "Rahul", "kal milte hain", dateMs = 1
                )
            )
        )
        assertFalse(lines[0].contains("482910"))
        assertTrue(lines[0].contains("withheld"))
        assertTrue(lines[1].contains("kal milte hain"))
    }
}
