package dev.firstlightui.plugins.speech

import android.Manifest.permission.RECORD_AUDIO
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.fragment.app.FragmentActivity
import com.nativephp.mobile.bridge.BridgeError
import com.nativephp.mobile.utils.NativeActionCoordinator.events
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import java.time.Duration
import java.util.concurrent.Executor

@Implements(SpeechRecognizer::class)
class FakeRecognizer {
    companion object {
        var available = true
        var installed: List<String>? = emptyList()
        val created = mutableListOf<FakeRecognizer>()

        @JvmStatic @Implementation(minSdk = 31)
        fun isOnDeviceRecognitionAvailable(context: Context) = available

        @JvmStatic @Implementation(minSdk = 31)
        fun createOnDeviceSpeechRecognizer(context: Context): SpeechRecognizer =
            Shadow.newInstanceOf(SpeechRecognizer::class.java).also { created.add(Shadow.extract(it)) }

        @JvmStatic @Implementation
        fun createSpeechRecognizer(context: Context): SpeechRecognizer = error("Network-capable recognizer")
    }

    lateinit var listener: RecognitionListener
    lateinit var intent: Intent
    var stops = 0
    var destroyed = false

    @Implementation fun setRecognitionListener(value: RecognitionListener) { listener = value }
    @Implementation(minSdk = 33)
    fun checkRecognitionSupport(value: Intent, executor: Executor, callback: RecognitionSupportCallback) {
        val languages = installed ?: return
        executor.execute {
            callback.onSupportResult(RecognitionSupport.Builder().setInstalledOnDeviceLanguages(languages).build())
        }
    }
    fun started() = ::intent.isInitialized
    @Implementation fun startListening(value: Intent) { intent = value }
    @Implementation fun stopListening() { stops++ }
    @Implementation fun destroy() { destroyed = true }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], shadows = [FakeRecognizer::class])
class SpeechFunctionsTest {
    private val controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
    private val activity = controller.get()
    private val main = shadowOf(Looper.getMainLooper())
    private val prefix = "FirstlightUI\\Speech\\Events\\"

    @Before fun setup() {
        events.clear()
        FakeRecognizer.created.clear()
        FakeRecognizer.available = true
        FakeRecognizer.installed = emptyList()
        shadowOf(activity.application).grantPermissions(RECORD_AUDIO)
    }

    @After fun teardown() { controller.close() }

    private fun start(id: String = "a") {
        assertEquals(mapOf("id" to id), SpeechFunctions.Start(activity).execute(mapOf("id" to id)))
        main.idle()
    }

    private fun stop(id: String = "a") {
        assertEquals(mapOf("id" to id), SpeechFunctions.Stop(activity).execute(mapOf("id" to id)))
        main.idle()
    }

    private fun results(text: String) = Bundle().apply {
        putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf(text, "alternative"))
    }

    private fun failure(code: String, id: String = "a") {
        val (event, payload) = events.last()
        assertEquals(prefix + "SpeechFailed", event)
        assertEquals(id, payload.getString("id"))
        assertEquals(code, payload.getString("code"))
        assertTrue(payload.getString("message").isNotBlank())
    }

    @Test fun invalidRequestsNeverQueue() {
        assertThrows(BridgeError.InvalidParameters::class.java) {
            SpeechFunctions.Start(activity).execute(mapOf("id" to "a", "locale" to "en_AU"))
        }
        assertThrows(BridgeError.InvalidParameters::class.java) {
            SpeechFunctions.Stop(activity).execute(mapOf("id" to " "))
        }
        main.idle()
        assertTrue(FakeRecognizer.created.isEmpty())
    }

    @Test @Config(sdk = [29]) fun olderAndroidCannotFallBack() {
        start()
        failure("unsupported_device")
        assertTrue(FakeRecognizer.created.isEmpty())
    }

    @Test fun unsupportedDeviceDoesNotAskForAudio() {
        shadowOf(activity.application).denyPermissions(RECORD_AUDIO)
        FakeRecognizer.available = false
        start()
        failure("unsupported_device")
        assertNull(shadowOf(activity).lastRequestedPermission)
    }

    @Test fun denialDoesNotStartCapture() {
        shadowOf(activity.application).denyPermissions(RECORD_AUDIO)
        start()
        val first = shadowOf(activity).lastRequestedPermission
        assertArrayEquals(arrayOf(RECORD_AUDIO), first.requestedPermissions)
        activity.onRequestPermissionsResult(first.requestCode, first.requestedPermissions,
            intArrayOf(PackageManager.PERMISSION_DENIED))
        failure("permission_denied")
        assertTrue(FakeRecognizer.created.isEmpty())
    }

    @Test fun stoppingDuringPermissionIgnoresLateGrant() {
        shadowOf(activity.application).denyPermissions(RECORD_AUDIO)
        start()
        val request = shadowOf(activity).lastRequestedPermission
        stop()
        failure("interrupted")
        shadowOf(activity.application).grantPermissions(RECORD_AUDIO)
        activity.onRequestPermissionsResult(request.requestCode, request.requestedPermissions,
            intArrayOf(PackageManager.PERMISSION_GRANTED))
        main.idle()
        assertTrue(FakeRecognizer.created.isEmpty())
        assertEquals(1, events.size)
    }

    @Test fun unansweredPermissionExpires() {
        shadowOf(activity.application).denyPermissions(RECORD_AUDIO)
        start()
        main.idleFor(Duration.ofSeconds(30))
        failure("timeout")
        assertTrue(FakeRecognizer.created.isEmpty())
    }

    @Test fun grantStartsRequestedLocaleAndBackgroundReleasesMicrophone() {
        shadowOf(activity.application).denyPermissions(RECORD_AUDIO)
        SpeechFunctions.Start(activity).execute(mapOf("id" to "a", "locale" to "fr-CA"))
        main.idle()
        val request = shadowOf(activity).lastRequestedPermission
        shadowOf(activity.application).grantPermissions(RECORD_AUDIO)
        activity.onRequestPermissionsResult(request.requestCode, request.requestedPermissions,
            intArrayOf(PackageManager.PERMISSION_GRANTED))
        val local = FakeRecognizer.created.single()
        assertEquals("fr-CA", local.intent.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE))
        controller.pause().stop()
        assertTrue(local.destroyed)
        local.listener.onResults(results("late"))
        failure("interrupted")
        assertEquals(1, events.size)
    }

    @Test @Config(sdk = [31]) fun android12LeavesLanguageToLocalProvider() {
        start()
        assertFalse(FakeRecognizer.created.single().intent.hasExtra(RecognizerIntent.EXTRA_LANGUAGE))
    }

    @Test @Config(qualifiers = "en-rAU") fun prefersExactInstalledLanguageOverAnotherRegion() {
        FakeRecognizer.installed = listOf("fr-FR", "en-US", "en-AU")
        start()
        assertEquals("en-AU", FakeRecognizer.created.single().intent.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE))
    }

    @Test @Config(qualifiers = "en-rAU") fun usesInstalledRegionalVariant() {
        FakeRecognizer.installed = listOf("fr-FR", "en-US")
        start()
        assertEquals("en-US", FakeRecognizer.created.single().intent.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE))
    }

    @Test fun unansweredQueryRespectsStopAndFallsBackOnlyForActiveSession() {
        FakeRecognizer.installed = null
        start()
        stop()
        failure("interrupted")
        start("b")
        main.idleFor(Duration.ofSeconds(2))
        assertFalse(FakeRecognizer.created.first().started())
        assertFalse(FakeRecognizer.created.last().intent.hasExtra(RecognizerIntent.EXTRA_LANGUAGE))
    }

    @Test fun onlyMatchingStopFinishesAndOnlyFinalCommits() {
        start()
        start()
        start("b")
        failure("busy", "b")
        val local = FakeRecognizer.created.single()
        assertFalse(local.intent.hasExtra(RecognizerIntent.EXTRA_LANGUAGE))
        assertTrue(local.intent.getBooleanExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false))
        stop("b")
        assertEquals(0, local.stops)
        local.listener.onPartialResults(results("turn"))
        stop()
        stop()
        assertEquals(1, local.stops)
        assertFalse(local.destroyed)
        local.listener.onResults(results("turn left"))
        assertTrue(local.destroyed)
        local.listener.onError(SpeechRecognizer.ERROR_AUDIO)
        main.idleFor(Duration.ofSeconds(40))
        assertEquals(listOf("SpeechFailed", "PartialTranscript", "FinalTranscript").map { prefix + it },
            events.map { it.first })
        assertEquals(listOf("turn", "turn left"), events.drop(1).map { it.second.getString("text") })
        assertEquals("a", events.last().second.getString("id"))
    }

    @Test fun timeoutNeverPromotesPartialOrClosesNextSession() {
        start()
        val local = FakeRecognizer.created.single()
        local.listener.onPartialResults(results("delete"))
        main.idleFor(Duration.ofSeconds(30))
        assertEquals(1, local.stops)
        assertEquals(1, events.size)
        main.idleFor(Duration.ofSeconds(5))
        failure("timeout")
        assertTrue(local.destroyed)
        start("b")
        local.listener.onResults(results("late"))
        FakeRecognizer.created.last().listener.onResults(Bundle())
        failure("no_speech", "b")
        assertEquals(3, events.size)
    }

    @Test fun missingModelFailsWithoutRetry() {
        start()
        val local = FakeRecognizer.created.single()
        local.listener.onError(SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE)
        failure("unsupported_locale")
        assertTrue(local.destroyed)
        assertEquals(1, FakeRecognizer.created.size)
    }
}
