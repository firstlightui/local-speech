import AVFoundation
import Speech
import UIKit

enum SpeechFunctions {
    final class Start: BridgeFunction {
        func execute(parameters: [String: Any]) throws -> [String: Any] {
            let locale = parameters["locale"] as? String
            guard let id = parameters["id"] as? String, !id.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
                  parameters["locale"] == nil || locale?.range(of: #"^[a-zA-Z]{2,3}(-[a-zA-Z0-9]{2,8})*$"#, options: .regularExpression) != nil else {
                return BridgeResponse.error(code: "INVALID_PARAMETERS", message: "Expected a session ID and language tag.")
            }
            DispatchQueue.main.async { SpeechSession.start(id: id, locale: locale) }
            return BridgeResponse.success(data: ["id": id])
        }
    }

    final class Stop: BridgeFunction {
        func execute(parameters: [String: Any]) throws -> [String: Any] {
            guard let id = parameters["id"] as? String, !id.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
                return BridgeResponse.error(code: "INVALID_PARAMETERS", message: "Expected a session ID.")
            }
            DispatchQueue.main.async { SpeechSession.stop(id: id) }
            return BridgeResponse.success(data: ["id": id])
        }
    }
}

// Only the audio tap runs off the main queue. Each callback belongs to one
// session object, so late permissions and results cannot affect a new recording.
@MainActor
private final class SpeechSession: NSObject {
    private static var current: SpeechSession?
    private let id: String
    private var recognizer: SFSpeechRecognizer?
    private var task: SFSpeechRecognitionTask?
    private var analysis: Task<Void, Never>?
    private var finishInput: (() -> Void)?
    private var cancelAnalysis: (() -> Void)?
    private let engine = AVAudioEngine()
    private var previousAudio: (AVAudioSession.Category, AVAudioSession.Mode, AVAudioSession.CategoryOptions)?
    private var tapped = false
    private var finishing = false
    private var deadline: DispatchWorkItem?

    private init(id: String) {
        self.id = id
    }

    static func start(id: String, locale: String?) {
        if let current {
            if current.id != id {
                LaravelBridge.shared.send?("FirstlightUI\\Speech\\Events\\SpeechFailed",
                    ["id": id, "code": "busy", "message": "Another speech session is active."])
            }
            return
        }
        let session = SpeechSession(id: id)
        current = session
        session.prepare(locale)
    }

    static func stop(id: String) {
        guard let current, current.id == id, !current.finishing else { return }
        guard current.tapped else {
            current.fail("interrupted", "Stopped before recording began.")
            return
        }
        current.finishing = true
        current.endInput()
        current.schedule(after: 5) { $0.fail("timeout", "No final result arrived.") }
    }

    private func prepare(_ tag: String?) {
        guard UIApplication.shared.applicationState == .active else {
            return fail("interrupted", "Start speech in the foreground.")
        }
        NotificationCenter.default.addObserver(self, selector: #selector(interrupt),
            name: UIApplication.didEnterBackgroundNotification, object: nil)
        schedule(after: 30) { $0.fail("timeout", "Speech setup timed out.") }
        if #available(iOS 26, *) {
            analysis = Task { await self.transcribe(tag) }
            return
        }
        if let tag {
            guard let selected = SFSpeechRecognizer(locale: Locale(identifier: tag)),
                  selected.locale.identifier.replacingOccurrences(of: "_", with: "-").caseInsensitiveCompare(tag) == .orderedSame else {
                return fail("unsupported_locale", "Speech recognition does not support \(tag).")
            }
            recognizer = selected
        } else {
            // Apple chooses the user's language or their keyboard dictation language.
            recognizer = SFSpeechRecognizer()
        }
        guard let recognizer else {
            return fail("unsupported_locale", "Choose a supported Dictation language in Settings → General → Keyboard.")
        }
        guard recognizer.supportsOnDeviceRecognition else {
            return fail("unsupported_device", "This device cannot recognise \(recognizer.locale.identifier) locally. Try typing instead.")
        }
        SFSpeechRecognizer.requestAuthorization { [weak self] status in
            DispatchQueue.main.async {
                guard let self, Self.current === self else { return }
                guard status == .authorized else {
                    return self.fail("permission_denied", "Allow speech recognition in Settings.")
                }
                AVAudioApplication.requestRecordPermission { [weak self] granted in
                    DispatchQueue.main.async {
                        guard let self, Self.current === self else { return }
                        guard granted else { return self.fail("permission_denied", "Allow microphone access in Settings.") }
                        self.record()
                    }
                }
            }
        }
    }

    @available(iOS 26, *)
    private func transcribe(_ tag: String?) async {
        guard SpeechTranscriber.isAvailable else {
            return fail("unsupported_device", "This device doesn't support on-device transcription. Try typing instead.")
        }
        let installed = await SpeechTranscriber.installedLocales
        guard Self.current === self else { return }
        let preferences = tag.map { [$0] } ?? Locale.preferredLanguages
        let selected = preferences.lazy.compactMap { preference -> Locale? in
            let wanted = Locale(identifier: preference)
            if let exact = installed.first(where: { $0.identifier(.bcp47) == wanted.identifier(.bcp47) }) {
                return exact
            }
            guard tag == nil else { return nil }
            return installed.first { $0.language.languageCode == wanted.language.languageCode && $0.language.script == wanted.language.script }
        }.first
        guard let selected else {
            return fail("unsupported_locale", "No matching on-device speech model is installed. Try typing instead.")
        }
        let granted = await AVAudioApplication.requestRecordPermission()
        guard Self.current === self else { return }
        guard granted else { return fail("permission_denied", "Allow microphone access in Settings.") }
        let module = SpeechTranscriber(locale: selected, transcriptionOptions: [], reportingOptions: [.volatileResults], attributeOptions: [])
        let analyzer = SpeechAnalyzer(modules: [module])
        let format = await SpeechAnalyzer.bestAvailableAudioFormat(compatibleWith: [module])
        guard Self.current === self else { return }
        guard let format else { return fail("audio_error", "No compatible speech audio format.") }
        let (stream, input) = AsyncStream<AnalyzerInput>.makeStream()
        finishInput = { input.finish() }
        cancelAnalysis = { Task { await analyzer.cancelAndFinishNow() } }
        guard let source = openMicrophone() else { return }
        guard let converter = AVAudioConverter(from: source, to: format) else {
            return fail("audio_error", "Cannot convert microphone audio.")
        }
        converter.primeMethod = .none
        let conversionFailed: @Sendable () -> Void = { [weak self] in
            Task { @MainActor in self?.fail("audio_error", "Microphone audio conversion failed.") }
        }
        guard startMicrophone(source, tap: { buffer, _ in
            let capacity = AVAudioFrameCount(ceil(Double(buffer.frameLength) * format.sampleRate / source.sampleRate)) + 1
            guard let output = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: capacity) else { return conversionFailed() }
            var fed = false
            let status = converter.convert(to: output, error: nil) { _, state in
                if fed { state.pointee = .noDataNow; return nil }
                fed = true
                state.pointee = .haveData
                return buffer
            }
            if status == .error { return conversionFailed() }
            if output.frameLength > 0 { input.yield(AnalyzerInput(buffer: output)) }
        }) else { return }

        // A final segment is not a final command. Drain all segments after stop.
        let collector = Task { () throws -> String in
            var confirmed = ""
            do {
                for try await result in module.results {
                    guard Self.current === self else { throw CancellationError() }
                    let segment = String(result.text.characters)
                    let preview = confirmed + segment
                    if result.isFinal { confirmed = preview }
                    self.preview(preview)
                }
                return confirmed.trimmingCharacters(in: .whitespacesAndNewlines)
            } catch {
                self.fail("recognition_error", error.localizedDescription)
                throw error
            }
        }
        defer { collector.cancel() }
        do {
            guard let last = try await analyzer.analyzeSequence(stream) else {
                return fail("no_speech", "No speech was recognised.")
            }
            try await analyzer.finalizeAndFinish(through: last)
            let text = try await collector.value
            guard Self.current === self, finishing else { return }
            cancelAnalysis = nil
            finish(text)
        } catch {
            fail("recognition_error", error.localizedDescription)
        }
    }

    private func openMicrophone() -> AVAudioFormat? {
        guard UIApplication.shared.applicationState != .background else { interrupt(); return nil }
        let audio = AVAudioSession.sharedInstance()
        NotificationCenter.default.addObserver(self, selector: #selector(interrupt),
            name: AVAudioSession.interruptionNotification, object: audio)
        do {
            previousAudio = (audio.category, audio.mode, audio.categoryOptions)
            try audio.setCategory(.record, mode: .measurement)
            try audio.setActive(true)
            let input = engine.inputNode
            let format = input.outputFormat(forBus: 0)
            guard format.channelCount > 0, format.sampleRate > 0 else {
                fail("audio_error", "No microphone input is available.")
                return nil
            }
            return format
        } catch {
            fail("audio_error", error.localizedDescription)
            return nil
        }
    }

    private func startMicrophone(_ format: AVAudioFormat, tap: @escaping AVAudioNodeTapBlock) -> Bool {
        do {
            engine.inputNode.installTap(onBus: 0, bufferSize: 4096, format: format, block: tap)
            tapped = true
            engine.prepare()
            try engine.start()
            schedule(after: 30) { Self.stop(id: $0.id) }
            return true
        } catch {
            fail("audio_error", error.localizedDescription)
            return false
        }
    }

    private func record() {
        guard let recognizer, recognizer.isAvailable, recognizer.supportsOnDeviceRecognition else {
            return fail("unavailable", "On-device recognition is unavailable.")
        }
        guard let format = openMicrophone() else { return }
        let request = SFSpeechAudioBufferRecognitionRequest()
        request.requiresOnDeviceRecognition = true
        request.shouldReportPartialResults = true
        finishInput = { request.endAudio() }
        guard startMicrophone(format, tap: { buffer, _ in request.append(buffer) }) else { return }
        task = recognizer.recognitionTask(with: request) { [weak self] result, error in
            let text = result?.bestTranscription.formattedString.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            let final = result?.isFinal == true
            DispatchQueue.main.async {
                guard let self, Self.current === self else { return }
                if let error = error as NSError? {
                    switch (error.domain, error.code) {
                    case ("kLSRErrorDomain", 201):
                        self.fail("unavailable", "iOS couldn’t start on-device speech recognition. Check Siri and Dictation settings or type your command.")
                    case ("kLSRErrorDomain", 102):
                        self.fail("unsupported_locale", "Download the Dictation language in Settings → General → Keyboard while online.")
                    case ("kAFAssistantErrorDomain", 1110):
                        self.fail("no_speech", error.localizedDescription)
                    default:
                        self.fail("recognition_error", error.localizedDescription)
                    }
                } else if final {
                    self.finish(text)
                } else {
                    self.preview(text)
                }
            }
        }
    }

    private func preview(_ text: String) {
        guard !text.isEmpty && !finishing else { return }
        LaravelBridge.shared.send?("FirstlightUI\\Speech\\Events\\PartialTranscript", ["id": id, "text": text])
    }

    private func finish(_ text: String) {
        guard !text.isEmpty else { return fail("no_speech", "No speech was recognised.") }
        complete("FinalTranscript", ["id": id, "text": text])
    }

    private func schedule(after seconds: Int, action: @escaping (SpeechSession) -> Void) {
        deadline?.cancel()
        let item = DispatchWorkItem { [weak self] in
            guard let self, Self.current === self else { return }
            action(self)
        }
        deadline = item
        DispatchQueue.main.asyncAfter(deadline: .now() + .seconds(seconds), execute: item)
    }

    private func endInput() {
        if tapped {
            engine.stop()
            engine.inputNode.removeTap(onBus: 0)
            tapped = false
        }
        finishInput?()
        finishInput = nil
        if let (category, mode, options) = previousAudio {
            previousAudio = nil
            let audio = AVAudioSession.sharedInstance()
            try? audio.setActive(false, options: .notifyOthersOnDeactivation)
            try? audio.setCategory(category, mode: mode, options: options)
        }
    }

    @objc private func interrupt() {
        fail("interrupted", "Speech recognition was interrupted.")
    }

    private func fail(_ code: String, _ message: String) {
        complete("SpeechFailed", ["id": id, "code": code, "message": message])
    }

    private func complete(_ event: String, _ payload: [String: String]) {
        guard Self.current === self else { return }
        Self.current = nil
        deadline?.cancel()
        NotificationCenter.default.removeObserver(self)
        endInput()
        task?.cancel()
        analysis?.cancel()
        cancelAnalysis?()
        LaravelBridge.shared.send?("FirstlightUI\\Speech\\Events\\\(event)", payload)
    }
}
