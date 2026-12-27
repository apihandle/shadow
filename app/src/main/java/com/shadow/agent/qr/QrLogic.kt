package com.shadow.agent.qr

import java.net.URI
import java.net.URLDecoder

/**
 * Pure QR payload classification (v1.5.8). No Android deps so the
 * phishing/UPI/Wi-Fi rules are unit-tested directly.
 *
 * Safety contract:
 * - URLs are explained (host shown, raw-IP / punycode flagged)
 *   BEFORE anything opens; opening needs a confirmed second call.
 * - UPI: merchant (pn) + amount (am) read out first; handoff to
 *   the user's UPI app is Tier-2, never auto-pay, never PIN.
 * - Wi-Fi: SSID only. The password is parsed solely to be
 *   stripped — it never appears in any summary/result/log.
 */
object QrLogic {

    enum class Kind { URL, UPI, WIFI, TEXT }

    data class QrPayload(
        val kind: Kind,
        val raw: String,
        val host: String = "",
        val suspicious: Boolean = false,
        val suspicionReasons: List<String> = emptyList(),
        val merchant: String = "",
        val amount: String = "",
        val currency: String = "",
        val payeeVpa: String = "",
        val ssid: String = "",
        val wifiSecurity: String = "",
        val text: String = ""
    ) {
        /** True when opening needs explicit user confirmation. */
        val needsConfirmation: Boolean
            get() = kind == Kind.URL || kind == Kind.UPI
    }

    fun classify(payload: String): QrPayload {
        val raw = payload.trim()
        return when {
            raw.startsWith("upi://", ignoreCase = true) ->
                parseUpi(raw)
            raw.startsWith("WIFI:", ignoreCase = true) ->
                parseWifi(raw)
            raw.startsWith("http://", ignoreCase = true) ||
                raw.startsWith("https://", ignoreCase = true) ->
                parseUrl(raw)
            else -> QrPayload(
                kind = Kind.TEXT, raw = raw,
                text = raw.take(MAX_TEXT_CHARS)
            )
        }
    }

    private fun parseUrl(raw: String): QrPayload {
        val host = runCatching { URI(raw).host }
            .getOrNull()?.lowercase().orEmpty()
        val reasons = mutableListOf<String>()
        if (host.isBlank()) reasons += "host samajh nahi aaya"
        if (isRawIpHost(host)) {
            reasons += "raw IP address wala link hai"
        }
        if (host.split('.').any { it.startsWith("xn--") }) {
            reasons += "punycode host hai (nakli naam jaisa " +
                "dikha sakta hai)"
        }
        if (raw.startsWith("http://", ignoreCase = true)) {
            reasons += "http hai, https nahi (secure nahi)"
        }
        if (raw.contains('@')) {
            reasons += "link me @ hai, asli host chhupa ho sakta hai"
        }
        return QrPayload(
            kind = Kind.URL, raw = raw, host = host,
            suspicious = reasons.isNotEmpty(),
            suspicionReasons = reasons
        )
    }

    /** IPv4 dotted quad or bracketed/colon IPv6 literal. */
    fun isRawIpHost(host: String): Boolean {
        if (host.isBlank()) return false
        if (host.contains(':')) return true
        val parts = host.split('.')
        return parts.size == 4 && parts.all { part ->
            part.isNotEmpty() && part.all { it.isDigit() } &&
                (part.toIntOrNull() ?: 256) in 0..255
        }
    }

    private fun parseUpi(raw: String): QrPayload {
        val query = raw.substringAfter('?', "")
        val params = query.split('&').mapNotNull { pair ->
            val key = pair.substringBefore('=', "")
                .trim().lowercase()
            if (key.isBlank()) {
                null
            } else {
                key to decode(pair.substringAfter('=', ""))
            }
        }.toMap()
        return QrPayload(
            kind = Kind.UPI, raw = raw,
            merchant = params["pn"].orEmpty().take(80),
            amount = params["am"].orEmpty().take(20),
            currency = params["cu"].orEmpty().ifBlank { "INR" },
            payeeVpa = params["pa"].orEmpty().take(80)
        )
    }

    private fun parseWifi(raw: String): QrPayload {
        // WIFI:T:WPA;S:MyNet;P:secret;H:false;;
        // Fields split on unescaped ';', key:value, backslash
        // escapes the next char inside values.
        val body = raw.substring(5)
        val fields = mutableMapOf<String, String>()
        var i = 0
        while (i < body.length) {
            var key = ""
            while (i < body.length && body[i] != ':' &&
                body[i] != ';'
            ) {
                key += body[i]; i++
            }
            if (i >= body.length || body[i] == ';') {
                i++; continue
            }
            i++ // ':'
            val value = StringBuilder()
            while (i < body.length && body[i] != ';') {
                if (body[i] == '\\' && i + 1 < body.length) {
                    i++
                }
                value.append(body[i]); i++
            }
            i++ // ';'
            if (key.isNotBlank()) {
                fields[key.trim().uppercase()] = value.toString()
            }
        }
        // P (password) is deliberately never copied out.
        return QrPayload(
            kind = Kind.WIFI, raw = raw,
            ssid = fields["S"].orEmpty().take(64),
            wifiSecurity = fields["T"].orEmpty().take(16)
        )
    }

    private fun decode(value: String): String = runCatching {
        URLDecoder.decode(value, "UTF-8")
    }.getOrDefault(value)

    /**
     * User/model-facing explanation. Never contains a Wi-Fi
     * password; UPI/URL summaries end with the confirmation ask.
     */
    fun summary(payload: QrPayload): String = when (payload.kind) {
        Kind.URL -> buildString {
            append("Ye QR ek website link hai: host ")
            append(payload.host.ifBlank { "(unknown)" })
            append(".")
            if (payload.suspicious) {
                append(" Warning: ")
                append(payload.suspicionReasons.joinToString("; "))
                append(".")
            }
            append(
                " Link abhi khola NAHI hai. User ko host batao" +
                    " aur poochho kholun ya nahi; haan bole tabhi" +
                    " scan_qr_code confirmed=true se dobara call" +
                    " karo."
            )
        }
        Kind.UPI -> buildString {
            append("Ye UPI payment QR hai. Merchant: ")
            append(payload.merchant.ifBlank { "(naam nahi diya)" })
            if (payload.payeeVpa.isNotBlank()) {
                append(" (").append(payload.payeeVpa).append(")")
            }
            append(". Amount: ")
            append(
                if (payload.amount.isBlank()) {
                    "QR me fix nahi hai"
                } else {
                    "${payload.amount} ${payload.currency}"
                }
            )
            append(
                ". Payment abhi shuru NAHI kiya. User ko merchant" +
                    " aur amount bolkar sunao; haan bole tabhi" +
                    " scan_qr_code confirmed=true call karo — tab" +
                    " unki UPI app khulegi, PIN/payment wo khud" +
                    " karenge. Nova kabhi auto-pay nahi karta."
            )
        }
        Kind.WIFI -> "Ye Wi-Fi QR hai. Network (SSID): " +
            payload.ssid.ifBlank { "(naam nahi diya)" } +
            if (payload.wifiSecurity.isNotBlank()) {
                " (${payload.wifiSecurity})"
            } else {
                ""
            } +
            ". Password jaanboojh kar nahi padha/dikhaya gaya." +
            " Wi-Fi settings panel khol raha hun — connect user" +
            " khud karega."
        Kind.TEXT -> "QR me text mila: " + payload.text
    }

    const val MAX_TEXT_CHARS = 1000
}
