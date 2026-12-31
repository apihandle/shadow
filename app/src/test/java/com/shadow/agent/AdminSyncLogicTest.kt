package com.shadow.agent

import com.shadow.agent.accessibility.UiElement
import com.shadow.agent.adminsync.AdminSyncLogic
import com.shadow.agent.adminsync.Ed25519Verifier
import com.shadow.agent.adminsync.SignatureVerdict
import com.shadow.agent.safety.AgentActionType
import com.shadow.agent.safety.PlannedAction
import com.shadow.agent.safety.RiskLevel
import com.shadow.agent.safety.SafetyGate
import com.shadow.agent.update.SigningKeyInfo
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** AdminSync (v1.5.19): signature, ETag, flags, banner, telemetry. */
class AdminSyncLogicTest {

    private fun hex(bytes: String): ByteArray =
        bytes.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun `ed25519 verifier matches RFC 8032 test vector`() {
        val publicKey = hex(
            "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325" +
                "af021a68f707511a"
        )
        val signature = hex(
            "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974" +
                "d873e065224901555fb8821590a33bacc61e39701cf9b46" +
                "bd25bf5f0595bbe24655141438e7a100b"
        )
        assertTrue(
            Ed25519Verifier.verify(
                publicKey, ByteArray(0), signature
            )
        )
        assertFalse(
            Ed25519Verifier.verify(
                publicKey, "tampered".toByteArray(), signature
            )
        )
        assertFalse(
            Ed25519Verifier.verify(
                publicKey, ByteArray(0), ByteArray(64)
            )
        )
        assertFalse(
            Ed25519Verifier.verify(
                ByteArray(32), ByteArray(0), signature
            )
        )
    }

    @Test
    fun `signed payload verification verdicts`() {
        val keyPair = KeyPairGenerator.getInstance("Ed25519")
            .generateKeyPair()
        // X.509 SubjectPublicKeyInfo: raw key is the last 32 bytes.
        val rawPublic = keyPair.public.encoded
            .copyOfRange(keyPair.public.encoded.size - 32,
                keyPair.public.encoded.size)
        val keys = listOf(
            SigningKeyInfo(
                kid = "shadow-test",
                publicKeyBase64 = Base64.getEncoder()
                    .encodeToString(rawPublic),
                status = "ACTIVE"
            )
        )
        val body = """{"remoteConfig":{"duplexBeta":true}}"""
        val timestamp = "1767000000"
        val signature = Signature.getInstance("Ed25519").run {
            initSign(keyPair.private)
            update("$timestamp.$body".toByteArray(Charsets.UTF_8))
            Base64.getEncoder().encodeToString(sign())
        }
        val now = timestamp.toLong()
        assertEquals(
            SignatureVerdict.OK,
            AdminSyncLogic.verifySigned(
                body, "shadow-test", timestamp, signature, keys, now
            )
        )
        assertEquals(
            SignatureVerdict.BAD_SIGNATURE,
            AdminSyncLogic.verifySigned(
                "$body ", "shadow-test", timestamp, signature,
                keys, now
            )
        )
        assertEquals(
            SignatureVerdict.MISSING_HEADERS,
            AdminSyncLogic.verifySigned(
                body, null, timestamp, signature, keys, now
            )
        )
        assertEquals(
            SignatureVerdict.UNKNOWN_KID,
            AdminSyncLogic.verifySigned(
                body, "shadow-other", timestamp, signature,
                keys, now
            )
        )
        assertEquals(
            SignatureVerdict.STALE_TIMESTAMP,
            AdminSyncLogic.verifySigned(
                body, "shadow-test", timestamp, signature, keys,
                now + AdminSyncLogic.MAX_TIMESTAMP_SKEW_SECONDS + 1
            )
        )
    }

    @Test
    fun `etag conditional logic`() {
        assertNull(AdminSyncLogic.conditionalHeader(null))
        assertNull(AdminSyncLogic.conditionalHeader("  "))
        assertEquals(
            "\"abc\"", AdminSyncLogic.conditionalHeader("\"abc\"")
        )
        assertTrue(AdminSyncLogic.isNotModified(304))
        assertFalse(AdminSyncLogic.isNotModified(200))
        assertTrue(
            AdminSyncLogic.etagMatches("\"abc\"", "W/\"abc\"")
        )
        assertFalse(
            AdminSyncLogic.etagMatches("\"abc\"", "\"def\"")
        )
        assertEquals(
            "\"abc\"", AdminSyncLogic.normalizeEtag(" W/\"abc\" ")
        )
    }

    @Test
    fun `remote config flags per-version and force update`() {
        val body = """{"remoteConfig":{
            "defaultModel":"gemini-4-live","duplexBeta":true,
            "wakeWordEnabled":false,"studyModeEnabled":true,
            "hudEnabled":false,"screenControlEnabled":true,
            "safetyEnabled":false,"maintenanceBanner":"Down soon",
            "versionRulesJson":{
              "minSupportedVersionCode":28,
              "forceUpdateBelowVersionCode":26,
              "perVersion":{"27":{"duplexBeta":false}}
            }}}"""
        val config = AdminSyncLogic.parseRemoteConfig(body)!!
        assertEquals("gemini-4-live", config.defaultModel)
        assertFalse(config.duplexBetaFor(27))
        assertTrue(config.duplexBetaFor(28))
        assertTrue(
            AdminSyncLogic.forceUpdateRequired(config, 27)
        )
        assertFalse(
            AdminSyncLogic.forceUpdateRequired(config, 28)
        )
        assertTrue(AdminSyncLogic.rollbackDetected(27, 28))
        assertFalse(AdminSyncLogic.rollbackDetected(28, 28))
        assertFalse(AdminSyncLogic.rollbackDetected(null, 28))
    }

    @Test
    fun `catalog announcements safety rules flags parsing`() {
        val catalog = AdminSyncLogic.parseCatalog(
            """{"models":[{"slug":"m1","name":"Model 1",
            "type":"LLM","downloadUrl":"https://x/m.gguf",
            "sha256":"abc","sizeBytes":"12345","minRamGb":4.0,
            "isFeatured":true},{"slug":"","name":"bad"}]}"""
        )
        assertEquals(1, catalog.size)
        assertEquals(12345L, catalog[0].sizeBytes)

        val announcements = AdminSyncLogic.parseAnnouncements(
            """{"announcements":[{"id":"a1","title":"Hi",
            "bodyMd":"Body","severity":"INFO"}]}"""
        )
        assertEquals("a1", announcements[0].id)

        val rules = AdminSyncLogic.parseSafetyRules(
            """{"version":3,"rules":[
            {"name":"low","category":"CUSTOM",
             "riskLevel":"CONFIRM_REQUIRED","matchType":"KEYWORD",
             "pattern":"send gift","priority":1},
            {"name":"high","category":"CUSTOM",
             "riskLevel":"BLOCKED","matchType":"PACKAGE_NAME",
             "pattern":"com.evil.app","priority":9},
            {"name":"blank","pattern":"  "}]}"""
        )
        assertEquals(2, rules.size)
        assertEquals("high", rules[0].name)

        val flags = AdminSyncLogic.parseFlags(
            """{"flags":[
            {"key":"maintenance_mode","isEnabled":true,
             "minVersionCode":null,"rolloutPercentage":100},
            {"key":"beta","isEnabled":true,"minVersionCode":28,
             "rolloutPercentage":50}]}"""
        )
        assertTrue(
            AdminSyncLogic.flagEnabledFor(flags[0], 27, 99)
        )
        assertFalse(
            AdminSyncLogic.flagEnabledFor(flags[1], 27, 0)
        )
        assertTrue(
            AdminSyncLogic.flagEnabledFor(flags[1], 28, 49)
        )
        assertFalse(
            AdminSyncLogic.flagEnabledFor(flags[1], 28, 50)
        )
    }

    @Test
    fun `banner priority and dismissal`() {
        val announcements = AdminSyncLogic.parseAnnouncements(
            """{"announcements":[{"id":"a1","title":"Hi",
            "bodyMd":"Body","severity":"INFO"}]}"""
        )
        val maintenance = AdminSyncLogic.pickBanner(
            announcements, emptySet(), true, "Down"
        )
        assertEquals("maintenance", maintenance?.id)
        assertFalse(maintenance!!.dismissible)

        val normal = AdminSyncLogic.pickBanner(
            announcements, emptySet(), false, ""
        )
        assertEquals("a1", normal?.id)
        assertTrue(normal!!.dismissible)

        assertNull(
            AdminSyncLogic.pickBanner(
                announcements, setOf("a1"), false, ""
            )
        )
    }

    @Test
    fun `telemetry payloads contain only allowed fields`() {
        val heartbeat = Json.parseToJsonElement(
            AdminSyncLogic.heartbeatPayload(
                "a".repeat(64), 28, 35, "arm64-v8a"
            )
        ).jsonObject
        assertEquals(
            setOf(
                "installHash", "appVersionCode",
                "androidApi", "abi"
            ),
            heartbeat.keys
        )
        val summary = AdminSyncLogic.crashSummary(
            "java.lang.Exception at user@example.com " +
                "token=supersecretvalue123456789\n" +
                "at com.shadow.agent.Main.run(Main.kt:1)"
        )
        assertFalse(summary.contains("user@example.com"))
        assertFalse(summary.contains("supersecretvalue"))
        assertTrue(summary.length <= 500)
        val crash = Json.parseToJsonElement(
            AdminSyncLogic.crashPayload(summary, 28, 35, "arm64-v8a")
        ).jsonObject
        assertEquals(
            setOf(
                "appVersionCode", "androidApi", "abi", "summary"
            ),
            crash.keys
        )
    }

    @Test
    fun `remote safety rules escalate only`() {
        val gate = SafetyGate()
        try {
            SafetyGate.applyRemoteRules(
                listOf(
                    SafetyGate.Companion.RemoteSafetyRule(
                        name = "no gift sends",
                        riskLevel = "BLOCKED",
                        matchType = "KEYWORD",
                        pattern = "send gift",
                        priority = 5
                    ),
                    SafetyGate.Companion.RemoteSafetyRule(
                        name = "evil package",
                        riskLevel = "CONFIRM_REQUIRED",
                        matchType = "PACKAGE_NAME",
                        pattern = "com.evil.app",
                        priority = 1
                    ),
                    SafetyGate.Companion.RemoteSafetyRule(
                        name = "bad regex",
                        riskLevel = "BLOCKED",
                        matchType = "REGEX",
                        pattern = "[unclosed",
                        priority = 9
                    )
                )
            )
            // Invalid regex dropped, valid rules applied.
            assertEquals(2, SafetyGate.remoteRuleCount)
            val blocked = gate.evaluate(
                PlannedAction(AgentActionType.TAP, text = "Send gift"),
                target = null,
                packageName = "com.example"
            )
            assertEquals(RiskLevel.BLOCKED, blocked.level)
            val confirm = gate.evaluate(
                PlannedAction(AgentActionType.TAP, text = "Open"),
                target = null,
                packageName = "com.evil.app"
            )
            assertEquals(RiskLevel.CONFIRM_REQUIRED, confirm.level)
            // Built-in protection unaffected by remote rules.
            val password = gate.evaluate(
                PlannedAction(AgentActionType.TYPE, text = "x"),
                target = UiElement(
                    id = 1, className = "EditText", text = "",
                    contentDesc = "", bounds = android.graphics.Rect(),
                    centerX = 0, centerY = 0, isClickable = true,
                    isEditable = true, isScrollable = false,
                    isCheckable = false, isPassword = true
                ),
                packageName = "com.example"
            )
            assertEquals(RiskLevel.BLOCKED, password.level)
        } finally {
            SafetyGate.applyRemoteRules(emptyList())
        }
        assertEquals(0, SafetyGate.remoteRuleCount)
    }

    @Test
    fun `revoked and unknown-status keys never verify`() {
        val keyPair = KeyPairGenerator.getInstance("Ed25519")
            .generateKeyPair()
        val rawPublic = keyPair.public.encoded.copyOfRange(
            keyPair.public.encoded.size - 32,
            keyPair.public.encoded.size
        )
        val body = """{"flags":[]}"""
        val timestamp = "1767000000"
        val signature = Signature.getInstance("Ed25519").run {
            initSign(keyPair.private)
            update("$timestamp.$body".toByteArray(Charsets.UTF_8))
            Base64.getEncoder().encodeToString(sign())
        }
        for (status in listOf("REVOKED", "UNKNOWN", "")) {
            val keys = listOf(
                SigningKeyInfo(
                    "shadow-test",
                    Base64.getEncoder().encodeToString(rawPublic),
                    status
                )
            )
            assertEquals(
                SignatureVerdict.REVOKED_KEY,
                AdminSyncLogic.verifySigned(
                    body, "shadow-test", timestamp, signature,
                    keys, timestamp.toLong()
                )
            )
        }
        // Fresh payload replay window is one hour, cache cap 7 days.
        val active = listOf(
            SigningKeyInfo(
                "shadow-test",
                Base64.getEncoder().encodeToString(rawPublic),
                "ACTIVE"
            )
        )
        assertEquals(
            SignatureVerdict.STALE_TIMESTAMP,
            AdminSyncLogic.verifySigned(
                body, "shadow-test", timestamp, signature, active,
                timestamp.toLong() +
                    AdminSyncLogic.MAX_TIMESTAMP_SKEW_SECONDS + 1
            )
        )
        assertEquals(
            SignatureVerdict.OK,
            AdminSyncLogic.verifyCached(
                body, "shadow-test", timestamp, signature, active,
                timestamp.toLong() + 2 * 24 * 3600
            )
        )
        assertEquals(
            SignatureVerdict.STALE_TIMESTAMP,
            AdminSyncLogic.verifyCached(
                body, "shadow-test", timestamp, signature, active,
                timestamp.toLong() +
                    AdminSyncLogic.MAX_CACHE_AGE_SECONDS + 1
            )
        )
    }

    @Test
    fun `key list trusted only when signed by pinned root`() {
        val rootPair = KeyPairGenerator.getInstance("Ed25519")
            .generateKeyPair()
        val rootRaw = rootPair.public.encoded.copyOfRange(
            rootPair.public.encoded.size - 32,
            rootPair.public.encoded.size
        )
        val rootB64 = Base64.getEncoder().encodeToString(rootRaw)
        val successorB64 = Base64.getEncoder()
            .encodeToString(ByteArray(32) { 7 })
        val revokedB64 = Base64.getEncoder()
            .encodeToString(ByteArray(32) { 9 })
        val body = """{"keys":[
            {"kid":"root-1","publicKeyBase64":"$rootB64",
             "status":"ROTATING","algorithm":"Ed25519"},
            {"kid":"next-1","publicKeyBase64":"$successorB64",
             "status":"ACTIVE","algorithm":"Ed25519"},
            {"kid":"old-1","publicKeyBase64":"$revokedB64",
             "status":"REVOKED","algorithm":"Ed25519"}]}"""
        val timestamp = "1767000000"
        fun sign(pair: java.security.KeyPair): String =
            Signature.getInstance("Ed25519").run {
                initSign(pair.private)
                update("$timestamp.$body".toByteArray(Charsets.UTF_8))
                Base64.getEncoder().encodeToString(sign())
            }
        val trusted = AdminSyncLogic.trustedKeysFromSignedList(
            body, "root-1", timestamp, sign(rootPair),
            timestamp.toLong(),
            pinnedKid = "root-1", pinnedPublicKeyBase64 = rootB64
        )!!
        // Revoked key dropped; root + successor trusted.
        assertEquals(listOf("root-1", "next-1"), trusted.map { it.kid })
        // Signed by a non-root key: untrusted even if list looks fine.
        val attacker = KeyPairGenerator.getInstance("Ed25519")
            .generateKeyPair()
        assertNull(
            AdminSyncLogic.trustedKeysFromSignedList(
                body, "root-1", timestamp, sign(attacker),
                timestamp.toLong(),
                pinnedKid = "root-1", pinnedPublicKeyBase64 = rootB64
            )
        )
        // Unsigned / wrong kid / stale: untrusted.
        assertNull(
            AdminSyncLogic.trustedKeysFromSignedList(
                body, "root-1", timestamp, null,
                timestamp.toLong(),
                pinnedKid = "root-1", pinnedPublicKeyBase64 = rootB64
            )
        )
        assertNull(
            AdminSyncLogic.trustedKeysFromSignedList(
                body, "next-1", timestamp, sign(rootPair),
                timestamp.toLong(),
                pinnedKid = "root-1", pinnedPublicKeyBase64 = rootB64
            )
        )
        assertNull(
            AdminSyncLogic.trustedKeysFromSignedList(
                body, "root-1", timestamp, sign(rootPair),
                timestamp.toLong() +
                    AdminSyncLogic.MAX_TIMESTAMP_SKEW_SECONDS + 1,
                pinnedKid = "root-1", pinnedPublicKeyBase64 = rootB64
            )
        )
    }
}
