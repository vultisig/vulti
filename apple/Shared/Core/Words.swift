// The apps' text in the device's language (i18n/README.md): i18n/words/*.json
// in the bundle, keyed by the English text as it stands in the code. The Mac,
// the iPhone, the watch and the extensions all read it here, with the same
// words as Android and the desktop (engine/Words.kt). Not Localizable.strings:
// one table serves every app.
//
// What another device, the browser extension or an AI agent reads stays
// English: it is made inside [Words.inEnglish]. What is stored or compared is
// never passed through here.
import Foundation

/// `en` in the device's language; {0}, {1} are `values`. scripts/i18n.py finds the text here, so it is always written out.
/// One English word with two meanings: tr("Back||of a card"); what follows || only tells them apart and is never shown.
func tr(_ en: String, _ values: Any...) -> String {
    Words.put(Words.current.text(en) ?? Words.plain(en), values)
}

/// A count: {0} is `n`, {1} on are `values`, in the form the language has for that number.
func trn<N: BinaryInteger>(_ n: N, _ en: String, _ values: Any...) -> String {
    let t = Words.current
    return Words.put(t.counted(Int(n), en), [Words.number(Int(n), t.language)] + values)
}

/// Marks English text translated later, by `say`: a raw value's label, an error's message.
func shown(_ en: String) -> String { en }

/// English text that comes ready-made (`shown`, or the core's: i18n/core.json) in the device's language; anything else as it is.
func say(_ text: String) -> String { Words.current.ready(text) }

enum Words {
    static let languages = ["de", "es", "fr", "it", "ja", "ko", "nl", "pl", "pt-BR", "zh-Hans"]

    @TaskLocal private static var english = false

    /// Text for a reader other than the person at this device.
    static func inEnglish<T>(_ body: () throws -> T) rethrows -> T {
        try $english.withValue(true, operation: body)
    }

    /// The person's own list, best first; the app's own language in Settings comes first in it. The system restarts
    /// the app when it changes, so it is read once.
    private nonisolated(unsafe) static var table = load(pick(Locale.preferredLanguages))
    private nonisolated(unsafe) static var englishTable = load("en")

    private static func load(_ language: String) -> Table {
        Table(language, read(language), core: language == "en" ? [:] : read("core"))
    }

    /// The test harness, at its start: a tool has no resources of its own, so `folder` is i18n/.
    static func use(_ language: String, from folder: URL) {
        Self.folder = folder
        table = load(language)
        englishTable = load("en")
    }
    private nonisolated(unsafe) static var folder: URL?

    static var current: Table { english ? englishTable : table }
    /// The language shown now.
    static var language: String { current.language }

    /// The first of `preferred` there is; English where it comes before any other, or none is there.
    static func pick(_ preferred: [String]) -> String {
        for id in preferred {
            let l = Locale.Language(identifier: id)
            switch l.languageCode?.identifier {
            case "en": return "en"
            case "pt": return "pt-BR"
            // Traditional Chinese is another language here.
            case "zh":
                if l.script?.identifier == "Hans" || (l.script == nil && !["TW", "HK", "MO"].contains(l.region?.identifier ?? "")) {
                    return "zh-Hans"
                }
            case let code?: if languages.contains(code) { return code }
            case nil: continue
            }
        }
        return "en"
    }

    private static func read(_ name: String) -> [String: Any] {
        let own = folder.map { $0.appendingPathComponent(name == "core" ? "core.json" : "words/\(name).json") }
        guard let url = own ?? Bundle.main.url(forResource: name, withExtension: "json", subdirectory: "words")
                ?? Bundle.main.url(forResource: name, withExtension: "json"),
              let data = try? Data(contentsOf: url) else { return [:] }
        return (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] ?? [:]
    }

    static func plain(_ en: String) -> String { en.range(of: "||").map { String(en[..<$0.lowerBound]) } ?? en }

    /// `text` with {0}, {1} filled in, in one pass: a value that holds "{1}" itself stays as it is.
    static func put(_ text: String, _ values: [Any]) -> String {
        guard !values.isEmpty, text.contains("{") else { return text }
        var out = "", rest = Substring(text)
        while let open = rest.firstIndex(of: "{") {
            out += rest[..<open]
            let digit = rest.index(after: open)
            if digit < rest.endIndex, let i = rest[digit].wholeNumberValue, i < values.count,
               let close = rest.index(digit, offsetBy: 1, limitedBy: rest.endIndex), close < rest.endIndex, rest[close] == "}" {
                out += "\(values[i])"
                rest = rest[rest.index(after: close)...]
            } else {
                out += "{"
                rest = rest[digit...]
            }
        }
        return out + rest
    }

    /// What stands before a number's decimals in the app's language: "." or ",".
    static var decimalPoint: String { (language == "en" ? Locale.current : Locale(identifier: language)).decimalSeparator ?? "." }

    static func number(_ n: Int, _ language: String) -> String {
        n.formatted(.number.locale(language == "en" ? .current : Locale(identifier: language)))
    }

    /// A line as a sentence: a capital, and the language's own full stop.
    static func sentence(_ line: String) -> String {
        var s = capital(line)
        while let c = s.last, c == "." || c == "。" { s.removeLast() }
        return s + (["ja", "zh-Hans"].contains(language) ? "。" : ".")
    }

    /// A label inside a sentence: lower case, but for German, whose nouns keep their capital.
    static func inline(_ label: String) -> String { language == "de" ? label : label.lowercased() }

    static func capital(_ line: String) -> String { line.prefix(1).uppercased() + line.dropFirst() }

    /// The plural form for whole numbers (CLDR), as scripts/i18n.py checks them.
    static func form(_ language: String, _ n: Int) -> String {
        switch language {
        case "ja", "ko", "zh-Hans": "other"
        case "fr", "pt-BR": n == 0 || n == 1 ? "one" : "other"
        case "pl": n == 1 ? "one" : (2...4).contains(n % 10) && !(12...14).contains(n % 100) ? "few" : "many"
        default: n == 1 ? "one" : "other"
        }
    }

    final class Table: @unchecked Sendable {
        let language: String
        private let words: [String: Any]
        /// The core's lines with values in them: "Get for {0}", what finds one, how its value is shown.
        private let lines: [(en: String, find: NSRegularExpression, how: String)]

        fileprivate init(_ language: String, _ words: [String: Any], core: [String: Any]) {
            self.language = language
            self.words = words
            lines = core.keys.filter { $0.contains("{0}") }.sorted { $0.count > $1.count }.compactMap { en in
                let parts = en.replacingOccurrences(of: #"\{\d\}"#, with: "\u{0}", options: .regularExpression)
                    .components(separatedBy: "\u{0}").map(NSRegularExpression.escapedPattern)
                guard let find = try? NSRegularExpression(pattern: "^" + parts.joined(separator: "(.+)") + "$",
                                                          options: .dotMatchesLineSeparators) else { return nil }
                return (en, find, core[en] as? String ?? "")
            }
        }

        func text(_ en: String) -> String? { words[en] as? String }

        func counted(_ n: Int, _ en: String) -> String {
            guard let forms = words[en] as? [String: String] else { return en }
            return forms[Words.form(language, n)] ?? forms["other"] ?? forms["many"] ?? en
        }

        func ready(_ line: String) -> String {
            if language == "en" { return line }
            if let t = text(line) { return t }
            for (en, find, how) in lines {
                guard let m = find.firstMatch(in: line, range: NSRange(line.startIndex..., in: line)) else { continue }
                var values = (1..<m.numberOfRanges).compactMap { Range(m.range(at: $0), in: line).map { String(line[$0]) } }
                if how == "count" {
                    guard let n = Int(values[0].replacingOccurrences(of: ",", with: "")) else { continue }
                    return Words.put(counted(n, en), [Words.number(n, language)] + values.dropFirst())
                }
                guard let t = text(en) else { return line }
                // "nested": the value is a line of the core's too.
                if how == "nested" { values[0] = ready(values[0]) }
                return Words.put(t, values)
            }
            return line
        }
    }
}
