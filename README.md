# Firstlight Local Speech

Transcribe speech on iOS and Android with NativePHP Mobile 4.10. Local Speech uses the phone’s installed speech models and returns text through PHP events. It never uploads audio or switches to a cloud recogniser.

## Install the beta

Install the [MIT-licensed](LICENSE) plugin from [Packagist](https://packagist.org/packages/firstlightui/local-speech) in your Laravel app:

```sh
composer require firstlightui/local-speech:1.0.0-beta2
php artisan native:plugin:register firstlightui/local-speech
php artisan native:plugin:list
php artisan native:plugin:validate vendor/firstlightui/local-speech
```

Check that `FirstlightUI\Speech\SpeechServiceProvider::class` appears in `App\Providers\NativeServiceProvider::plugins()`. Rebuild each native binary with `php artisan native:run ios` or `php artisan native:run android`. Hot reload alone cannot add permissions or bridge functions. Firstlight UI is optional.

## Connect a mic button

Tap once to start listening and again to finish. The recogniser may finish on its own. Keep the session ID until you receive the matching final transcript or error. **Stop requests a final transcript.** To discard it, clear the ID before calling stop and ignore the late result.

```blade
<native:button @press="toggleMic">{{ $speechId === null ? 'Start listening' : 'Finish speaking' }}</native:button>
```

```php
use FirstlightUI\Speech\Events\FinalTranscript;
use FirstlightUI\Speech\Events\PartialTranscript;
use FirstlightUI\Speech\Events\SpeechFailed;
use FirstlightUI\Speech\Facades\Speech;
use Native\Mobile\Attributes\On;

// Inside your NativeComponent:
public ?string $speechId = null;
public string $preview = '';
public string $transcript = '';
public ?string $speechError = null;

public function toggleMic(): void
{
    try {
        if ($this->speechId !== null) {
            Speech::stop($this->speechId);
            return;
        }
        $this->preview = '';
        $this->speechError = null;
        $this->speechId = Speech::start();
    } catch (\RuntimeException $e) {
        $this->speechId = null;
        $this->preview = '';
        $this->speechError = $e->getMessage();
    }
}

#[On(PartialTranscript::class)]
public function previewSpeech(string $id, string $text): void
{
    if ($id === $this->speechId) {
        $this->preview = $text;
    }
}

#[On(FinalTranscript::class)]
public function finishSpeech(string $id, string $text): void
{
    if ($id !== $this->speechId || $id === '') {
        return;
    }
    $this->speechId = null;
    $this->preview = '';
    $this->transcript = trim($text);
}

#[On(SpeechFailed::class)]
public function speechFailed(string $id, string $code, string $message): void
{
    if ($id === $this->speechId) {
        $this->speechId = null;
        $this->preview = '';
        $this->speechError = $message;
    }
}
```

Display `preview` while listening and `transcript` when recognition finishes. Each partial replaces the last and may change completely. Some devices only return a final transcript. If recognition fails, show `speechError` and let the user retry or type. Avoid logging transcripts.

## Session contract

`Speech::start(?string $locale = null): string` follows the device language by default. It returns a unique request ID, not proof of microphone access. Pass `Speech::start(locale: 'en-AU')` to request Australian English explicitly. The plugin never retries an explicit request in another language. `Speech::stop(string $id): void` ignores stale IDs. Invalid arguments throw `InvalidArgumentException`; an unavailable or unacknowledged bridge throws `RuntimeException`.

The native methods `Speech.Start` (`id`, optional `locale`) and `Speech.Stop` (`id`) acknowledge with `id`. A session emits zero or more `PartialTranscript(id, text)` events, then one `FinalTranscript(id, text)` or `SpeechFailed(id, code, message)`. The app must still be running and listening to receive it. Stop before leaving the screen; reset stale UI state if the screen was detached. One foreground session can listen at a time. Permission waits and capture each have a 30-second limit. Finishing allows five more seconds for a final result. Stopping during permission prompts interrupts the session; a late grant cannot start it.

| Failure code | What to do |
| --- | --- |
| `unsupported_device`, `unsupported_locale`, `unavailable` | Check device support, local language assets and system settings, or offer typing. |
| `permission_denied` | Explain the permission and let the user enable it in Settings. |
| `busy`, `interrupted`, `audio_error` | Return to the foreground and release other microphone users before retrying. |
| `no_speech`, `timeout`, `recognition_error` | Let the user retry or type. No text was committed. |

## Platform limits and privacy

On iOS 26+, `SpeechAnalyzer` and `SpeechTranscriber` use installed on-device models and microphone permission. The plugin checks preferred languages in order, choosing an exact match before a regional variant with the same language and script. Explicit overrides require a matching installed model. Unsupported hardware or missing models produce an error without downloading anything. Tap Finish to end capture promptly. The plugin combines confirmed segments into one transcript after the audio ends, never promoting a provisional result.

On iOS 18.2 through 25, `SFSpeechRecognizer` requires speech recognition and microphone permissions and must support local processing. Apple’s default recogniser can use the keyboard dictation language if the system language is unsupported. [Apple’s error 201](https://developer.apple.com/documentation/speech/sfspeechrecognitiontask/error) refers to Siri or Dictation and maps to `unavailable`. It does not identify which setting is off. Offer typing even when microphone access and Dictation are already enabled.

On Android 13+, the plugin checks installed on-device packs in phone language preference order, preferring an exact match before a regional variant with the same language and script. On Android 12, or if no match is reported within 1.5 seconds, the on-device provider selects its default. If a model is missing, check offline speech packs while online or type instead. The plugin does not change system settings or request model downloads.

- iOS: build with Xcode 26 or later. The build supplies `NSMicrophoneUsageDescription` and `NSSpeechRecognitionUsageDescription`. Avoid recording concurrently with another audio session. Simulators may lack speech models or hardware support.
- Android: the build adds `RECORD_AUDIO` and a package visibility query for `android.speech.RecognitionService`. API 31+ and an on-device speech provider with the requested language are required. Older phones can run the host app but receive `unsupported_device`. Only the on-device recogniser is used. The provider controls silence detection, partial results and language availability errors.
- Offer a text field so people can type or choose their keyboard’s dictation button. Keyboard dictation has its own privacy settings and may send audio off-device.

## Verification

Run `composer install` and `composer test` in this package. With JDK 21, Android SDK 36 and Gradle 8.14.5, run `gradle -p tests/android testDebugUnitTest`. The Android suite uses Robolectric and simulated recognition callbacks. It does not measure speech quality.

In a simulator consumer, check both usage descriptions in the built Info.plist. With the app active in the foreground, start with `zz-ZZ` twice in succession, waiting for each failure. Expect two distinct IDs, one `unsupported_locale` per ID and no transcripts. Check the merged Android manifest for the permission and query after two builds.

To check on-device recognition, disconnect the phone from the network and speak a short sentence in the device language. Check that the session produces one matching final transcript. Test an explicit locale, permission denial, silence, stopping during permission, backgrounding and a missing model. A failure or partial result should never replace the final transcript.
