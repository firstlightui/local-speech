package dev.firstlightui.plugins.speech

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.LocaleList
import android.speech.RecognitionListener
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import com.nativephp.mobile.bridge.BridgeError
import com.nativephp.mobile.bridge.BridgeFunction
import com.nativephp.mobile.bridge.BridgeResponse
import com.nativephp.mobile.utils.NativeActionCoordinator
import org.json.JSONObject
import java.util.IllformedLocaleException
import java.util.Locale
import java.util.UUID

object SpeechFunctions {
    // Serialize bridge calls, permission results and recognizer callbacks on the main looper.
    private val main = Handler(Looper.getMainLooper())
    private var active: Session? = null

    private fun id(parameters: Map<String, Any>) =
        (parameters["id"] as? String)?.takeIf { it.isNotBlank() }
            ?: throw BridgeError.InvalidParameters("id must be a nonempty string")

    class Start(private val activity: FragmentActivity) : BridgeFunction {
        override fun execute(parameters: Map<String, Any>): Map<String, Any> {
            val id = id(parameters)
            val locale = parameters["locale"]?.let { tag ->
                if (tag !is String) throw BridgeError.InvalidParameters("locale must be a string")
                try {
                    Locale.Builder().setLanguageTag(tag).build().toLanguageTag()
                } catch (_: IllformedLocaleException) {
                    throw BridgeError.InvalidParameters("locale must be a BCP 47 language tag")
                }
            }
            main.post {
                when {
                    active == null -> Session(activity, id, locale).also { active = it }.begin()
                    active?.id != id -> failure(activity, id, "busy", "Another transcription session is active.")
                }
            }
            return BridgeResponse.success(mapOf("id" to id))
        }
    }

    class Stop(private val activity: FragmentActivity) : BridgeFunction {
        override fun execute(parameters: Map<String, Any>): Map<String, Any> {
            val id = id(parameters)
            main.post { active?.takeIf { it.id == id }?.stop() }
            return BridgeResponse.success(mapOf("id" to id))
        }
    }

    private fun failure(activity: FragmentActivity, id: String, code: String, message: String) {
        NativeActionCoordinator.dispatchEvent(activity, "FirstlightUI\\Speech\\Events\\SpeechFailed",
            JSONObject().put("id", id).put("code", code).put("message", message).toString())
    }

    private class Session(val activity: FragmentActivity, val id: String, val locale: String?) :
        DefaultLifecycleObserver, RecognitionListener {
        private var permission: ActivityResultLauncher<String>? = null
        private var recognizer: SpeechRecognizer? = null
        private var finishing = false
        private var listening = false
        private val useDefault = Runnable { capture(null) }
        private val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        }
        private val timeout = Runnable { fail("timeout", "Speech recognition timed out.") }
        private val limit = Runnable { stop() }

        private fun foreground() = !activity.isFinishing && !activity.isDestroyed &&
            activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)

        fun begin() {
            if (!foreground()) return interrupt()
            activity.lifecycle.addObserver(this)
            try {
                if (Build.VERSION.SDK_INT < 31 || !SpeechRecognizer.isOnDeviceRecognitionAvailable(activity)) {
                    return unsupported()
                }
                if (activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                    return listen()
                }
                // A late grant after stop must never start this or a later session.
                permission = activity.activityResultRegistry.register(
                    "firstlight.speech.${UUID.randomUUID()}", ActivityResultContracts.RequestPermission()
                ) { granted ->
                    if (active === this) {
                        if (granted) listen() else denied()
                    }
                }
                main.postDelayed(timeout, 30_000)
                permission?.launch(Manifest.permission.RECORD_AUDIO)
            } catch (_: SecurityException) {
                denied()
            } catch (_: RuntimeException) {
                unavailable()
            }
        }

        private fun listen() {
            main.removeCallbacks(timeout)
            if (!foreground()) return interrupt()
            if (Build.VERSION.SDK_INT < 31) return unsupported()
            try {
                // EXTRA_PREFER_OFFLINE alone is advisory. Never create the general recognizer.
                val local = SpeechRecognizer.createOnDeviceSpeechRecognizer(activity)
                recognizer = local
                local.setRecognitionListener(this)
                if (locale != null || Build.VERSION.SDK_INT < 33) return capture(locale)
                // Some providers cannot enumerate models or never answer the query.
                main.postDelayed(useDefault, 1500)
                try {
                    local.checkRecognitionSupport(intent, activity.mainExecutor, object : RecognitionSupportCallback {
                        override fun onSupportResult(support: RecognitionSupport) {
                            val installed = support.installedOnDeviceLanguages.map { Locale.forLanguageTag(it.replace('_', '-')) }
                            val preferred = LocaleList.getDefault()
                            for (i in 0 until preferred.size()) {
                                val wanted = preferred[i]
                                val match = installed.firstOrNull { it == wanted }
                                    ?: installed.firstOrNull { LocaleList.matchesLanguageAndScript(wanted, it) }
                                if (match != null) return capture(match.toLanguageTag())
                            }
                            capture(null)
                        }

                        override fun onError(error: Int) = capture(null)
                    })
                } catch (_: UnsupportedOperationException) {
                    capture(null)
                }
            } catch (_: SecurityException) {
                denied()
            } catch (_: UnsupportedOperationException) {
                unsupported()
            } catch (_: RuntimeException) {
                unavailable()
            }
        }

        private fun capture(tag: String?) {
            if (active !== this || listening) return
            main.removeCallbacks(useDefault)
            if (!foreground()) return interrupt()
            if (tag != null) intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, tag)
            listening = true
            main.postDelayed(limit, 30_000)
            try {
                recognizer?.startListening(intent)
            } catch (_: SecurityException) {
                denied()
            } catch (_: RuntimeException) {
                unavailable()
            }
        }

        fun stop() {
            if (active !== this || finishing) return
            if (!listening) return interrupt()
            val local = recognizer ?: return interrupt()
            onEndOfSpeech()
            try {
                local.stopListening()
            } catch (_: RuntimeException) {
                unavailable()
            }
        }

        override fun onEndOfSpeech() {
            if (active !== this || finishing) return
            finishing = true
            main.removeCallbacks(limit)
            main.postDelayed(timeout, 5_000)
        }

        override fun onStop(owner: LifecycleOwner) = interrupt()
        override fun onDestroy(owner: LifecycleOwner) = interrupt()

        private fun close() {
            active = null
            main.removeCallbacks(useDefault)
            main.removeCallbacks(limit)
            main.removeCallbacks(timeout)
            activity.lifecycle.removeObserver(this)
            permission?.unregister()
            runCatching { recognizer?.destroy() }
            recognizer = null
        }

        private fun fail(code: String, message: String) {
            if (active !== this) return
            close()
            failure(activity, id, code, message)
        }

        private fun interrupt() = fail("interrupted", "Speech recognition was interrupted.")
        private fun unsupported() = fail("unsupported_device", "This device has no on-device speech recognizer.")
        private fun denied() = fail("permission_denied", "Microphone permission is required.")
        private fun unavailable() = fail("unavailable", "The speech recognizer is unavailable.")
        private fun noSpeech() = fail("no_speech", "No speech was recognized.")

        override fun onError(error: Int) {
            when (error) {
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> denied()
                SpeechRecognizer.ERROR_AUDIO -> fail("audio_error", "Could not capture audio.")
                SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> {
                    val language = intent.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE) ?: "the device language"
                    fail("unsupported_locale", "Check the offline speech pack for $language in language settings, or type instead.")
                }
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> noSpeech()
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> fail("busy", "The speech recognizer is busy.")
                SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> fail("timeout", "The speech recognizer timed out.")
                SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_SERVER, SpeechRecognizer.ERROR_SERVER_DISCONNECTED,
                SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> unavailable()
                else -> fail("recognition_error", "Speech recognition failed.")
            }
        }

        override fun onPartialResults(partialResults: Bundle?) = transcript(partialResults, false)
        override fun onResults(results: Bundle?) = transcript(results, true)

        private fun transcript(results: Bundle?, final: Boolean) {
            if (active !== this) return
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()
            if (text.isNullOrEmpty()) {
                if (final) noSpeech()
                return
            }
            if (final) close()
            val event = if (final) "FinalTranscript" else "PartialTranscript"
            NativeActionCoordinator.dispatchEvent(activity, "FirstlightUI\\Speech\\Events\\$event",
                JSONObject().put("id", id).put("text", text).toString())
        }

        override fun onReadyForSpeech(params: Bundle?) = Unit
        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }
}
