package com.shadow.agent.ocr

import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/**
 * On-device Hindi/English OCR (v1.5.7) via unbundled Google Play
 * Services ML Kit Text Recognition v2:
 * play-services-mlkit-text-recognition (Latin) +
 * play-services-mlkit-text-recognition-devanagari (Hindi).
 * Models live in Play Services (~260 KB APK overhead per script),
 * never in the APK.
 *
 * RAM-only: the caller hands over a bitmap, this engine recycles
 * it in finally {} on every path, and nothing touches disk. The
 * result is classified with [OcrLogic] so the caller can fall
 * back to the vision-JPEG path when the unbundled model is not
 * downloaded yet or recognition fails.
 */
object NovaOcrEngine {

    data class Result(
        val kind: OcrLogic.OutcomeKind,
        /** Raw recognized text; redact before showing the model. */
        val text: String = "",
        val detail: String = ""
    )

    /**
     * Recognizes text in [bitmap] and ALWAYS recycles it.
     * Never throws: failures come back as [Result.kind] FAILED or
     * MODEL_UNAVAILABLE for the caller's vision fallback.
     */
    suspend fun recognize(
        bitmap: Bitmap,
        script: OcrLogic.Script
    ): Result = withContext(Dispatchers.Default) {
        val recognizer = try {
            when (script) {
                OcrLogic.Script.LATIN -> TextRecognition.getClient(
                    TextRecognizerOptions.DEFAULT_OPTIONS
                )
                OcrLogic.Script.DEVANAGARI ->
                    TextRecognition.getClient(
                        DevanagariTextRecognizerOptions.Builder()
                            .build()
                    )
            }
        } catch (error: Exception) {
            bitmap.recycle()
            return@withContext failure(error)
        }
        try {
            val image = InputImage.fromBitmap(bitmap, 0)
            val text = suspendCancellableCoroutine<String> { cont ->
                recognizer.process(image)
                    .addOnSuccessListener { visionText ->
                        if (cont.isActive) {
                            cont.resume(visionText.text)
                        }
                    }
                    .addOnFailureListener { error ->
                        if (cont.isActive) {
                            cont.resumeWith(
                                kotlin.Result.failure(error)
                            )
                        }
                    }
            }
            Result(
                kind = OcrLogic.classify(
                    text, failed = false, modelUnavailable = false
                ),
                text = text
            )
        } catch (error: Exception) {
            failure(error)
        } finally {
            runCatching { recognizer.close() }
            bitmap.recycle()
        }
    }

    private fun failure(error: Exception): Result {
        val detail = listOfNotNull(
            error.javaClass.simpleName, error.message
        ).joinToString(": ")
        val unavailable = OcrLogic.looksLikeModelUnavailable(detail)
        return Result(
            kind = OcrLogic.classify(
                text = null,
                failed = true,
                modelUnavailable = unavailable
            ),
            detail = detail
        )
    }
}
