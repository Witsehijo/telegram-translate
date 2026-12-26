// Checks TransGram's translators on a Mac (or Linux): see .github/workflows/ios-check.yml
import Foundation
#if canImport(NaturalLanguage)
import NaturalLanguage
#endif

var failures = 0
func check(_ name: String, _ ok: Bool, _ detail: @autoclosure () -> String = "") {
    print((ok ? "ok    " : "FAIL  ") + name + (ok ? "" : "  " + detail()))
    if !ok { failures += 1 }
}
typealias T = TransGramTranslator

// The AI's answer, however it is wrapped
let wrapped: [(String, String)] = [
    ("plain", #"["да","нет"]"#),
    ("fences", "```json\n[\"да\", \"нет\"]\n```"),
    ("label", #"[json ["да","нет"]]"#),
    ("object", #"{"translations": ["да","нет"]}"#),
    ("text around", #"Here you go: ["да","нет"] hope [this] helps"#),
    ("nested", #"[["да","нет"]]"#),
    ("objects", #"[{"text":"да"},{"original":"no","translation":"нет"}]"#),
    ("language keys", #"[{"en":"yes","ru":"да"},{"en":"no","ru":"нет"}]"#),
    ("objects as text", #"["{\"translation\":\"да\"}","{\"translation\":\"нет\"}"]"#)
]
for (name, reply) in wrapped {
    let list = try? T.parseAIList(reply, expected: 2, target: "ru")
    check("AI answer: " + name, list == ["да", "нет"], "\(String(describing: list))")
}
check("AI answer: brackets in a message", (try? T.parseAIList(#"["a [b] c"]"#, expected: 1, target: "en")) == ["a [b] c"])
check("AI answer: wrong count is refused", (try? T.parseAIList(#"["да"]"#, expected: 2, target: "ru")) == nil)
check("AI answer: no list is refused", (try? T.parseAIList("sorry, no", expected: 1, target: "ru")) == nil)

// Not worth a request
for text in ["ok", "Lol", "hahaha", "xaxaxa", "👍👍", "https://example.com/a?b", "123", "okkkkk", "lol 😂"] {
    check("skipped: " + text, T.isTrivial(text))
}
for text in ["omw", "wyd", "привет", "ok see you", "look https://example.com"] {
    check("translated: " + text, !T.isTrivial(text))
}

// Languages
check("codes", ["nb", "pt-BR", "zh", "zh-Hant", "zh_TW", "EN"].map(T.normalize) == ["no", "pt", "zh-CN", "zh-TW", "zh-TW", "en"])
check("html", T.unescapeHtml("a&lt;b&gt; &amp;amp; &#39;c&#x27;<br>d&quot;") == "a<b> &amp; 'c'\nd\"", T.unescapeHtml("a&lt;b&gt; &amp;amp; &#39;c&#x27;<br>d&quot;"))
check("address", T.cleanAddress(" my.server/v1// ") == "https://my.server/v1")

// Google's answers
func dict(_ json: String, _ count: Int) -> [String]? {
    return (try? T.parseGoogleDict(try JSONSerialization.jsonObject(with: Data(json.utf8)), count: count))?.map { $0.text + "|" + $0.detected }
}
check("Google: one", dict(#"["привет","en"]"#, 1) == ["привет|en"])
check("Google: one, nested", dict(#"[["привет","en"]]"#, 1) == ["привет|en"])
check("Google: two", dict(#"[["да","en"],["нет","en"]]"#, 2) == ["да|en", "нет|en"])
check("Google: too few", dict(#"[["да","en"]]"#, 2) == nil)

// Order
T.resetOrder()
check("default order", T.order.map { $0.rawValue } == ["deepl", "azure", "gcloud", "google", "google2", "google3", "libre", "lingva", "ai", "device"])
T.moveAI(first: true)
check("AI first", T.order.first == .ai && T.order.count == 10)
T.resetOrder()

// Errors, labels
check("error text", T.errorDetail(Data(#"{"error":{"message":"model not found"}}"#.utf8)) == "model not found")
check("labels", ["Google Gemini · x", "Claude (Anthropic) · y", "DeepL", "On this iPhone", "Google API"].map { T.shortLabel($0) } == ["Gemini", "Claude", "DeepL", "offline", "Google API"])
check("models", T.filterModels(["models/gemini-3.5-flash", "models/text-embedding-004", "models/gemini-tts"], kind: "gemini") == ["gemini-3.5-flash"])

// The free services, live. They may refuse a server's address, so a refusal is only noted.
var anyAnswered = false
for service in [TransGramService.google, .google2, .google3, .lingva] {
    let started = Date()
    let result = Result { try T.translate(with: service, ["Good morning", "See you tomorrow & bye"], to: "ru") }
    let text = (try? result.get())?.map { $0.text }.joined(separator: " | ")
    let line = "live \(service.name): " + (text ?? "\(result)") + String(format: " (%.1f s)", Date().timeIntervalSince(started))
    let ok = text?.range(of: "[а-я]{3}", options: [.regularExpression, .caseInsensitive]) != nil
    print((ok ? "ok    " : "note  ") + line)
    anyAnswered = anyAnswered || ok
}
// The whole chain with the fallbacks, and the cache
if anyAnswered {
    let first = try? T.translateNow(["Good evening", "ok"], to: "ru", context: [])
    check("chain", first?.count == 2 && first?[0].provider.isEmpty == false && first?[1].text == "ok", "\(String(describing: first))")
    check("label of a received message", T.label(text: "Good evening", isOutgoing: false, shownLanguage: "ru") == first?.first.flatMap { T.shortLabel($0.provider) })
}
check("no label without translation", T.label(text: "Never seen", isOutgoing: false, shownLanguage: "ru") == nil)

print(failures == 0 ? "All checks passed" : "\(failures) checks failed")
exit(failures == 0 ? 0 : 1)
