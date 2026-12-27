package com.shadow.agent.qr

import android.app.Activity
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/**
 * Zero-permission QR scanner (v1.5.8): Google Play Services code
 * scanner UI. Nova never requests CAMERA for this, frames stay
 * inside Play Services, nothing is stored. Unavailable Play
 * Services / user cancel return an honest failure string.
 */
object NovaQrScanner {

    sealed interface ScanResult {
        data class Scanned(val payload: String) : ScanResult
        data class Failed(val reason: String) : ScanResult
    }

    suspend fun scan(activity: Activity): ScanResult =
        withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { continuation ->
                val options = GmsBarcodeScannerOptions.Builder()
                    .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
                    .enableAutoZoom()
                    .build()
                val scanner = runCatching {
                    GmsBarcodeScanning.getClient(activity, options)
                }.getOrElse {
                    continuation.resume(
                        ScanResult.Failed(
                            "QR scanner is phone par available " +
                                "nahi hai (Google Play Services " +
                                "chahiye). Camera permission nahi " +
                                "mangi gayi."
                        )
                    )
                    return@suspendCancellableCoroutine
                }
                scanner.startScan()
                    .addOnSuccessListener { barcode ->
                        val value = barcode.rawValue
                            ?.trim().orEmpty()
                        if (continuation.isActive) {
                            continuation.resume(
                                if (value.isBlank()) {
                                    ScanResult.Failed(
                                        "QR padha gaya lekin " +
                                            "usme text nahi mila."
                                    )
                                } else {
                                    ScanResult.Scanned(value)
                                }
                            )
                        }
                    }
                    .addOnCanceledListener {
                        if (continuation.isActive) {
                            continuation.resume(
                                ScanResult.Failed(
                                    "QR scan cancel kar diya gaya."
                                )
                            )
                        }
                    }
                    .addOnFailureListener { error ->
                        if (continuation.isActive) {
                            continuation.resume(
                                ScanResult.Failed(
                                    "QR scan nahi ho paya: " +
                                        (error.message
                                            ?: "Play Services " +
                                            "scanner error") +
                                        ". Camera permission " +
                                        "nahi mangi gayi."
                                )
                            )
                        }
                    }
            }
        }
}
