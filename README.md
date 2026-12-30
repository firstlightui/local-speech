# Firstlight Local Speech

Recognise a short spoken command on the phone with NativePHP Mobile 4.10. The plugin returns text to your app. It has no Home Assistant dependency, server recogniser, audio upload or automatic keyboard fallback. Your app decides whether to send the final text to Assist.

## Install the development version

From your Laravel app root, point Composer at the [MIT-licensed](LICENSE) plugin on GitHub. The original `1.0.0-beta1` tag predates the package rename. Use `dev-main` for Local Speech and commit your app’s lockfile.

```sh
composer config repositories.local-speech vcs https://github.com/firstlightui/local-speech
composer require firstlightui/local-speech:dev-main
php artisan native:plugin:register firstlightui/local-speech
php artisan native:plugin:list
php artisan native:plugin:validate vendor/firstlightui/local-speech
```

Check that `FirstlightUI\Speech\SpeechServiceProvider::class` appears in `App\Providers\NativeServiceProvider::plugins()`. Rebuild each native binary with `php artisan native:run ios` or `php artisan native:run android`. Hot reload alone cannot add permissions or bridge functions. Firstlight UI is optional.

## Connect a mic button

In a SuperNative component, keep the session ID until a matching terminal event arrives. Tap once to start and again to finish. A recogniser can finish early. **Stop requests a final result; it does not discard the command.** To discard, clear the ID before calling stop and ignore the late result.

```blade
<native:button label="{{ $speechId === null ? 'Speak command' : 'Finish speaking' }}" @press="toggleMic" />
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
    if (trim($text) !== '') {
        $this->sendToAssist($text); // Your existing text-only handler.
    }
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

Display `preview` as provisional text and `speechError` beside a typed input. A partial replaces the previous preview, may change completely, and might never arrive. Never submit it, even after a timeout. Treat transcripts as user input: apply normal authorisation and confirm consequential commands. Avoid logging transcripts. Use only one command handler, not both a component and a global listener.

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

On iOS 26+, `SpeechAnalyzer` and `SpeechTranscriber` use installed on-device models and microphone permission. The plugin checks preferred languages in order, choosing an exact match before a regional variant with the same language and script. Explicit overrides require a matching installed model. Unsupported hardware or missing models produce an error without downloading anything. Tap Finish to end capture promptly. The plugin combines confirmed segments into one command after the audio ends, never promoting a provisional result.

On iOS 18.2 through 25, `SFSpeechRecognizer` requires speech recognition and microphone permissions and must support local processing. Apple’s default recogniser can use the keyboard dictation language if the system language is unsupported. [Apple’s error 201](https://developer.apple.com/documentation/speech/sfspeechrecognitiontask/error) refers to Siri or Dictation and maps to `unavailable`. It does not identify which setting is off. Offer typing even when microphone access and Dictation are already enabled.

On Android 13+, the plugin checks installed on-device packs in phone language preference order, preferring an exact match before a regional variant with the same language and script. On Android 12, or if no match is reported within 1.5 seconds, the on-device provider selects its default. If a model is missing, check offline speech packs while online or type instead. The plugin does not change system settings or request model downloads.

- iOS: build with Xcode 26 or later. The build supplies `NSMicrophoneUsageDescription` and `NSSpeechRecognitionUsageDescription`. Avoid recording concurrently with another audio session. Simulators may lack speech models or hardware support.
- Android: the build adds `RECORD_AUDIO` and a package visibility query for `android.speech.RecognitionService`. API 31+ and an on-device speech provider with the requested language are required. Older phones can run the host app but receive `unsupported_device`. Only the on-device recogniser is used. The provider controls silence detection, partial results and language availability errors.
- Keep a normal text field and explicit Send button. Users can type or choose their keyboard's dictation button. Keyboard dictation has its own privacy settings and may send audio off-device. Never invoke it automatically or promise that it works offline.

## Verification

Run `composer install` and `composer test` in this package. With JDK 21, Android SDK 36 and Gradle 8.14.5, run `gradle -p tests/android testDebugUnitTest`. The Android suite uses Robolectric and simulated recognition callbacks. It does not measure speech quality.

In a simulator consumer, check both usage descriptions in the built Info.plist. With the app active in the foreground, start with `zz-ZZ` twice in succession, waiting for each failure. Expect two distinct IDs, one `unsupported_locale` per ID and no transcripts. Check the merged Android manifest for the permission and query after two builds.

For a separately authorised device check, go offline and say “turn on the kitchen light” in the device language into a test screen with a recording text handler instead of live Assist. Verify a matching final result only once, then test an explicit locale, denial, silence, stopping during permission, backgrounding and a missing model. No failure or partial should reach the command handler. Reconnect only when ready to test the app's text transport.
