import Foundation
import Security

// TransGram's translators, ported from the Android app (WitseTranslate.java). Foundation only: no Telegram modules,
// so it can be compiled and tested on its own (ios/tests).

/// Compiled in another module on purpose: the compiler can't turn the premium checks it replaces into dead code.
public var transGramUnlocksTranslation: Bool {
    return true
}

public enum TransGramService: String, CaseIterable {
    case deepl, azure, gcloud, google, google2, google3, libre, lingva, ai, device

    public var name: String {
        switch self {
        case .deepl: return "DeepL"
        case .azure: return "Microsoft Azure"
        case .gcloud: return "Google Cloud"
        case .google: return "Google (Chrome)"
        case .google2: return "Google (Translate API)"
        case .google3: return "Google (website)"
        case .libre: return "LibreTranslate"
        case .lingva: return "Lingva"
        case .ai: return "AI model"
        case .device: return "On this iPhone (offline)"
        }
    }

    public var about: String {
        switch self {
        case .deepl: return "Best quality. Free key: 500,000 characters a month"
        case .azure: return "Your own key: 2 million characters a month free"
        case .gcloud: return "Your own key: 500,000 characters a month free"
        case .google: return "Free, no key"
        case .google2: return "Free, no key"
        case .google3: return "Free, no key. The translate.google.com page"
        case .libre: return "Your own or a public LibreTranslate server"
        case .lingva: return "Free Google proxy, no key"
        case .ai: return "Your own key: Gemini, Groq, OpenRouter, OpenAI, Claude or your own server"
        case .device: return "Apple's translator (iOS 18 or newer). Downloads each language once"
        }
    }
}

public struct TransGramResult: Equatable {
    public let text: String
    public let detected: String
    public let provider: String

    public init(text: String, detected: String = "", provider: String) {
        self.text = text
        self.detected = detected
        self.provider = provider
    }
}

public enum TransGramError: Error {
    case http(service: String, code: Int, detail: String?)
    case unsupportedLanguage(String)
    case offline
    case timeout
    case busy
    case failed(String)

    public var message: String {
        switch self {
        case let .http(service, code, detail):
            return "\(service) returned \(code)" + (code == 429 ? " (too many requests)" : "") + (detail.map { ": \($0)" } ?? "")
        case let .unsupportedLanguage(service):
            return "\(service) doesn't support this language"
        case .offline:
            return "No internet connection."
        case .timeout:
            return "The translation service didn't answer in time."
        case .busy:
            return "The translation services are busy (too many requests in a short time). Try again in a minute or two" + (TransGramTranslator.isConfigured(.deepl) || TransGramTranslator.isConfigured(.ai) ? "." : ", or add a DeepL or AI key in Settings → TransGram.")
        case let .failed(text):
            return text
        }
    }
}

public struct TransGramAIPreset {
    public let kind: String
    public let name: String
    public let base: String
    public let model: String
    public let keyUrl: String
    public let isFree: Bool
    public let models: [String]
}

public final class TransGramTranslator {
    // MARK: - Settings

    private static let defaults = UserDefaults(suiteName: "transgram") ?? .standard
    private static let lock = NSRecursiveLock()
    private static let secretKeys: Set<String> = ["deepl_key", "azure_key", "gcloud_key", "ai_key", "libre_key"]
    private static var secretCache: [String: String] = [:]

    private static func locked<T>(_ f: () throws -> T) rethrows -> T {
        self.lock.lock()
        defer { self.lock.unlock() }
        return try f()
    }

    private static func isSecret(_ key: String) -> Bool {
        return self.secretKeys.contains(key) || key.hasPrefix("ai_key_")
    }

    /// API keys live in the iPhone's Keychain, everything else in the app's preferences.
    public static func setting(_ key: String) -> String {
        guard self.isSecret(key) else {
            return self.defaults.string(forKey: key) ?? ""
        }
        return self.locked {
            if let value = self.secretCache[key] {
                return value
            }
            let query: [String: Any] = [
                kSecClass as String: kSecClassGenericPassword,
                kSecAttrService as String: "transgram",
                kSecAttrAccount as String: key,
                kSecReturnData as String: true,
                kSecMatchLimit as String: kSecMatchLimitOne
            ]
            var item: CFTypeRef?
            let status = SecItemCopyMatching(query as CFDictionary, &item)
            var value = ""
            if status == errSecSuccess, let data = item as? Data {
                value = String(data: data, encoding: .utf8) ?? ""
            } else if status != errSecItemNotFound {
                return "" // locked or unavailable right now: don't remember it as empty
            }
            self.secretCache[key] = value
            return value
        }
    }

    public static func setSetting(_ key: String, _ value: String) {
        let value = value.trimmingCharacters(in: .whitespacesAndNewlines)
        if self.isSecret(key) {
            self.locked {
                self.secretCache[key] = value
                let query: [String: Any] = [
                    kSecClass as String: kSecClassGenericPassword,
                    kSecAttrService as String: "transgram",
                    kSecAttrAccount as String: key
                ]
                SecItemDelete(query as CFDictionary)
                if !value.isEmpty {
                    var add = query
                    add[kSecValueData as String] = Data(value.utf8)
                    add[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
                    SecItemAdd(add as CFDictionary, nil)
                }
            }
        } else {
            self.defaults.set(value, forKey: key)
        }
        self.resetCooldowns()
    }

    public static func flag(_ key: String, default value: Bool = true) -> Bool {
        return self.defaults.object(forKey: key) as? Bool ?? value
    }

    public static func setFlag(_ key: String, _ value: Bool) {
        self.defaults.set(value, forKey: key)
    }

    public static var showLabels: Bool {
        get { return self.flag("show_labels") }
        set { self.setFlag("show_labels", newValue) }
    }

    public static var skipTrivial: Bool {
        get { return self.flag("skip_trivial") }
        set { self.setFlag("skip_trivial", newValue) }
    }

    /// The language your own messages in this chat are translated into before they are sent, or nil when off.
    public static func outgoing(chat: Int64) -> String? {
        let value = self.defaults.string(forKey: "out_\(chat)") ?? ""
        return value.isEmpty ? nil : value
    }

    public static func setOutgoing(chat: Int64, language: String?) {
        if let language, !language.isEmpty {
            self.defaults.set(language, forKey: "out_\(chat)")
        } else {
            self.defaults.removeObject(forKey: "out_\(chat)")
        }
    }

    // MARK: - Order: one list, top is tried first

    public static var order: [TransGramService] {
        get {
            var list: [TransGramService] = []
            for id in (self.defaults.string(forKey: "order") ?? "").split(separator: ",") {
                if let service = TransGramService(rawValue: String(id)), !list.contains(service) {
                    list.append(service)
                }
            }
            for service in TransGramService.allCases where !list.contains(service) {
                list.append(service)
            }
            return list
        }
        set {
            self.defaults.set(newValue.map { $0.rawValue }.joined(separator: ","), forKey: "order")
            self.resetCooldowns()
        }
    }

    public static func resetOrder() {
        self.defaults.removeObject(forKey: "order")
        self.resetCooldowns()
    }

    public static func isEnabled(_ service: TransGramService) -> Bool {
        return self.flag("on_\(service.rawValue)")
    }

    public static func setEnabled(_ service: TransGramService, _ value: Bool) {
        self.setFlag("on_\(service.rawValue)", value)
        self.resetCooldowns()
    }

    /// Has what it needs (a key, a server address).
    public static func isConfigured(_ service: TransGramService) -> Bool {
        switch service {
        case .deepl: return !self.setting("deepl_key").isEmpty
        case .azure: return !self.setting("azure_key").isEmpty
        case .gcloud: return !self.setting("gcloud_key").isEmpty
        case .libre: return !self.setting("libre_url").isEmpty
        case .ai: return !self.aiModel.isEmpty && (!self.setting("ai_key").isEmpty || (self.aiKind == "custom" && !self.aiBase.isEmpty))
        case .device: return self.deviceTranslator != nil
        default: return true
        }
    }

    public static func isUsable(_ service: TransGramService) -> Bool {
        return self.isConfigured(service) && self.isEnabled(service)
    }

    /// Moves the AI translator to the top (or bottom) of the order.
    public static func moveAI(first: Bool) {
        var list = self.order.filter { $0 != .ai }
        list.insert(.ai, at: first ? 0 : list.count)
        self.order = list
    }

    // MARK: - Cooldowns: a service that refuses is left alone for a while

    private static var cooldownUntil: [TransGramService: Date] = [:]
    private static var cooldownStep: [TransGramService: Double] = [:]

    public static func resetCooldowns() {
        self.locked {
            self.cooldownUntil = [:]
            self.cooldownStep = [:]
        }
    }

    private static func coolDown(_ service: TransGramService, _ error: Error) {
        self.locked {
            var seconds = 15.0
            if let error = error as? TransGramError {
                switch error {
                case let .http(_, code, _):
                    if code == 456 { // DeepL: monthly quota used up
                        seconds = 60.0 * 60.0
                    } else if code == 429 || code == 403 {
                        let step = self.cooldownStep[service].map { min(30.0 * 60.0, $0 * 2.0) } ?? 90.0
                        self.cooldownStep[service] = step
                        seconds = step
                    } else if code == 401 { // wrong key
                        seconds = 10.0 * 60.0
                    } else if code >= 500 {
                        seconds = 30.0
                    } else {
                        seconds = 60.0
                    }
                case .offline, .unsupportedLanguage:
                    return
                default:
                    break
                }
            }
            self.cooldownUntil[service] = Date().addingTimeInterval(seconds)
        }
    }

    // MARK: - Cache (memory and disk)

    private static let cacheMax = 3000
    private static var cache: [String: (result: TransGramResult, used: Int)]?
    private static var cacheClock = 0
    private static var cacheSaveScheduled = false
    private static let saveQueue = DispatchQueue(label: "transgram.save", qos: .utility)

    private static func file(_ name: String) -> URL {
        let folder = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0].appendingPathComponent("TransGram", isDirectory: true)
        try? FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        return folder.appendingPathComponent(name)
    }

    private static func loadCacheIfNeeded() {
        if self.cache != nil {
            return
        }
        var loaded: [String: (result: TransGramResult, used: Int)] = [:]
        if let data = try? Data(contentsOf: self.file("translations.json")), let rows = (try? JSONSerialization.jsonObject(with: data)) as? [[String]] {
            for row in rows where row.count == 4 {
                self.cacheClock += 1
                loaded[row[0]] = (TransGramResult(text: row[1], detected: row[2], provider: row[3]), self.cacheClock)
            }
        }
        self.cache = loaded
    }

    private static func cacheKey(_ text: String, _ target: String) -> String {
        return self.normalize(target) + "\u{1}" + text
    }

    private static func cached(_ text: String, _ target: String) -> TransGramResult? {
        return self.locked {
            self.loadCacheIfNeeded()
            let key = self.cacheKey(text, target)
            guard let entry = self.cache?[key] else {
                return nil
            }
            self.cacheClock += 1
            self.cache?[key] = (entry.result, self.cacheClock)
            return entry.result
        }
    }

    private static func remember(_ text: String, _ target: String, _ result: TransGramResult) {
        self.locked {
            self.loadCacheIfNeeded()
            self.cacheClock += 1
            self.cache?[self.cacheKey(text, target)] = (result, self.cacheClock)
            if let cache = self.cache, cache.count > self.cacheMax + 200 {
                let old = cache.sorted(by: { $0.value.used < $1.value.used }).prefix(cache.count - self.cacheMax)
                for (key, _) in old {
                    self.cache?.removeValue(forKey: key)
                }
            }
            if !self.cacheSaveScheduled {
                self.cacheSaveScheduled = true
                self.saveQueue.asyncAfter(deadline: .now() + 5.0) {
                    self.saveCache()
                }
            }
        }
    }

    private static func saveCache() {
        let rows: [[String]] = self.locked {
            self.cacheSaveScheduled = false
            return (self.cache ?? [:]).sorted(by: { $0.value.used < $1.value.used }).map { [$0.key, $0.value.result.text, $0.value.result.detected, $0.value.result.provider] }
        }
        if let data = try? JSONSerialization.data(withJSONObject: rows) {
            try? data.write(to: self.file("translations.json"), options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
        }
    }

    public static var cacheSize: Int {
        return self.locked {
            self.loadCacheIfNeeded()
            return self.cache?.count ?? 0
        }
    }

    public static func clearCache() {
        self.locked {
            self.cache = [:]
        }
        try? FileManager.default.removeItem(at: self.file("translations.json"))
        self.resetCooldowns()
    }

    // MARK: - Labels: which translator did this

    private static var sent: [[String]]?
    private static var sentIndex: [String: String] = [:]

    private static func loadSentIfNeeded() {
        if self.sent == nil {
            let rows = (self.defaults.array(forKey: "sent") as? [[String]] ?? []).filter { $0.count == 2 }
            self.sent = rows
            self.sentIndex = Dictionary(rows.map { ($0[0], $0[1]) }, uniquingKeysWith: { _, last in last })
        }
    }

    /// Remembers which translator produced a message you are about to send.
    public static func rememberSent(_ text: String, provider: String) {
        let text = text.trimmingCharacters(in: .whitespacesAndNewlines)
        if text.isEmpty || provider.isEmpty {
            return
        }
        self.locked {
            self.loadSentIfNeeded()
            self.sent?.append([text, provider])
            self.sentIndex[text] = provider
            if let count = self.sent?.count, count > 1000 {
                self.sent?.removeFirst(count - 1000)
            }
            self.defaults.set(self.sent, forKey: "sent")
        }
    }

    /// The label next to a message's time ("DeepL", "Gemini"…), or nil when TransGram didn't translate it.
    public static func label(text: String, isOutgoing: Bool, shownLanguage: String?) -> String? {
        guard !text.isEmpty, self.showLabels else {
            return nil
        }
        if isOutgoing {
            return self.locked {
                self.loadSentIfNeeded()
                return self.sentIndex[text.trimmingCharacters(in: .whitespacesAndNewlines)].flatMap(self.shortLabel)
            }
        }
        guard let shownLanguage else {
            return nil
        }
        return self.cached(text, shownLanguage).flatMap { self.shortLabel($0.provider) }
    }

    static func shortLabel(_ provider: String) -> String? {
        if provider.isEmpty {
            return nil
        }
        let name = provider.components(separatedBy: " · ")[0]
        if name.hasPrefix("Claude") { return "Claude" }
        if name.contains("Gemini") { return "Gemini" }
        if name.hasPrefix("Groq") { return "Groq" }
        if name.hasPrefix("OpenAI") { return "OpenAI" }
        if name == "On this iPhone" { return "offline" }
        return name
    }

    // MARK: - Chat context for the AI translator

    private static var contexts: [Int64: [String]] = [:]

    /// The last messages of a chat ("Me: …" / "Anna: …"), oldest first.
    public static func setContext(chat: Int64, lines: [String]) {
        self.locked {
            if self.contexts.count > 50 {
                self.contexts = [:]
            }
            self.contexts[chat] = lines
        }
    }

    public static func context(chat: Int64) -> [String] {
        return self.locked { self.contexts[chat] ?? [] }
    }

    /// How many messages to collect, 0 when the AI translator isn't used.
    public static var contextLimit: Int {
        return self.isUsable(.ai) ? self.aiContext : 0
    }

    // MARK: - Translating

    /// Apple's on-device translation, set by the app where it exists (iOS 18): texts, target, completion.
    public static var deviceTranslator: ((_ texts: [String], _ target: String, _ completion: @escaping ([String]?) -> Void) -> Void)?

    /// Things you are waiting for (sending, one message): two at a time, right away.
    private static let foreground: OperationQueue = {
        let queue = OperationQueue()
        queue.maxConcurrentOperationCount = 2
        queue.qualityOfService = .userInitiated
        return queue
    }()
    /// Whole chats: one batch at a time with a short gap.
    private static let background: OperationQueue = {
        let queue = OperationQueue()
        queue.maxConcurrentOperationCount = 1
        queue.qualityOfService = .utility
        return queue
    }()
    private static var lastBackgroundRequest = Date.distantPast // only used on `background`

    /// Translates all texts, same order. The completion is called on the main queue.
    public static func translate(_ texts: [String], to target: String, context: [String] = [], inBackground: Bool = false, completion: @escaping (Result<[TransGramResult], TransGramError>) -> Void) {
        (inBackground ? self.background : self.foreground).addOperation {
            if inBackground, texts.contains(where: { self.immediate($0, target) == nil }) {
                let wait = 0.4 - Date().timeIntervalSince(self.lastBackgroundRequest)
                if wait > 0.0 {
                    Thread.sleep(forTimeInterval: wait)
                }
                self.lastBackgroundRequest = Date()
            }
            let result: Result<[TransGramResult], TransGramError>
            do {
                result = .success(try self.translateNow(texts, to: target, context: context))
            } catch let error as TransGramError {
                result = .failure(error)
            } catch {
                result = .failure(.failed(error.localizedDescription))
            }
            DispatchQueue.main.async {
                completion(result)
            }
        }
    }

    /// Needs no request: nothing to translate, or translated before.
    private static func immediate(_ text: String, _ target: String) -> TransGramResult? {
        if text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || (self.skipTrivial && self.isTrivial(text)) {
            return TransGramResult(text: text, provider: "")
        }
        return self.cached(text, target)
    }

    /// Blocking: call it off the main thread.
    static func translateNow(_ texts: [String], to target: String, context: [String]) throws -> [TransGramResult] {
        var results: [TransGramResult?] = texts.map { self.immediate($0, target) }
        let missing = results.indices.filter { results[$0] == nil }
        if missing.isEmpty {
            return results.compactMap { $0 }
        }
        let todo = missing.map { texts[$0] }

        var last: Error?
        var waiting = false
        var offline = false
        var done: [TransGramResult]?
        var services = self.order.filter { self.isUsable($0) }
        if services.isEmpty { // everything switched off: the free ones anyway
            services = [.google, .google2]
        }
        for service in services {
            if offline && service != .device {
                continue
            }
            if let until = self.locked({ self.cooldownUntil[service] }), until > Date() {
                waiting = true
                continue
            }
            do {
                done = try self.translate(with: service, todo, to: target, context: context)
                self.locked { self.cooldownStep[service] = nil }
                break
            } catch {
                if case TransGramError.unsupportedLanguage = error, last != nil {
                } else {
                    last = error
                }
                self.coolDown(service, error)
                if case TransGramError.offline = error {
                    offline = true
                }
            }
        }
        guard let done else {
            if offline {
                throw TransGramError.offline
            }
            if case .some(TransGramError.timeout) = last {
                throw TransGramError.timeout
            }
            if case let .some(TransGramError.http(_, code, _)) = last, code == 429 || code == 403 {
                throw TransGramError.busy
            }
            if waiting {
                throw TransGramError.busy
            }
            let detail = (last as? TransGramError)?.message ?? last?.localizedDescription
            throw TransGramError.failed("The translation service didn't answer" + (detail.map { " (\($0))" } ?? "") + ".")
        }
        for (index, result) in zip(missing, done) {
            results[index] = result
            self.remember(texts[index], target, result)
        }
        return results.compactMap { $0 }
    }

    /// One translator, no fallback (also used by the test buttons). Blocking.
    static func translate(with service: TransGramService, _ texts: [String], to target: String, context: [String] = []) throws -> [TransGramResult] {
        let t = self.normalize(target)
        let done: [TransGramResult]
        switch service {
        case .deepl: done = try self.deepl(texts, t)
        case .azure: done = try self.azure(texts, t)
        case .gcloud: done = try self.googleCloud(texts, t)
        case .google: done = try self.googleDict(texts, t)
        case .google2: done = try texts.map { try self.googleGtx($0, t) }
        case .google3: done = try texts.map { try self.googleMobile($0, t) }
        case .libre: done = try self.libre(texts, t)
        case .lingva: done = try texts.map { try self.lingva($0, t) }
        case .ai: done = try self.ai(texts, t, context)
        case .device: done = try self.device(texts, t)
        }
        if done.count != texts.count {
            throw TransGramError.failed("Got \(done.count) translations for \(texts.count) texts")
        }
        return done
    }

    public static func test(_ service: TransGramService, _ texts: [String], to target: String, context: [String] = [], completion: @escaping (Result<[TransGramResult], TransGramError>) -> Void) {
        self.foreground.addOperation {
            let result: Result<[TransGramResult], TransGramError>
            do {
                result = .success(try self.translate(with: service, texts, to: target, context: context))
            } catch let error as TransGramError {
                result = .failure(error)
            } catch {
                result = .failure(.failed(error.localizedDescription))
            }
            DispatchQueue.main.async {
                completion(result)
            }
        }
    }

    // MARK: - Languages

    static func normalize(_ code: String) -> String {
        let l = code.replacingOccurrences(of: "_", with: "-").lowercased()
        if l == "nb" || l == "nn" {
            return "no"
        }
        if l.hasPrefix("zh") {
            return l.contains("tw") || l.contains("hant") || l.contains("hk") ? "zh-TW" : "zh-CN"
        }
        return l.components(separatedBy: "-")[0]
    }

    public static func languageName(_ code: String) -> String {
        if let name = Locale.current.localizedString(forIdentifier: code), !name.isEmpty {
            return name.prefix(1).uppercased() + name.dropFirst()
        }
        return code
    }

    private static func englishName(_ code: String) -> String {
        return Locale(identifier: "en").localizedString(forIdentifier: code) ?? code
    }

    /// The most used ones first; the rest is sorted by name where it is shown.
    public static let commonLanguages = ["ru", "en", "nl", "fr", "de", "es", "uk", "it", "pt", "pl", "tr"]
    public static let languages = ["ru", "en", "nl", "fr", "de", "es", "uk", "it", "pt", "pl", "tr", "ar", "az", "be", "bg", "bn", "bs", "ca", "cs", "da", "el", "et", "fa", "fi", "he", "hi", "hr", "hu", "hy", "id", "ja", "ka", "kk", "ko", "ky", "lt", "lv", "mk", "ms", "no", "ro", "sk", "sl", "sq", "sr", "sv", "tg", "th", "tl", "ur", "uz", "vi", "zh-CN", "zh-TW"]

    private static let deeplCodes = [
        "ar": "AR", "bg": "BG", "cs": "CS", "da": "DA", "de": "DE", "el": "EL", "en": "EN-GB", "es": "ES", "et": "ET", "fi": "FI",
        "fr": "FR", "hu": "HU", "id": "ID", "it": "IT", "ja": "JA", "ko": "KO", "lt": "LT", "lv": "LV", "no": "NB", "nl": "NL",
        "pl": "PL", "pt": "PT-PT", "ro": "RO", "ru": "RU", "sk": "SK", "sl": "SL", "sv": "SV", "tr": "TR", "uk": "UK",
        "zh-CN": "ZH-HANS", "zh-TW": "ZH-HANT"
    ]

    // MARK: - Requests

    private static let userAgent = "Mozilla/5.0 (iPhone; CPU iPhone OS 18_5 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.5 Mobile/15E148 Safari/604.1"
    private static let formType = "application/x-www-form-urlencoded;charset=UTF-8"
    private static let session = URLSession(configuration: .ephemeral)

    static func encode(_ text: String) -> String {
        return text.addingPercentEncoding(withAllowedCharacters: CharacterSet(charactersIn: "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~")) ?? ""
    }

    private static func request(_ service: String, _ address: String, body: Data? = nil, type: String = "application/json", headers: [String: String] = [:], timeout: Double = 10.0) throws -> Data {
        guard let url = URL(string: address), url.host != nil else {
            throw TransGramError.failed("\(service): this isn't a valid address")
        }
        var request = URLRequest(url: url, timeoutInterval: timeout)
        request.setValue(self.userAgent, forHTTPHeaderField: "User-Agent")
        if let body {
            request.httpMethod = "POST"
            request.httpBody = body
            request.setValue(type, forHTTPHeaderField: "Content-Type")
        }
        for (name, value) in headers {
            request.setValue(value, forHTTPHeaderField: name)
        }
        let semaphore = DispatchSemaphore(value: 0)
        var answer: (data: Data?, response: URLResponse?, error: Error?)
        let task = self.session.dataTask(with: request) { data, response, error in
            answer = (data, response, error)
            semaphore.signal()
        }
        task.resume()
        semaphore.wait()
        if let error = answer.error {
            switch (error as? URLError)?.code {
            case .notConnectedToInternet, .dataNotAllowed, .internationalRoamingOff:
                throw TransGramError.offline
            case .timedOut:
                throw TransGramError.timeout
            default:
                throw TransGramError.failed("\(service): \(error.localizedDescription)")
            }
        }
        let data = answer.data ?? Data()
        let code = (answer.response as? HTTPURLResponse)?.statusCode ?? 0
        if code != 200 {
            throw TransGramError.http(service: service, code: code, detail: self.errorDetail(data))
        }
        return data
    }

    /// The service's own explanation of an error ("model not found"), shortened.
    static func errorDetail(_ data: Data) -> String? {
        var root = try? JSONSerialization.jsonObject(with: data)
        if let list = root as? [Any] {
            root = list.first
        }
        var message: String?
        if let object = root as? [String: Any] {
            message = (object["error"] as? [String: Any])?["message"] as? String ?? object["error"] as? String ?? object["message"] as? String ?? object["detail"] as? String
        } else if let body = String(data: data.prefix(2000), encoding: .utf8)?.trimmingCharacters(in: .whitespacesAndNewlines), !body.isEmpty, !body.hasPrefix("<") {
            message = body
        }
        return message.map { $0.count > 160 ? $0.prefix(160) + "…" : $0 }
    }

    private static func json(_ data: Data, _ service: String) throws -> Any {
        guard let value = try? JSONSerialization.jsonObject(with: data, options: [.fragmentsAllowed]) else {
            throw TransGramError.failed("\(service) sent an answer TransGram can't read")
        }
        return value
    }

    private static func payload(_ value: Any) throws -> Data {
        return try JSONSerialization.data(withJSONObject: value)
    }

    private static func unexpected(_ service: String) -> TransGramError {
        return .failed("\(service) sent an unexpected answer")
    }

    // MARK: - Services

    private static func deepl(_ texts: [String], _ target: String) throws -> [TransGramResult] {
        guard let code = self.deeplCodes[target] else {
            throw TransGramError.unsupportedLanguage("DeepL")
        }
        let key = self.setting("deepl_key")
        let host = key.hasSuffix(":fx") ? "https://api-free.deepl.com" : "https://api.deepl.com"
        let data = try self.request("DeepL", host + "/v2/translate", body: self.payload(["text": texts, "target_lang": code]), headers: ["Authorization": "DeepL-Auth-Key " + key])
        guard let list = (try self.json(data, "DeepL") as? [String: Any])?["translations"] as? [[String: Any]] else {
            throw self.unexpected("DeepL")
        }
        return try list.map {
            guard let text = $0["text"] as? String else { throw self.unexpected("DeepL") }
            return TransGramResult(text: text, detected: $0["detected_source_language"] as? String ?? "", provider: "DeepL")
        }
    }

    private static func azure(_ texts: [String], _ target: String) throws -> [TransGramResult] {
        let code = ["zh-CN": "zh-Hans", "zh-TW": "zh-Hant", "no": "nb", "tl": "fil", "sr": "sr-Latn"][target] ?? target
        var headers = ["Ocp-Apim-Subscription-Key": self.setting("azure_key")]
        let region = self.setting("azure_region")
        if !region.isEmpty {
            headers["Ocp-Apim-Subscription-Region"] = region
        }
        let data = try self.request("Microsoft Azure", "https://api.cognitive.microsofttranslator.com/translate?api-version=3.0&to=" + self.encode(code), body: self.payload(texts.map { ["Text": $0] }), headers: headers)
        guard let list = try self.json(data, "Microsoft Azure") as? [[String: Any]] else {
            throw self.unexpected("Microsoft Azure")
        }
        return try list.map {
            guard let text = ($0["translations"] as? [[String: Any]])?.first?["text"] as? String else { throw self.unexpected("Microsoft Azure") }
            return TransGramResult(text: text, detected: ($0["detectedLanguage"] as? [String: Any])?["language"] as? String ?? "", provider: "Microsoft Azure")
        }
    }

    private static func googleCloud(_ texts: [String], _ target: String) throws -> [TransGramResult] {
        // key in a header (not the address), so it can't end up in logs or error messages
        let data = try self.request("Google Cloud", "https://translation.googleapis.com/language/translate/v2", body: self.payload(["q": texts, "target": target, "format": "text"]), headers: ["X-goog-api-key": self.setting("gcloud_key")])
        guard let list = ((try self.json(data, "Google Cloud") as? [String: Any])?["data"] as? [String: Any])?["translations"] as? [[String: Any]] else {
            throw self.unexpected("Google Cloud")
        }
        return try list.map {
            guard let text = $0["translatedText"] as? String else { throw self.unexpected("Google Cloud") }
            return TransGramResult(text: text, detected: $0["detectedSourceLanguage"] as? String ?? "", provider: "Google Cloud")
        }
    }

    /// Chrome's own endpoint: many texts in one request.
    private static func googleDict(_ texts: [String], _ target: String) throws -> [TransGramResult] {
        let query = texts.map { "q=" + self.encode($0) }.joined(separator: "&")
        let address = "https://clients5.google.com/translate_a/t?client=dict-chrome-ex&sl=auto&tl=" + self.encode(target)
        let data = query.utf8.count < 1800
            ? try self.request("Google", address + "&" + query)
            : try self.request("Google", address, body: Data(query.utf8), type: self.formType)
        return try self.parseGoogleDict(self.json(data, "Google"), count: texts.count)
    }

    static func parseGoogleDict(_ root: Any, count: Int) throws -> [TransGramResult] {
        guard var rows = root as? [Any] else {
            throw self.unexpected("Google")
        }
        // one text: ["translation","lang"] or [["translation","lang"]]; several: [["t","l"], …]
        if count == 1, rows.first is String {
            rows = [rows]
        }
        guard rows.count >= count else {
            throw self.unexpected("Google")
        }
        return try rows.prefix(count).map { row in
            let parts = row as? [Any]
            guard let text = parts?.first as? String ?? row as? String, !text.isEmpty else {
                throw self.unexpected("Google")
            }
            var detected = ""
            if let parts, parts.count > 1 {
                detected = parts[1] as? String ?? ""
            }
            return TransGramResult(text: text, detected: detected, provider: "Google")
        }
    }

    private static func googleGtx(_ text: String, _ target: String) throws -> TransGramResult {
        let address = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&dt=t&tl=" + self.encode(target)
        let query = "q=" + self.encode(text)
        let data = query.utf8.count < 1800
            ? try self.request("Google", address + "&" + query)
            : try self.request("Google", address, body: Data(query.utf8), type: self.formType)
        guard let root = try self.json(data, "Google") as? [Any], let segments = root.first as? [Any] else {
            throw self.unexpected("Google")
        }
        let result = segments.compactMap { ($0 as? [Any])?.first as? String }.joined()
        if result.isEmpty {
            throw self.unexpected("Google")
        }
        return TransGramResult(text: result, detected: root.count > 2 ? root[2] as? String ?? "" : "", provider: "Google API")
    }

    private static func googleMobile(_ text: String, _ target: String) throws -> TransGramResult {
        let address = "https://translate.google.com/m?sl=auto&hl=en&tl=" + self.encode(target) + "&q=" + self.encode(text)
        if address.utf8.count > 7000 {
            throw TransGramError.failed("Too long for Google's mobile page")
        }
        let html = String(decoding: try self.request("Google", address), as: UTF8.self)
        guard let start = html.range(of: "class=\"result-container\">"), let end = html.range(of: "</div>", range: start.upperBound ..< html.endIndex) else {
            throw self.unexpected("Google")
        }
        let result = self.unescapeHtml(String(html[start.upperBound ..< end.lowerBound])).trimmingCharacters(in: .whitespacesAndNewlines)
        if result.isEmpty {
            throw self.unexpected("Google")
        }
        return TransGramResult(text: result, provider: "Google web")
    }

    static func unescapeHtml(_ html: String) -> String {
        var text = html.replacingOccurrences(of: "<br\\s*/?>", with: "\n", options: .regularExpression)
        text = text.replacingOccurrences(of: "<[^>]+>", with: "", options: .regularExpression)
        while let range = text.range(of: "&#x?[0-9a-fA-F]+;", options: .regularExpression) {
            let digits = text[range].dropFirst(2).dropLast()
            let value = digits.first == "x" ? UInt32(digits.dropFirst(), radix: 16) : UInt32(digits)
            text.replaceSubrange(range, with: value.flatMap(Unicode.Scalar.init).map { String(Character($0)) } ?? "")
        }
        for (entity, value) in [("&lt;", "<"), ("&gt;", ">"), ("&quot;", "\""), ("&apos;", "'"), ("&nbsp;", " "), ("&amp;", "&")] {
            text = text.replacingOccurrences(of: entity, with: value)
        }
        return text
    }

    static func cleanAddress(_ address: String) -> String {
        var address = address.trimmingCharacters(in: .whitespacesAndNewlines)
        while address.hasSuffix("/") {
            address.removeLast()
        }
        if !address.isEmpty && !address.hasPrefix("http://") && !address.hasPrefix("https://") {
            address = "https://" + address
        }
        return address
    }

    private static func libre(_ texts: [String], _ target: String) throws -> [TransGramResult] {
        var body: [String: Any] = ["q": texts, "source": "auto", "target": ["zh-CN": "zh", "zh-TW": "zt"][target] ?? target, "format": "text"]
        let key = self.setting("libre_key")
        if !key.isEmpty {
            body["api_key"] = key
        }
        let data = try self.request("LibreTranslate", self.cleanAddress(self.setting("libre_url")) + "/translate", body: self.payload(body))
        guard let list = (try self.json(data, "LibreTranslate") as? [String: Any])?["translatedText"] as? [String] else {
            throw self.unexpected("LibreTranslate")
        }
        return list.map { TransGramResult(text: $0, provider: "LibreTranslate") }
    }

    private static let lingvaServers = ["https://lingva.ml", "https://lingva.lunar.icu", "https://translate.plausibility.cloud", "https://lingva.garudalinux.org"]

    private static func lingva(_ text: String, _ target: String) throws -> TransGramResult {
        let own = self.setting("lingva_url")
        var last: Error = self.unexpected("Lingva")
        for server in own.isEmpty ? self.lingvaServers : [own] {
            do {
                let data = try self.request("Lingva", self.cleanAddress(server) + "/api/v1/auto/" + self.encode(target) + "/" + self.encode(text), timeout: 6.0)
                if let result = (try self.json(data, "Lingva") as? [String: Any])?["translation"] as? String, !result.isEmpty {
                    return TransGramResult(text: result, provider: "Lingva")
                }
            } catch {
                last = error
                if case TransGramError.offline = error {
                    break
                }
            }
        }
        throw last
    }

    private static func device(_ texts: [String], _ target: String) throws -> [TransGramResult] {
        guard let deviceTranslator = self.deviceTranslator else {
            throw TransGramError.failed("Needs iOS 18 or newer")
        }
        let semaphore = DispatchSemaphore(value: 0)
        var answer: [String]?
        DispatchQueue.main.async {
            deviceTranslator(texts, target) { result in
                answer = result
                semaphore.signal()
            }
        }
        if semaphore.wait(timeout: .now() + 60.0) == .timedOut {
            throw TransGramError.timeout
        }
        guard let answer else {
            throw TransGramError.failed("The iPhone couldn't translate this. Is the language downloaded in Settings → Apps → Translate?")
        }
        return answer.map { TransGramResult(text: $0, provider: "On this iPhone") }
    }

    // MARK: - AI

    public static let aiPresets: [TransGramAIPreset] = [
        TransGramAIPreset(kind: "gemini", name: "Google Gemini", base: "https://generativelanguage.googleapis.com/v1beta/openai", model: "gemini-3.5-flash-lite", keyUrl: "https://aistudio.google.com/apikey", isFree: true, models: ["gemini-3.5-flash-lite", "gemini-3.5-flash"]),
        TransGramAIPreset(kind: "groq", name: "Groq (Llama, GPT-OSS)", base: "https://api.groq.com/openai/v1", model: "llama-3.3-70b-versatile", keyUrl: "https://console.groq.com/keys", isFree: true, models: ["llama-3.3-70b-versatile", "openai/gpt-oss-120b", "openai/gpt-oss-20b", "llama-3.1-8b-instant"]),
        TransGramAIPreset(kind: "openrouter", name: "OpenRouter", base: "https://openrouter.ai/api/v1", model: "openrouter/free", keyUrl: "https://openrouter.ai/keys", isFree: true, models: ["openrouter/free"]),
        TransGramAIPreset(kind: "openai", name: "OpenAI (ChatGPT)", base: "https://api.openai.com/v1", model: "gpt-4o-mini", keyUrl: "https://platform.openai.com/api-keys", isFree: false, models: ["gpt-4o-mini", "gpt-4.1-mini"]),
        TransGramAIPreset(kind: "anthropic", name: "Claude (Anthropic)", base: "https://api.anthropic.com", model: "claude-haiku-5-5", keyUrl: "https://console.anthropic.com/settings/keys", isFree: false, models: ["claude-haiku-5-5", "claude-sonnet-5-5"]),
        TransGramAIPreset(kind: "custom", name: "Own server (OpenAI-compatible)", base: "", model: "", keyUrl: "", isFree: false, models: [])
    ]

    public static let aiStyles: [(id: String, name: String)] = [("casual", "Casual texting"), ("match", "Match the original"), ("polite", "Polite")]

    public static var aiKind: String {
        let kind = self.setting("ai_kind")
        return kind.isEmpty ? "gemini" : kind
    }

    public static var aiPreset: TransGramAIPreset {
        return self.aiPresets.first(where: { $0.kind == self.aiKind }) ?? self.aiPresets[0]
    }

    public static var aiModel: String {
        let model = self.setting("ai_model")
        return model.isEmpty ? self.aiPreset.model : model
    }

    public static var aiBase: String {
        return self.cleanAddress(self.aiKind == "custom" ? self.setting("ai_base") : self.aiPreset.base)
    }

    public static var aiStyle: String {
        let style = self.setting("ai_style")
        return style.isEmpty ? "casual" : style
    }

    /// How many earlier messages of the chat go along (0 = none).
    public static var aiContext: Int {
        return max(0, min(30, Int(self.setting("ai_context")) ?? 10))
    }

    /// Each service keeps its own key and model when you switch.
    public static func switchAI(to kind: String) {
        let old = self.aiKind
        if old != kind {
            self.setSetting("ai_key_" + old, self.setting("ai_key"))
            self.setSetting("ai_model_" + old, self.setting("ai_model"))
            self.setSetting("ai_key", self.setting("ai_key_" + kind))
            self.setSetting("ai_model", self.setting("ai_model_" + kind))
        }
        self.setSetting("ai_kind", kind)
    }

    static func aiInstructions(target: String, style: String, withContext: Bool) -> String {
        let name = self.englishName(target)
        var s = "You translate messages in a private chat (texting between friends, family or a partner). "
        s += "Translate every string in \"translate\" into \(name) (\(target)). "
        switch style {
        case "polite":
            s += "Use a friendly but polite register. "
        case "match":
            s += "Keep exactly the register of the original: casual stays casual, formal stays formal. "
        default:
            s += "Write it the way a native speaker of that language would text it: casual, natural and short, never stiff or formal. "
            s += "Use the informal 'you' (tu/du/jij/ты…), everyday words and common chat abbreviations where a native would. "
        }
        s += "Keep the meaning, tone, humour, slang, swearing, emoji, line breaks and punctuation style (no capital letters or full stop added if the original has none). "
        s += "Translate idioms and slang by meaning, not word for word. Very short messages (\"wyd\", \"omw\", \"np\", \"ngl\") get the natural short equivalent. "
        s += "Don't translate names, links or @usernames. Don't add explanations, quotes or notes. "
        if withContext {
            s += "\"recent_chat\" holds the last messages of this chat, oldest first, for context only (don't translate them): "
            s += "lines starting with \"Me:\" were written by the phone's owner, the others by the person named. "
            s += "Use it to understand what short messages refer to, who is speaking, and the right gender and forms of address. "
        }
        s += "If a string already is in \(name), return it unchanged. "
        s += "Reply with ONLY a JSON array of strings, same length and order as \"translate\", like [\"…\", \"…\"] (plain strings, not objects): no code fences, no label, no other text."
        return s
    }

    private static func ai(_ texts: [String], _ target: String, _ context: [String]) throws -> [TransGramResult] {
        let kind = self.aiKind, model = self.aiModel, key = self.setting("ai_key"), base = self.aiBase
        if base.isEmpty {
            throw TransGramError.failed("No server address set for the AI model")
        }
        let context = self.aiContext > 0 ? Array(context.suffix(self.aiContext)) : []
        let instructions = self.aiInstructions(target: target, style: self.aiStyle, withContext: !context.isEmpty)
        var input: [String: Any] = ["translate": texts]
        if !context.isEmpty {
            input["recent_chat"] = context
        }
        let content = String(decoding: try self.payload(input), as: UTF8.self)

        var reply: String
        if kind == "anthropic" {
            let data = try self.request("Claude", base + "/v1/messages", body: self.payload([
                "model": model, "max_tokens": 4096, "system": instructions, "messages": [["role": "user", "content": content]]
            ] as [String: Any]), headers: ["x-api-key": key, "anthropic-version": "2023-06-01"], timeout: 60.0)
            guard let blocks = (try self.json(data, "Claude") as? [String: Any])?["content"] as? [[String: Any]] else {
                throw self.unexpected("Claude")
            }
            reply = blocks.compactMap { $0["type"] as? String == "text" ? $0["text"] as? String : nil }.joined()
        } else {
            var body: [String: Any] = ["model": model, "messages": [["role": "system", "content": instructions], ["role": "user", "content": content]]]
            if kind == "gemini" {
                body["reasoning_effort"] = "low" // Gemini 3 always "thinks" first; keep that short for chat messages
            } else {
                body["temperature"] = 0
            }
            let data = try self.request("AI model", base + "/chat/completions", body: self.payload(body), headers: key.isEmpty ? [:] : ["Authorization": "Bearer " + key], timeout: 60.0)
            guard let choices = (try self.json(data, "AI model") as? [String: Any])?["choices"] as? [[String: Any]], let text = (choices.first?["message"] as? [String: Any])?["content"] as? String else {
                throw self.unexpected("The AI model")
            }
            reply = text
        }
        reply = reply.replacingOccurrences(of: "(?s)<think>.*?</think>", with: "", options: .regularExpression)
        let list = try self.parseAIList(reply, expected: texts.count, target: target)
        let provider = (kind == "custom" ? "AI" : self.aiPreset.name) + " · " + model
        return list.map { TransGramResult(text: $0, provider: provider) }
    }

    /// Finds the list of translations however the model wrapped it: code fences, "[json …]", {"translations": […]},
    /// text around it, a list inside a list, or a little object per message.
    static func parseAIList(_ reply: String, expected: Int, target: String) throws -> [String] {
        let r = reply.replacingOccurrences(of: "```json", with: "", options: .caseInsensitive).replacingOccurrences(of: "```", with: "").trimmingCharacters(in: .whitespacesAndNewlines)
        func parse(_ range: ClosedRange<String.Index>) -> Any? {
            return try? JSONSerialization.jsonObject(with: Data(r[range].utf8))
        }
        var wrongCount: Int?
        func accept(_ value: Any?) -> [String]? {
            guard var list = value as? [Any] else {
                return nil
            }
            if list.count == 1, let inner = list[0] as? [Any] {
                list = inner
            }
            let strings = list.compactMap { self.unwrapItem($0, target: target) }
            if strings.count != list.count {
                return nil
            }
            if strings.count == expected {
                return strings
            }
            wrongCount = wrongCount ?? strings.count
            return nil
        }
        let opening = r.indices.filter { r[$0] == "[" }.prefix(20)
        let closing = r.indices.filter { r[$0] == "]" }.suffix(20).reversed()
        for a in opening {
            for b in closing where b > a {
                if let list = accept(parse(a ... b)) {
                    return list
                }
            }
        }
        if let a = r.firstIndex(of: "{"), let b = r.lastIndex(of: "}"), a < b, let object = parse(a ... b) as? [String: Any] {
            for value in object.values {
                if let list = accept(value) {
                    return list
                }
            }
        }
        if let wrongCount {
            throw TransGramError.failed("The AI model returned \(wrongCount) translations for \(expected) messages")
        }
        throw TransGramError.failed("The AI model didn't answer with a list of translations")
    }

    private static func unwrapItem(_ item: Any, target: String) -> String? {
        var object = item as? [String: Any]
        if let text = item as? String {
            let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
            guard trimmed.hasPrefix("{"), trimmed.hasSuffix("}"), let parsed = (try? JSONSerialization.jsonObject(with: Data(trimmed.utf8))) as? [String: Any] else {
                return text
            }
            object = parsed
        }
        guard let object else {
            return nil
        }
        for key in ["translation", "translated", target, self.normalize(target), "text", "t", "output"] {
            if let value = object[key] as? String {
                return value
            }
        }
        let rest = object.filter { !["original", "source", "input", "id", "lang", "language"].contains($0.key.lowercased()) }.compactMap { $0.value as? String }
        return rest.count == 1 ? rest[0] : nil
    }

    /// The models this key can use, read from the service itself.
    public static func listAIModels(completion: @escaping (Result<[String], TransGramError>) -> Void) {
        let kind = self.aiKind, key = self.setting("ai_key"), base = self.aiBase
        self.foreground.addOperation {
            let result: Result<[String], TransGramError>
            do {
                var headers: [String: String] = [:]
                if kind == "anthropic" {
                    headers = ["x-api-key": key, "anthropic-version": "2023-06-01"]
                } else if !key.isEmpty {
                    headers = ["Authorization": "Bearer " + key]
                }
                let data = try self.request("AI model", base + (kind == "anthropic" ? "/v1/models" : "/models"), headers: headers, timeout: 15.0)
                guard let list = (try self.json(data, "AI model") as? [String: Any])?["data"] as? [[String: Any]] else {
                    throw self.unexpected("The AI model")
                }
                result = .success(self.filterModels(list.compactMap { $0["id"] as? String }, kind: kind))
            } catch let error as TransGramError {
                result = .failure(error)
            } catch {
                result = .failure(.failed(error.localizedDescription))
            }
            DispatchQueue.main.async {
                completion(result)
            }
        }
    }

    static func filterModels(_ ids: [String], kind: String) -> [String] {
        let unusable = ["embed", "tts", "whisper", "image", "vision-only", "guard", "audio", "veo", "aqa"]
        var out = Set<String>()
        for id in ids {
            let id = id.hasPrefix("models/") ? String(id.dropFirst(7)) : id
            let l = id.lowercased()
            if id.isEmpty || unusable.contains(where: { l.contains($0) }) {
                continue
            }
            if kind == "openrouter" && !id.hasSuffix(":free") && id != "openrouter/free" {
                continue
            }
            if kind == "gemini" && !l.hasPrefix("gemini") && !l.hasPrefix("gemma") {
                continue
            }
            out.insert(id)
        }
        return out.sorted()
    }

    // MARK: - Messages not worth a request

    private static let trivialWords: Set<String> = [
        "ok", "okay", "okk", "okkk", "k", "kk", "lol", "lmao", "lmfao", "rofl", "haha", "hahaha", "hahahaha", "hehe", "hihi",
        "xd", "xdd", "omg", "wow", "hmm", "hm", "mm", "mhm", "ah", "oh", "uh", "ahh", "ohh", "aww", "yay", "brb", "gg", "ty", "thx", "np"
    ]

    /// Only emoji, punctuation, numbers, a link, or a word like "ok" that means the same everywhere.
    static func isTrivial(_ text: String) -> Bool {
        let text = text.trimmingCharacters(in: .whitespacesAndNewlines)
        if text.range(of: "^https?://\\S+$", options: [.regularExpression, .caseInsensitive]) != nil {
            return true
        }
        let words = text.lowercased().split(whereSeparator: { !$0.isLetter })
        for word in words {
            let word = String(word)
            let squashed = word.replacingOccurrences(of: "(.)\\1{2,}", with: "$1$1", options: .regularExpression)
            if self.trivialWords.contains(word) || self.trivialWords.contains(squashed) {
                continue
            }
            if word.range(of: "^(ha|he|hi|ja|xa){2,}h?$", options: .regularExpression) != nil {
                continue
            }
            return false
        }
        return true
    }
}
