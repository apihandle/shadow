package com.shadow.agent

import com.shadow.agent.update.ReleaseInfo
import com.shadow.agent.update.UpdateEvent
import com.shadow.agent.update.UpdateLogic
import com.shadow.agent.update.UpdateState
import com.shadow.agent.update.nextUpdateState
import java.io.ByteArrayInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.3.0 in-app auto-update: compare, parse, SHA, states. */
class UpdateLogicTest {

    private fun release(
        version: String = "1.3.0",
        code: Int? = 5,
        force: Boolean = false
    ) = ReleaseInfo(
        versionName = version, versionCode = code, channel = "STABLE",
        apkUrl = "https://example.com/Shadow.apk",
        sha256 = "a".repeat(64), sizeBytes = 19_000_918L,
        changelog = "notes", rolloutPercentage = 100,
        forceUpdate = force
    )

    @Test
    fun `semver compare handles v prefix`() {
        assertTrue(UpdateLogic.compareVersions("v1.3.0", "1.2.1") > 0)
        assertTrue(UpdateLogic.compareVersions("1.2.1", "v1.3.0") < 0)
        assertEquals(0, UpdateLogic.compareVersions("v1.3.0", "1.3.0"))
        assertTrue(UpdateLogic.compareVersions("1.10.0", "1.9.9") > 0)
        assertTrue(UpdateLogic.compareVersions("2.0", "1.9.9") > 0)
    }

    @Test
    fun `versionCode is authoritative for newer check`() {
        assertTrue(UpdateLogic.isNewer("1.2.1", 4, release()))
        assertFalse(UpdateLogic.isNewer("1.3.0", 5, release()))
        // Lower versionCode never offered even with higher semver.
        assertFalse(
            UpdateLogic.isNewer("1.2.1", 6, release(version = "9.9.9"))
        )
        // No versionCode: semver decides.
        assertTrue(
            UpdateLogic.isNewer("1.2.1", 4, release(code = null))
        )
        assertFalse(
            UpdateLogic.isNewer(
                "1.3.0", 4, release(version = "1.3.0", code = null)
            )
        )
    }

    @Test
    fun `parses real signed API release shape`() {
        val body = """
            {"release":{"id":"x","versionName":"1.3.0","versionCode":5,
            "channel":"STABLE",
            "apkUrl":"https://github.com/apihandle/shadow/releases/download/v1.3.0/Shadow-v1.3.0-universal.apk",
            "sha256":"96AC7A033A688B06D1B8E732353F961F00E831920DAE17E047AA67BDEAB6CDBF",
            "sizeBytes":"19000918","changelogMd":"## Shadow v1.3.0",
            "rolloutPercentage":100,"isForceUpdate":false}}
        """.trimIndent()
        val parsed = UpdateLogic.parseRelease(body)!!
        assertEquals("1.3.0", parsed.versionName)
        assertEquals(5, parsed.versionCode)
        assertEquals(19_000_918L, parsed.sizeBytes)
        assertEquals(100, parsed.rolloutPercentage)
        assertFalse(parsed.forceUpdate)
        assertEquals(
            "96ac7a033a688b06d1b8e732353f961f00e831920dae17e047aa67bdeab6cdbf",
            parsed.sha256
        )
    }

    @Test
    fun `parses aliases and rejects invalid payloads`() {
        val alias = """
            {"release":{"version":"v2.0.0","apkUrl":"https://x/y.apk",
            "sha256":"${"b".repeat(64)}","sizeBytes":123,
            "releaseNotes":"hi","rolloutPercent":50,"forceUpdate":true}}
        """.trimIndent()
        val parsed = UpdateLogic.parseRelease(alias)!!
        assertEquals("2.0.0", parsed.versionName)
        assertTrue(parsed.forceUpdate)
        assertEquals(50, parsed.rolloutPercentage)
        assertNull(UpdateLogic.parseRelease("""{"release":null}"""))
        assertNull(UpdateLogic.parseRelease("not json"))
        assertNull(
            UpdateLogic.parseRelease(
                """{"release":{"versionName":"1.3.0",
                "apkUrl":"http://insecure/x.apk",
                "sha256":"${"a".repeat(64)}"}}"""
            )
        )
    }

    @Test
    fun `parses signing keys shape`() {
        val body = """
            {"keys":[{"kid":"shadow-abc","publicKeyBase64":"AAAA",
            "status":"ACTIVE","algorithm":"Ed25519","createdAt":"x"}]}
        """.trimIndent()
        val keys = UpdateLogic.parseKeys(body)
        assertEquals(1, keys.size)
        assertEquals("shadow-abc", keys[0].kid)
        assertTrue(UpdateLogic.parseKeys("{}").isEmpty())
    }

    @Test
    fun `sha256 match and mismatch`() {
        val bytes = "shadow-apk".toByteArray()
        val hex = UpdateLogic.sha256Hex(bytes)
        assertEquals(64, hex.length)
        assertTrue(UpdateLogic.shaMatches(hex, hex.uppercase()))
        assertFalse(UpdateLogic.shaMatches(hex, "0".repeat(64)))
        assertFalse(UpdateLogic.shaMatches(hex, ""))
        val streamed = UpdateLogic.sha256Hex(
            ByteArrayInputStream(bytes)
        )
        assertEquals(hex, streamed)
    }

    @Test
    fun `update state transitions never skip verification`() {
        var s = UpdateState.IDLE
        s = nextUpdateState(s, UpdateEvent.CHECK_REQUESTED)
        assertEquals(UpdateState.CHECKING, s)
        s = nextUpdateState(s, UpdateEvent.CHECK_AVAILABLE)
        assertEquals(UpdateState.AVAILABLE, s)
        s = nextUpdateState(s, UpdateEvent.DOWNLOAD_REQUESTED)
        assertEquals(UpdateState.DOWNLOADING, s)
        // Cannot jump straight to install.
        assertEquals(
            UpdateState.DOWNLOADING,
            nextUpdateState(s, UpdateEvent.VERIFY_OK)
        )
        s = nextUpdateState(s, UpdateEvent.DOWNLOAD_DONE)
        assertEquals(UpdateState.VERIFYING, s)
        s = nextUpdateState(s, UpdateEvent.VERIFY_FAILED)
        assertEquals(UpdateState.ERROR, s)
        // Retry from error.
        s = nextUpdateState(s, UpdateEvent.DOWNLOAD_REQUESTED)
        assertEquals(UpdateState.DOWNLOADING, s)
        s = nextUpdateState(s, UpdateEvent.DOWNLOAD_CANCELLED)
        assertEquals(UpdateState.AVAILABLE, s)
        s = nextUpdateState(s, UpdateEvent.DISMISSED)
        assertEquals(UpdateState.IDLE, s)
        assertEquals(
            UpdateState.UP_TO_DATE,
            nextUpdateState(
                UpdateState.CHECKING, UpdateEvent.CHECK_UP_TO_DATE
            )
        )
    }

    @Test
    fun `throttle and dismissed banner logic`() {
        val now = 100L * 60 * 60 * 1000
        assertTrue(UpdateLogic.shouldAutoCheck(0L, now))
        assertFalse(UpdateLogic.shouldAutoCheck(now - 1000, now))
        assertTrue(
            UpdateLogic.shouldAutoCheck(
                now - UpdateLogic.AUTO_CHECK_THROTTLE_MS, now
            )
        )
        assertFalse(
            UpdateLogic.shouldShowBanner(release(), "1.3.0", false)
        )
        assertTrue(
            UpdateLogic.shouldShowBanner(release(), "1.3.0", true)
        )
        assertTrue(
            UpdateLogic.shouldShowBanner(
                release(force = true), "1.3.0", false
            )
        )
        assertEquals(50, UpdateLogic.progressPercent(50, 100))
        assertEquals(0, UpdateLogic.progressPercent(5, 0))
    }

    @Test
    fun `kill switch staged and rollout eligibility`() {
        fun rel(
            status: String = "PUBLISHED", kill: Boolean = false,
            rollout: Int = 100, force: Boolean = false,
            minSupported: Int = 1, halted: Boolean = false
        ) = ReleaseInfo(
            versionName = "1.5.22", versionCode = 31, channel = "STABLE",
            apkUrl = "https://example.com/Shadow.apk",
            sha256 = "a".repeat(64), sizeBytes = 1L, changelog = "",
            rolloutPercentage = rollout, forceUpdate = force,
            killSwitched = kill, status = status,
            minSupportedVersionCode = minSupported, autoHalted = halted
        )
        assertTrue(UpdateLogic.isEligibleForInstall(rel(), 99, 30))
        assertFalse(
            UpdateLogic.isEligibleForInstall(rel(kill = true), 0, 30)
        )
        for (status in listOf("STAGED", "DRAFT", "ARCHIVED", "")) {
            assertFalse(
                UpdateLogic.isEligibleForInstall(
                    rel(status = status), 0, 30
                )
            )
        }
        // Deterministic cohort: bucket < rollout only.
        assertTrue(
            UpdateLogic.isEligibleForInstall(rel(rollout = 10), 9, 30)
        )
        assertFalse(
            UpdateLogic.isEligibleForInstall(rel(rollout = 10), 10, 30)
        )
        assertFalse(
            UpdateLogic.isEligibleForInstall(rel(rollout = 0), 0, 30)
        )
        // Force below minSupported bypasses bucket, never kill-switch.
        assertTrue(
            UpdateLogic.isEligibleForInstall(
                rel(rollout = 0, force = true, minSupported = 30),
                99, 29
            )
        )
        assertFalse(
            UpdateLogic.isEligibleForInstall(
                rel(
                    rollout = 0, force = true, minSupported = 30,
                    kill = true
                ), 0, 1
            )
        )
        assertFalse(
            UpdateLogic.isEligibleForInstall(
                rel(rollout = 50, halted = true), 0, 30
            )
        )
    }

    @Test
    fun `parses kill switch status and halted fields`() {
        val body = """{"release":{"versionName":"1.5.22",
            "versionCode":31,"channel":"STABLE",
            "apkUrl":"https://example.com/x.apk",
            "sha256":"${"c".repeat(64)}","sizeBytes":"10",
            "changelogMd":"","rolloutPercentage":25,
            "isForceUpdate":true,"isKillSwitched":true,
            "status":"STAGED","minSupportedVersionCode":28,
            "autoHaltedAt":"2026-12-31T00:00:00.000Z"}}"""
        val parsed = UpdateLogic.parseRelease(body)!!
        assertTrue(parsed.killSwitched)
        assertEquals("STAGED", parsed.status)
        assertEquals(28, parsed.minSupportedVersionCode)
        assertTrue(parsed.autoHalted)
        assertFalse(UpdateLogic.isEligibleForInstall(parsed, 0, 30))
    }

    @Test
    fun `rollout bucket deterministic and pinned root fingerprint`() {
        assertEquals(
            UpdateLogic.rolloutBucketFor("install-seed"),
            UpdateLogic.rolloutBucketFor("install-seed")
        )
        assertTrue(UpdateLogic.rolloutBucketFor("x") in 0..99)
        // Embedded pin is internally consistent (kid + fingerprint
        // both derive from the same raw key).
        assertEquals(
            UpdateLogic.PINNED_ROOT_FINGERPRINT_SHA256,
            UpdateLogic.keyFingerprintSha256(
                UpdateLogic.PINNED_ROOT_PUBLIC_KEY_BASE64
            )
        )
        assertEquals(
            "shadow-" +
                UpdateLogic.PINNED_ROOT_FINGERPRINT_SHA256.take(16),
            UpdateLogic.PINNED_ROOT_KID
        )
        assertTrue(
            UpdateLogic.latestUrl(5, 30)
                .contains("bucket=5&currentVersionCode=30")
        )
        // Missing key status never defaults to trusted ACTIVE.
        val keys = UpdateLogic.parseKeys(
            """{"keys":[{"kid":"k1","publicKeyBase64":"AAAA"}]}"""
        )
        assertEquals("UNKNOWN", keys[0].status)
    }
}
