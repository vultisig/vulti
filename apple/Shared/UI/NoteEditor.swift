// Notes (docs/APP-UI.md "Notes"): a secure note is Markdown, written in
// a page like Apple's Notes. The editor hides the marks and shows what
// they mean: headings large, **bold** bold, a checklist a round box to
// tick, a bullet a dot, a link its words in gold, a picture the picture.
// Typed Markdown works too. The text saved is the Markdown, word for word,
// so every app and agent reads the same note.
import PhotosUI
import SwiftUI
#if os(iOS)
import UIKit
typealias NoteFont = UIFont
typealias NoteColor = UIColor
typealias NoteImage = UIImage
#else
import AppKit
typealias NoteFont = NSFont
typealias NoteColor = NSColor
typealias NoteImage = NSImage
#endif

extension NSAttributedString.Key {
    /// On a checklist's `- [ ]`: where its `[` is, for a tap to tick it.
    static let noteCheck = NSAttributedString.Key("vultiNoteCheck")
    /// On a link's text: where it goes.
    static let noteLink = NSAttributedString.Key("vultiNoteLink")
    /// On a picture's line: the file entry it shows.
    static let notePicture = NSAttributedString.Key("vultiNotePicture")
    /// A mark the page does not show: laid out as nothing.
    static let noteHidden = NSAttributedString.Key("vultiNoteHidden")
    /// An empty item's mark: laid out, so the line has its place, but not
    /// shown. The cursor skips it as it skips a hidden mark.
    static let noteClear = NSAttributedString.Key("vultiNoteClear")
    /// On a line's own hidden mark: what is drawn in its place, a
    /// `NoteMarkdown.Drawn`.
    static let noteMark = NSAttributedString.Key("vultiNoteMark")
}

/// What a tap or click landed on.
enum NoteHit {
    case check(Int)
    case link(URL)
}

/// The Markdown a note understands, and how the editor shows it.
enum NoteMarkdown {
    // A line's own mark: 1 indent, 2 heading #s, 3-4 checklist (bullet,
    // state), 5 bullet, 6-7 number and its . or ), 8 quote >s.
    static let lineMark = try! NSRegularExpression(
        pattern: #"^([ \t]*)(?:(#{1,6})[ \t]+|([-*+])[ \t]+\[([ xX])\](?:[ \t]+|$)|([-*+])[ \t]+|(\d{1,9})([.)])[ \t]+|(>+)[ \t]?)"#)
    private static let rule = try! NSRegularExpression(pattern: #"^[ \t]*([-*_])(?:[ \t]*\1){2,}[ \t]*$"#)
    /// A picture: `![](vulti:<file entry id>)` on a line of its own.
    static let picture = try! NSRegularExpression(pattern: #"^!\[[^\]\n]*\]\(vulti:([A-Za-z0-9_-]{1,64})\)[ \t]*$"#)
    private static let tableRow = try! NSRegularExpression(pattern: #"^[ \t]*\|.*\|[ \t]*$"#)
    private static let tableMarks = try! NSRegularExpression(pattern: #"[|:]|(?<=\|)[ \t]*-{3,}[ \t]*(?=\|)"#)
    private static let code = try! NSRegularExpression(pattern: #"`([^`\n]+)`"#)
    private static let image = try! NSRegularExpression(pattern: #"!\[([^\]\n]*)\]\(([^)\s]+)\)"#)
    private static let link = try! NSRegularExpression(pattern: #"(?<!!)\[([^\]\n]+)\]\(([^)\s]+)\)"#)
    private static let bold = try! NSRegularExpression(pattern: #"(\*\*|__)(?=\S)(.+?)(?<=\S)\1"#)
    private static let italic = try! NSRegularExpression(
        pattern: #"(?<![*\w])\*(?=[^\s*])(.+?)(?<=[^\s*])\*(?!\*)|(?<![_\w])_(?=[^\s_])(.+?)(?<=[^\s_])_(?!\w)"#)
    private static let strike = try! NSRegularExpression(pattern: #"~~(?=\S)(.+?)(?<=\S)~~"#)
    private static let bareURL = try! NSRegularExpression(pattern: #"\b(?:https?://|mailto:)[^\s<>()\[\]]+[^\s<>()\[\].,;:!?'"]"#)

    /// What the page draws in place of a line's hidden mark.
    enum Drawn: String { case heading, bullet, check, checked, quote, rule }

    /// How far a list moves in at each level.
    static func step(_ size: CGFloat) -> CGFloat { (size * 1.5).rounded() }
    /// A checklist's round box.
    static func box(_ size: CGFloat) -> CGFloat { (size * 1.15).rounded() }

    /// The body text size: Notes' own.
    static var bodySize: CGFloat {
        #if os(iOS)
        UIFont.preferredFont(forTextStyle: .body).pointSize
        #else
        14
        #endif
    }

    // MARK: look

    /// Sets the whole note's look from its Markdown. Only attributes
    /// change, never a character.
    static func style(_ s: NSTextStorage, size: CGFloat, pictures: NotePictures? = nil) {
        let str = s.string as NSString
        let all = NSRange(location: 0, length: str.length)
        let para = NSMutableParagraphStyle()
        para.paragraphSpacing = size * 0.3
        para.lineSpacing = 2
        s.setAttributes([.font: NoteFont.systemFont(ofSize: size), .foregroundColor: Ink.text, .paragraphStyle: para],
                        range: all)
        var inFence = false
        var start = 0
        while start < str.length {
            var end = 0, contentsEnd = 0
            str.getLineStart(nil, end: &end, contentsEnd: &contentsEnd, for: NSRange(location: start, length: 0))
            styleLine(s, NSRange(location: start, length: contentsEnd - start), size: size, para: para, fence: &inFence,
                      pictures: pictures)
            start = end
        }
    }

    private static func styleLine(_ s: NSTextStorage, _ line: NSRange, size: CGFloat, para: NSParagraphStyle,
                                  fence: inout Bool, pictures: NotePictures?) {
        let text = s.string
        let str = text as NSString
        let mono = NoteFont.monospacedSystemFont(ofSize: size * 0.9, weight: .regular)
        if str.substring(with: line).trimmingCharacters(in: .whitespaces).hasPrefix("```") {
            s.addAttributes([.font: mono, .foregroundColor: Ink.faint], range: line)
            fence.toggle()
            return
        }
        if fence {
            s.addAttributes([.font: mono, .backgroundColor: Ink.codeBack], range: line)
            return
        }
        guard line.length > 0 else { return }
        if rule.firstMatch(in: text, range: line) != nil {
            // A line across the page.
            s.addAttributes([.noteHidden: true, .noteMark: Drawn.rule.rawValue], range: line)
            return
        }
        if let m = picture.firstMatch(in: text, range: line) {
            // The picture is drawn in the space under its line
            // (NoteLayoutManager); its mark shows, small and faint, only
            // while the picture is not here to draw.
            let id = str.substring(with: m.range(at: 1))
            let room = NSMutableParagraphStyle()
            room.setParagraphStyle(para)
            if let shown = pictures?.shownSize(id) {
                room.paragraphSpacing = shown.height + 10
                room.lineSpacing = 0
                s.addAttributes([.font: NoteFont.systemFont(ofSize: 2), .noteHidden: true,
                                 .paragraphStyle: room, .notePicture: id], range: line)
            } else {
                pictures?.want(id)
                s.addAttributes([.font: NoteFont.systemFont(ofSize: size * 0.7), .foregroundColor: Ink.faint,
                                 .paragraphStyle: room, .notePicture: id], range: line)
            }
            return
        }
        if tableRow.firstMatch(in: text, range: line) != nil {
            s.addAttribute(.font, value: mono, range: line)
            for m in tableMarks.matches(in: text, range: line) {
                s.addAttribute(.foregroundColor, value: Ink.faint, range: m.range)
            }
            inline(s, line, size: size)
            return
        }
        var rest = line
        if let m = lineMark.firstMatch(in: text, range: line) {
            let mark = m.range
            rest = NSRange(location: NSMaxRange(mark), length: NSMaxRange(line) - NSMaxRange(mark))
            let p = NSMutableParagraphStyle()
            p.setParagraphStyle(para)
            let indent = str.substring(with: m.range(at: 1))
            let level = CGFloat(indent.reduce(0) { $0 + ($1 == "\t" ? 2 : 1) } / 2)
            // An empty item keeps its mark laid out (see `.noteClear`).
            let empty = str.substring(with: rest).trimmingCharacters(in: .whitespaces).isEmpty
            func hide(_ drawn: Drawn, _ extra: [NSAttributedString.Key: Any] = [:]) {
                var a = extra
                a[.noteMark] = drawn.rawValue
                if empty {
                    a[.noteClear] = true
                    a[.foregroundColor] = NoteColor.clear
                    let font = s.attribute(.font, at: mark.location, effectiveRange: nil) as? NoteFont
                    let w = (str.substring(with: mark) as NSString)
                        .size(withAttributes: [.font: font ?? NoteFont.systemFont(ofSize: size)]).width
                    p.firstLineHeadIndent = max(0, p.headIndent - w)
                } else {
                    a[.noteHidden] = true
                }
                s.addAttributes(a, range: mark)
            }
            func indented(_ x: CGFloat) {
                p.firstLineHeadIndent = x
                p.headIndent = x
            }
            if m.range(at: 2).location != NSNotFound {
                let level = m.range(at: 2).length
                let scale: [CGFloat] = [1.6, 1.35, 1.15, 1.05, 1, 1]
                let weight: NoteFont.Weight = level <= 2 ? .bold : .semibold
                s.addAttribute(.font, value: NoteFont.systemFont(ofSize: (size * scale[level - 1]).rounded(), weight: weight),
                               range: line)
                hide(.heading)
                p.paragraphSpacingBefore = size * 0.4
            } else if m.range(at: 3).location != NSNotFound {
                let ticked = str.substring(with: m.range(at: 4)) != " "
                indented(level * step(size) + box(size) + 8)
                hide(ticked ? .checked : .check, [.noteCheck: m.range(at: 4).location - 1])
                if ticked {
                    s.addAttributes([.strikethroughStyle: NSUnderlineStyle.single.rawValue,
                                     .foregroundColor: Ink.muted], range: rest)
                }
            } else if m.range(at: 5).location != NSNotFound {
                indented((level + 1) * step(size))
                hide(.bullet)
            } else if m.range(at: 6).location != NSNotFound {
                // A number shows as typed, in gold; wrapped lines start
                // under the text.
                s.addAttribute(.foregroundColor, value: Ink.gold, range: NSUnionRange(m.range(at: 6), m.range(at: 7)))
                let shown = NSRange(location: m.range(at: 6).location, length: NSMaxRange(mark) - m.range(at: 6).location)
                let start = level * step(size)
                s.addAttribute(.noteHidden, value: true, range: m.range(at: 1))
                p.firstLineHeadIndent = start
                p.headIndent = start + (str.substring(with: shown) as NSString)
                    .size(withAttributes: [.font: NoteFont.systemFont(ofSize: size)]).width
            } else {
                indented(level * step(size) + CGFloat(m.range(at: 8).length) * 14)
                hide(.quote)
                s.addAttribute(.foregroundColor, value: Ink.muted, range: rest)
            }
            s.addAttribute(.paragraphStyle, value: p, range: line)
        }
        inline(s, rest, size: size)
    }

    /// Bold, italic, struck, code, links and pictures within a line.
    private static func inline(_ s: NSTextStorage, _ r: NSRange, size: CGFloat) {
        guard r.length > 0 else { return }
        let text = s.string
        var taken: [NSRange] = []
        func free(_ x: NSRange) -> Bool { !taken.contains { NSIntersectionRange($0, x).length > 0 } }
        for m in code.matches(in: text, range: r) {
            s.addAttribute(.font, value: NoteFont.monospacedSystemFont(ofSize: size * 0.9, weight: .regular), range: m.range)
            s.addAttribute(.backgroundColor, value: Ink.codeBack, range: m.range(at: 1))
            hidden(s, NSRange(location: m.range.location, length: 1))
            hidden(s, NSRange(location: NSMaxRange(m.range) - 1, length: 1))
            taken.append(m.range)
        }
        for m in image.matches(in: text, range: r) where free(m.range) {
            faint(s, m.range)
            taken.append(m.range)
        }
        for m in link.matches(in: text, range: r) where free(m.range) {
            let label = m.range(at: 1)
            hidden(s, NSRange(location: m.range.location, length: 1))
            hidden(s, NSRange(location: NSMaxRange(label), length: NSMaxRange(m.range) - NSMaxRange(label)))
            if let url = openable((text as NSString).substring(with: m.range(at: 2))) {
                s.addAttributes([.foregroundColor: Ink.gold, .underlineStyle: NSUnderlineStyle.single.rawValue,
                                 .noteLink: url], range: label)
            }
            taken.append(m.range)
        }
        for m in bareURL.matches(in: text, range: r) where free(m.range) {
            if let url = openable((text as NSString).substring(with: m.range)) {
                s.addAttributes([.foregroundColor: Ink.gold, .underlineStyle: NSUnderlineStyle.single.rawValue,
                                 .noteLink: url], range: m.range)
            }
            taken.append(m.range)
        }
        for m in bold.matches(in: text, range: r) where free(m.range) {
            trait(s, m.range, bold: true, italic: false)
            hidden(s, NSRange(location: m.range.location, length: 2))
            hidden(s, NSRange(location: NSMaxRange(m.range) - 2, length: 2))
        }
        for m in italic.matches(in: text, range: r) where free(m.range) {
            trait(s, m.range, bold: false, italic: true)
            hidden(s, NSRange(location: m.range.location, length: 1))
            hidden(s, NSRange(location: NSMaxRange(m.range) - 1, length: 1))
        }
        for m in strike.matches(in: text, range: r) where free(m.range) {
            s.addAttribute(.strikethroughStyle, value: NSUnderlineStyle.single.rawValue, range: m.range)
            hidden(s, NSRange(location: m.range.location, length: 2))
            hidden(s, NSRange(location: NSMaxRange(m.range) - 2, length: 2))
        }
    }

    private static func faint(_ s: NSTextStorage, _ r: NSRange) {
        s.addAttribute(.foregroundColor, value: Ink.faint, range: r)
    }

    /// Where a line's own hidden mark is drawn: its line, and the glyph
    /// whose baseline it sits on. Measured from what follows the mark,
    /// as hidden glyphs at a line's start are laid out on the line before.
    static func markLine(_ mark: NSRange, layout: NSLayoutManager, storage: NSAttributedString) -> (CGRect, Int) {
        var after = NSMaxRange(mark)
        let str = storage.string as NSString
        while after < storage.length, str.character(at: after) != 10,
              storage.attribute(.noteHidden, at: after, effectiveRange: nil) != nil { after += 1 }
        if after < storage.length, storage.attribute(.noteClear, at: mark.location, effectiveRange: nil) == nil {
            let g = layout.glyphIndexForCharacter(at: after)
            return (layout.lineFragmentRect(forGlyphAt: g, effectiveRange: nil), g)
        }
        let extra = layout.extraLineFragmentRect
        if extra.height > 0 { return (extra, -1) }
        let g = layout.glyphIndexForCharacter(at: mark.location)
        return (layout.lineFragmentRect(forGlyphAt: g, effectiveRange: nil), g)
    }

    private static func hidden(_ s: NSTextStorage, _ r: NSRange) {
        s.addAttribute(.noteHidden, value: true, range: r)
    }

    // MARK: the cursor

    /// Where the cursor may stand when it lands on `p`, coming from `old`:
    /// never inside a hidden mark, and on a line with its own mark (a
    /// list's, a heading's) after it. Moving back past that mark goes to
    /// the line above.
    static func caret(_ p: Int, from old: Int, in s: NSAttributedString) -> Int {
        let n = s.length
        func skipped(_ i: Int) -> Bool {
            s.attribute(.noteHidden, at: i, effectiveRange: nil) != nil || s.attribute(.noteClear, at: i, effectiveRange: nil) != nil
        }
        guard p < n, skipped(p) else { return p }
        var lo = p, hi = p
        while lo > 0, skipped(lo - 1) { lo -= 1 }
        while hi < n, skipped(hi) { hi += 1 }
        let run = NSRange(location: lo, length: hi - lo)
        let str = s.string as NSString
        let lineStart = run.location == 0 || str.character(at: run.location - 1) == 10
        if lineStart && s.attribute(.noteMark, at: run.location, effectiveRange: nil) != nil {
            if p < old && old <= NSMaxRange(run) && run.location > 0 { return run.location - 1 }
            return NSMaxRange(run)
        }
        if p == run.location { return p }
        return p >= old ? NSMaxRange(run) : run.location
    }

    private static func trait(_ s: NSTextStorage, _ r: NSRange, bold: Bool, italic: Bool) {
        s.enumerateAttribute(.font, in: r) { v, sub, _ in
            if let f = v as? NoteFont { s.addAttribute(.font, value: f.with(bold: bold, italic: italic), range: sub) }
        }
    }

    /// Only web and mail links open; anything else in a note is just text.
    static func openable(_ s: String) -> URL? {
        guard let url = URL(string: s), let scheme = url.scheme?.lowercased(),
              ["http", "https", "mailto"].contains(scheme) else { return nil }
        return url
    }

    // MARK: hits

    /// What point `p` (in the text container's coordinates) is on: a
    /// checklist's box, or a link's text. Nil for anything else, and for
    /// the empty space past a line's end.
    static func hit(_ p: CGPoint, layout: NSLayoutManager, container: NSTextContainer, storage: NSTextStorage,
                    links: Bool) -> NoteHit? {
        guard storage.length > 0 else { return nil }
        let glyph = layout.glyphIndex(for: p, in: container)
        // A checklist's round box, in the margin before its first line.
        let start = (storage.string as NSString)
            .paragraphRange(for: NSRange(location: min(layout.characterIndexForGlyph(at: glyph), storage.length - 1), length: 0))
            .location
        if let box = storage.attribute(.noteCheck, at: start, effectiveRange: nil) as? Int,
           let style = storage.attribute(.paragraphStyle, at: start, effectiveRange: nil) as? NSParagraphStyle {
            var mark = NSRange()
            _ = storage.attribute(.noteCheck, at: start, effectiveRange: &mark)
            let first = markLine(mark, layout: layout, storage: storage).0
            if p.y >= first.minY, p.y <= first.maxY, p.x <= style.headIndent + container.lineFragmentPadding + 4 {
                return .check(box)
            }
        }
        let rect = layout.boundingRect(forGlyphRange: NSRange(location: glyph, length: 1), in: container)
        guard rect.insetBy(dx: -8, dy: -4).contains(p) else { return nil }
        let at = layout.characterIndexForGlyph(at: glyph)
        guard at < storage.length else { return nil }
        if let box = storage.attribute(.noteCheck, at: at, effectiveRange: nil) as? Int { return .check(box) }
        if links, let url = storage.attribute(.noteLink, at: at, effectiveRange: nil) as? URL { return .link(url) }
        return nil
    }

    // MARK: title

    /// A note's title: its first line with words in it, without the marks.
    static func title(_ text: String) -> String {
        for raw in text.split(separator: "\n", omittingEmptySubsequences: true) {
            let line = String(raw)
            let ns = line as NSString
            let full = NSRange(location: 0, length: ns.length)
            if line.trimmingCharacters(in: .whitespaces).hasPrefix("```") || rule.firstMatch(in: line, range: full) != nil {
                continue
            }
            var t = line
            if let m = lineMark.firstMatch(in: line, range: full) { t = ns.substring(from: NSMaxRange(m.range)) }
            t = image.stringByReplacingMatches(in: t, range: NSRange(location: 0, length: (t as NSString).length),
                                               withTemplate: "")
            t = link.stringByReplacingMatches(in: t, range: NSRange(location: 0, length: (t as NSString).length),
                                              withTemplate: "$1")
            for mark in ["**", "__", "~~", "`", "|"] { t = t.replacingOccurrences(of: mark, with: mark == "|" ? " " : "") }
            t = t.split(whereSeparator: \.isWhitespace).joined(separator: " ")
            if t.allSatisfy({ "-:*_ ".contains($0) }) { continue }
            return String(t.prefix(100))
        }
        return ""
    }

    /// An older note kept its title apart from its text: the editor shows
    /// it as the first line, so the page reads as one note.
    static func opening(title: String, notes: String) -> String {
        let t = title.trimmingCharacters(in: .whitespaces)
        if t.isEmpty || Self.title(notes) == t { return notes }
        return notes.isEmpty ? "# \(t)\n" : "# \(t)\n\n\(notes)"
    }

    // MARK: colours

    enum Ink {
        static var text: NoteColor { NoteColor(Palette.onSurface) }
        static var muted: NoteColor { NoteColor(Palette.onSurfaceVariant) }
        static var gold: NoteColor { NoteColor(Palette.primary) }
        static var codeBack: NoteColor { NoteColor(Palette.surfaceContainerHigh) }
        /// The Markdown marks: there, but quiet.
        static var faint: NoteColor { NoteColor(Palette.onSurfaceVariant).withAlphaComponent(0.45) }
    }
}

extension NoteFont {
    func with(bold: Bool, italic: Bool) -> NoteFont {
        #if os(iOS)
        var t = fontDescriptor.symbolicTraits
        if bold { t.insert(.traitBold) }
        if italic { t.insert(.traitItalic) }
        guard let d = fontDescriptor.withSymbolicTraits(t) else { return self }
        return UIFont(descriptor: d, size: pointSize)
        #else
        var t = fontDescriptor.symbolicTraits
        if bold { t.insert(.bold) }
        if italic { t.insert(.italic) }
        return NSFont(descriptor: fontDescriptor.withSymbolicTraits(t), size: pointSize) ?? self
        #endif
    }
}

// MARK: - pictures

/// A note's pictures, opened from their file entries as the note shows
/// them. In memory only.
final class NotePictures {
    private(set) var images: [String: NoteImage] = [:]
    private var asked: Set<String> = []
    /// Opens a picture's file entry; nil when it is not on this device.
    var load: (String) async -> NoteImage? = { _ in nil }
    /// Called once a picture has arrived, to lay the note out again.
    var arrived: () -> Void = {}
    /// The widest a picture is drawn.
    var maxWidth: CGFloat = 320

    func want(_ id: String) {
        guard images[id] == nil, !asked.contains(id) else { return }
        asked.insert(id)
        Task { @MainActor in
            if let image = await load(id) {
                images[id] = image
                arrived()
            }
        }
    }

    /// A picture's size on the page: the note's width at most, and never
    /// taller than 420 points.
    func shownSize(_ id: String) -> CGSize? {
        guard let image = images[id], image.size.width > 0, image.size.height > 0 else { return nil }
        var w = min(image.size.width, maxWidth)
        var h = w * image.size.height / image.size.width
        if h > 420 { h = 420; w = h * image.size.width / image.size.height }
        return CGSize(width: w.rounded(), height: h.rounded())
    }
}

/// Lays a note's hidden marks out as nothing, and draws what stands in
/// their place: a list's dot, a checklist's round box, a quote's bar, a
/// rule, and each picture in the space its line leaves under itself.
final class NoteLayoutManager: NSLayoutManager, NSLayoutManagerDelegate {
    var pictures: NotePictures?

    override init() {
        super.init()
        delegate = self
    }

    required init?(coder: NSCoder) {
        super.init(coder: coder)
        delegate = self
    }

    func layoutManager(_ lm: NSLayoutManager, shouldGenerateGlyphs glyphs: UnsafePointer<CGGlyph>,
                       properties props: UnsafePointer<NSLayoutManager.GlyphProperty>,
                       characterIndexes chars: UnsafePointer<Int>, font: NoteFont, forGlyphRange range: NSRange) -> Int {
        guard let storage = lm.textStorage else { return 0 }
        var out: [NSLayoutManager.GlyphProperty]?
        for i in 0..<range.length where chars[i] < storage.length
            && storage.attribute(.noteHidden, at: chars[i], effectiveRange: nil) != nil {
            if out == nil { out = Array(UnsafeBufferPointer(start: props, count: range.length)) }
            out![i] = .null
        }
        guard let out else { return 0 }
        lm.setGlyphs(glyphs, properties: out, characterIndexes: chars, font: font, forGlyphRange: range)
        return range.length
    }

    private var context: CGContext? {
        #if os(iOS)
        UIGraphicsGetCurrentContext()
        #else
        NSGraphicsContext.current?.cgContext
        #endif
    }

    override func drawBackground(forGlyphRange glyphs: NSRange, at origin: CGPoint) {
        super.drawBackground(forGlyphRange: glyphs, at: origin)
        guard let storage = textStorage else { return }
        let chars = characterRange(forGlyphRange: glyphs, actualGlyphRange: nil)
        let pad = textContainers.first?.lineFragmentPadding ?? 0
        let size = NoteMarkdown.bodySize
        storage.enumerateAttribute(.noteMark, in: chars) { v, r, _ in
            guard let raw = v as? String, let drawn = NoteMarkdown.Drawn(rawValue: raw), drawn != .heading,
                  r.length > 0, let ctx = context else { return }
            let (frag, glyph) = NoteMarkdown.markLine(r, layout: self, storage: storage)
            let style = storage.attribute(.paragraphStyle, at: r.location, effectiveRange: nil) as? NSParagraphStyle
            let indent = origin.x + pad + (style?.headIndent ?? 0)
            let font = NoteFont.systemFont(ofSize: size)
            // The middle of the first line's capitals.
            let baseline = origin.y + frag.minY
                + (glyph >= 0 ? location(forGlyphAt: glyph).y : frag.height - (style?.paragraphSpacing ?? 0) + font.descender - 2)
            let mid = baseline - font.capHeight / 2
            ctx.saveGState()
            defer { ctx.restoreGState() }
            switch drawn {
            case .bullet:
                let d = (size * 0.32).rounded()
                ctx.setFillColor(NoteMarkdown.Ink.gold.cgColor)
                ctx.fillEllipse(in: CGRect(x: indent - NoteMarkdown.step(size) * 0.55 - d / 2, y: mid - d / 2, width: d, height: d))
            case .check, .checked:
                let d = NoteMarkdown.box(size)
                let rect = CGRect(x: indent - 8 - d, y: mid - d / 2, width: d, height: d)
                if drawn == .checked {
                    ctx.setFillColor(NoteMarkdown.Ink.gold.cgColor)
                    ctx.fillEllipse(in: rect)
                    ctx.setStrokeColor(NoteColor.white.cgColor)
                    ctx.setLineWidth(max(1.6, d * 0.11))
                    ctx.setLineCap(.round)
                    ctx.setLineJoin(.round)
                    ctx.move(to: CGPoint(x: rect.minX + d * 0.28, y: rect.minY + d * 0.52))
                    ctx.addLine(to: CGPoint(x: rect.minX + d * 0.44, y: rect.minY + d * 0.68))
                    ctx.addLine(to: CGPoint(x: rect.minX + d * 0.73, y: rect.minY + d * 0.34))
                    ctx.strokePath()
                } else {
                    ctx.setStrokeColor(NoteMarkdown.Ink.muted.withAlphaComponent(0.7).cgColor)
                    ctx.setLineWidth(1.4)
                    ctx.strokeEllipse(in: rect.insetBy(dx: 0.7, dy: 0.7))
                }
            case .quote:
                let para = (storage.string as NSString).paragraphRange(for: NSRange(location: r.location, length: 0))
                var last = NSMaxRange(para) - 1
                if last > r.location, (storage.string as NSString).character(at: last) == 10 { last -= 1 }
                let end = lineFragmentUsedRect(forGlyphAt: glyphIndexForCharacter(at: max(last, r.location)), effectiveRange: nil)
                ctx.setFillColor(NoteMarkdown.Ink.gold.withAlphaComponent(0.55).cgColor)
                ctx.fill(CGRect(x: indent - 12, y: origin.y + frag.minY + 1, width: 3,
                                height: max(end.maxY - frag.minY - 2, 4)))
            case .rule:
                let width = textContainers.first.map { $0.size.width - pad * 2 } ?? frag.width
                ctx.setFillColor(NoteMarkdown.Ink.faint.cgColor)
                ctx.fill(CGRect(x: origin.x + pad, y: (origin.y + frag.midY).rounded() - 0.5, width: min(width, frag.width), height: 1))
            case .heading:
                break
            }
        }
        guard let pictures else { return }
        storage.enumerateAttribute(.notePicture, in: chars) { v, r, _ in
            guard let id = v as? String, let image = pictures.images[id], let size = pictures.shownSize(id),
                  r.length > 0 else { return }
            let last = glyphIndexForCharacter(at: NSMaxRange(r) - 1)
            let used = lineFragmentUsedRect(forGlyphAt: last, effectiveRange: nil)
            let pad = textContainers.first?.lineFragmentPadding ?? 0
            let frame = CGRect(x: origin.x + used.minX + pad, y: origin.y + used.maxY + 6, width: size.width, height: size.height)
            #if os(iOS)
            guard let ctx = UIGraphicsGetCurrentContext() else { return }
            ctx.saveGState()
            UIBezierPath(roundedRect: frame, cornerRadius: 10).addClip()
            image.draw(in: frame)
            ctx.restoreGState()
            #else
            NSGraphicsContext.saveGraphicsState()
            NSBezierPath(roundedRect: frame, xRadius: 10, yRadius: 10).addClip()
            image.draw(in: frame, from: .zero, operation: .sourceOver, fraction: 1, respectFlipped: true, hints: nil)
            NSGraphicsContext.restoreGraphicsState()
            #endif
        }
    }
}

// MARK: - editing

/// The formatting bar's and the keyboard's edits, on the text view.
@MainActor
final class NoteEditorController: ObservableObject {
    #if os(iOS)
    weak var view: UITextView?
    #else
    weak var view: NSTextView?
    #endif
    /// The keyboard is up (iPhone): Done shows.
    @Published var editing = false
    var changed: (String) -> Void = { _ in }
    var open: (URL) -> Void = { _ in }
    let pictures = NotePictures()

    /// Lays the note out again: a picture arrived.
    func restyle() {
        #if os(iOS)
        guard let s = view?.textStorage else { return }
        #else
        guard let s = view?.textStorage else { return }
        #endif
        s.beginEditing()
        NoteMarkdown.style(s, size: NoteMarkdown.bodySize, pictures: pictures)
        s.endEditing()
    }

    /// A picture's mark, on a line of its own at the cursor.
    func insertPicture(_ id: String) {
        let str = string
        let sel = selection
        let atStart = sel.location == 0 || str.substring(with: NSRange(location: sel.location - 1, length: 1)) == "\n"
        let t = (atStart ? "" : "\n") + "![](vulti:\(id))\n"
        replace(sel, with: t, select: NSRange(location: sel.location + (t as NSString).length, length: 0))
    }

    enum LineKind: Equatable { case heading, bullet, number, check, quote }

    private var string: NSString {
        #if os(iOS)
        (view?.textStorage.string ?? "") as NSString
        #else
        (view?.textStorage?.string ?? "") as NSString
        #endif
    }

    private var selection: NSRange {
        get { view?.selectedRangeValue ?? NSRange(location: 0, length: 0) }
        set {
            #if os(iOS)
            view?.selectedRange = newValue
            #else
            view?.setSelectedRange(newValue)
            #endif
        }
    }

    /// True while `replace` makes its edit: the text view's own rules
    /// for Return and Backspace stand aside.
    private(set) var applying = false

    /// One edit, undoable, then `select` selected.
    func replace(_ r: NSRange, with s: String, select: NSRange? = nil) {
        guard let tv = view else { return }
        applying = true
        defer { applying = false }
        #if os(iOS)
        guard let a = tv.position(from: tv.beginningOfDocument, offset: r.location),
              let b = tv.position(from: a, offset: r.length),
              let range = tv.textRange(from: a, to: b) else { return }
        tv.replace(range, withText: s)
        changed(tv.text)
        #else
        guard tv.shouldChangeText(in: r, replacementString: s) else { return }
        tv.textStorage?.replaceCharacters(in: r, with: s)
        tv.didChangeText()
        #endif
        if let select { selection = select }
    }

    /// Bold, italic, struck or code: around the selection, or off again if
    /// it already has it; with nothing selected, the two marks with the
    /// cursor between them.
    func wrap(_ mark: String) {
        let str = string
        let sel = selection
        let n = (mark as NSString).length
        if sel.length == 0 {
            replace(sel, with: mark + mark, select: NSRange(location: sel.location + n, length: 0))
            return
        }
        let before = NSRange(location: sel.location - n, length: n)
        let after = NSRange(location: NSMaxRange(sel), length: n)
        if before.location >= 0, NSMaxRange(after) <= str.length,
           str.substring(with: before) == mark, str.substring(with: after) == mark {
            let inner = str.substring(with: sel)
            replace(NSRange(location: before.location, length: sel.length + 2 * n), with: inner,
                    select: NSRange(location: before.location, length: sel.length))
            return
        }
        let inner = str.substring(with: sel)
        if inner.hasPrefix(mark), inner.hasSuffix(mark), sel.length >= 2 * n {
            let bare = (inner as NSString).substring(with: NSRange(location: n, length: sel.length - 2 * n))
            replace(sel, with: bare, select: NSRange(location: sel.location, length: (bare as NSString).length))
            return
        }
        replace(sel, with: mark + inner + mark, select: NSRange(location: sel.location + n, length: sel.length))
    }

    /// A list, checklist, quote or heading on every selected line, or off
    /// again where they all have it. Heading steps # → ## → ### → none.
    func line(_ kind: LineKind) {
        let str = string
        let sel = selection
        let block = str.lineRange(for: sel)
        var lines = str.substring(with: block).components(separatedBy: "\n")
        let trailing = lines.last == "" && lines.count > 1
        if trailing { lines.removeLast() }
        let parsed = lines.map(Self.parse)
        let all = parsed.allSatisfy { $0.kind == kind }
        var level = 1
        if kind == .heading, let first = parsed.first, first.kind == .heading { level = first.level + 1 }
        var out: [String] = []
        var number = 1
        for p in parsed {
            if p.body.isEmpty && lines.count > 1 && p.kind == nil { out.append(p.indent); continue }
            let mark: String
            switch kind {
            case .heading: mark = level > 3 ? "" : String(repeating: "#", count: level) + " "
            case .bullet: mark = all ? "" : "- "
            case .check: mark = all ? "" : "- [ ] "
            case .quote: mark = all ? "" : "> "
            case .number:
                mark = all ? "" : "\(number). "
                number += 1
            }
            out.append(p.indent + mark + p.body)
        }
        let joined = out.joined(separator: "\n") + (trailing ? "\n" : "")
        let firstDelta = ((out.first ?? "") as NSString).length - ((lines.first ?? "") as NSString).length
        let total = (joined as NSString).length - block.length
        let start = max(block.location, sel.location + firstDelta)
        replace(block, with: joined,
                select: NSRange(location: start, length: max(0, sel.length + total - firstDelta)))
    }

    private struct Parsed { var indent: String; var kind: LineKind?; var level: Int; var body: String }

    private static func parse(_ line: String) -> Parsed {
        let ns = line as NSString
        guard let m = NoteMarkdown.lineMark.firstMatch(in: line, range: NSRange(location: 0, length: ns.length)) else {
            let indent = String(line.prefix { $0 == " " || $0 == "\t" })
            return Parsed(indent: indent, kind: nil, level: 0, body: String(line.dropFirst(indent.count)))
        }
        let indent = ns.substring(with: m.range(at: 1))
        let body = ns.substring(from: NSMaxRange(m.range))
        if m.range(at: 2).location != NSNotFound { return Parsed(indent: indent, kind: .heading, level: m.range(at: 2).length, body: body) }
        if m.range(at: 3).location != NSNotFound { return Parsed(indent: indent, kind: .check, level: 0, body: body) }
        if m.range(at: 5).location != NSNotFound { return Parsed(indent: indent, kind: .bullet, level: 0, body: body) }
        if m.range(at: 6).location != NSNotFound { return Parsed(indent: indent, kind: .number, level: 0, body: body) }
        return Parsed(indent: indent, kind: .quote, level: 0, body: body)
    }

    /// Return in a list carries the list on (the next number, an empty
    /// box); Return on an empty item ends the list. False: an ordinary
    /// Return.
    func newline(at r: NSRange) -> Bool {
        guard let (range, text, select) = listReturn(at: r) else { return false }
        replace(range, with: text, select: select)
        return true
    }

    /// What Return at `r` does in a list: the edit, and where the cursor
    /// goes. Nil outside a list. Changes nothing.
    func listReturn(at r: NSRange) -> (NSRange, String, NSRange)? {
        guard r.length == 0 else { return nil }
        let str = string
        let lineRange = str.lineRange(for: NSRange(location: r.location, length: 0))
        var contentsEnd = 0
        str.getLineStart(nil, end: nil, contentsEnd: &contentsEnd, for: lineRange)
        let content = NSRange(location: lineRange.location, length: contentsEnd - lineRange.location)
        let text = str.substring(with: content)
        let ns = text as NSString
        guard let m = NoteMarkdown.lineMark.firstMatch(in: text, range: NSRange(location: 0, length: ns.length)),
              m.range(at: 2).location == NSNotFound, r.location - lineRange.location >= m.range.length else { return nil }
        if ns.substring(from: m.range.length).trimmingCharacters(in: .whitespaces).isEmpty {
            // An empty item: the list ends here.
            return (content, "", NSRange(location: lineRange.location, length: 0))
        }
        let indent = ns.substring(with: m.range(at: 1))
        var next = ns.substring(with: m.range)
        if m.range(at: 3).location != NSNotFound {
            next = indent + ns.substring(with: m.range(at: 3)) + " [ ] "
        } else if m.range(at: 6).location != NSNotFound {
            next = indent + String((Int(ns.substring(with: m.range(at: 6))) ?? 0) + 1) + ns.substring(with: m.range(at: 7)) + " "
        }
        let insert = "\n" + next
        return (r, insert, NSRange(location: r.location + (insert as NSString).length, length: 0))
    }

    /// What Backspace at the cursor does on a note: at the start of an
    /// item (or heading, or quote) the mark goes and the line is plain
    /// text; just after a hidden mark, the letter before it goes. Nil:
    /// an ordinary Backspace.
    func backspace(_ r: NSRange) -> (NSRange, String, NSRange)? {
        let sel = selection
        guard r.length == 1, sel.length == 0, NSMaxRange(r) == sel.location else { return nil }
        let str = string
        let at = sel.location
        let lineRange = str.lineRange(for: NSRange(location: r.location, length: 0))
        var contentsEnd = 0
        str.getLineStart(nil, end: nil, contentsEnd: &contentsEnd, for: lineRange)
        let line = NSRange(location: lineRange.location, length: contentsEnd - lineRange.location)
        if let m = NoteMarkdown.lineMark.firstMatch(in: str as String, range: line), at == NSMaxRange(m.range) {
            return (m.range, "", NSRange(location: m.range.location, length: 0))
        }
        guard let s = storage, s.attribute(.noteHidden, at: r.location, effectiveRange: nil) != nil else { return nil }
        var q = r.location - 1
        while q >= line.location, s.attribute(.noteHidden, at: q, effectiveRange: nil) != nil { q -= 1 }
        guard q >= line.location else { return nil }
        return (NSRange(location: q, length: 1), "", NSRange(location: q, length: 0))
    }

    private var storage: NSTextStorage? {
        #if os(iOS)
        view?.textStorage
        #else
        view?.textStorage
        #endif
    }

    /// Where the cursor goes when it would land on `new`: not inside a hidden mark.
    func caret(_ new: NSRange, from old: NSRange) -> NSRange {
        guard new.length == 0, let s = storage else { return new }
        return NSRange(location: NoteMarkdown.caret(new.location, from: old.location, in: s), length: 0)
    }

    /// A tap on a checklist's box ticks it, or clears it.
    func toggleCheck(_ box: Int) {
        let str = string
        let at = NSRange(location: box + 1, length: 1)
        guard NSMaxRange(at) <= str.length else { return }
        let ticked = str.substring(with: at) != " "
        let keep = selection
        replace(at, with: ticked ? " " : "x", select: keep)
    }

    /// Link: the selection becomes the link's text, the cursor goes where
    /// its address is typed.
    func link() {
        let sel = selection
        let chosen = string.substring(with: sel)
        if let url = NoteMarkdown.openable(chosen) {
            replace(sel, with: "[](\(url.absoluteString))", select: NSRange(location: sel.location + 1, length: 0))
            return
        }
        let text = chosen.isEmpty ? "link" : chosen
        let n = (text as NSString).length
        replace(sel, with: "[\(text)](https://)", select: NSRange(location: sel.location + n + 3, length: 8))
    }

    /// A table of two columns, on lines of its own.
    func table() {
        let str = string
        let sel = selection
        let atStart = sel.location == 0 || str.substring(with: NSRange(location: sel.location - 1, length: 1)) == "\n"
        let lead = atStart ? "" : "\n"
        let t = lead + "| Column | Column |\n| --- | --- |\n|  |  |\n"
        replace(sel, with: t, select: NSRange(location: sel.location + (lead as NSString).length + 2, length: 6))
    }

    /// Code: `inline` on one line, a fenced block over several.
    func code() {
        let sel = selection
        let chosen = string.substring(with: sel)
        if chosen.contains("\n") {
            replace(sel, with: "```\n\(chosen)\n```", select: NSRange(location: sel.location + 4, length: sel.length))
        } else {
            wrap("`")
        }
    }

    func endEditing() {
        #if os(iOS)
        view?.resignFirstResponder()
        #endif
    }
}

// MARK: - the text view

#if os(iOS)
final class NoteUITextView: UITextView {
    weak var controller: NoteEditorController?

    /// Pictures are as wide as the page at most: laid out again when it changes.
    override func layoutSubviews() {
        super.layoutSubviews()
        let w = bounds.width - textContainerInset.left - textContainerInset.right - 10
        MainActor.assumeIsolated {
            guard let c = controller, w > 50, abs(c.pictures.maxWidth - w) > 1 else { return }
            c.pictures.maxWidth = w
            c.restyle()
        }
    }
}

struct NoteTextView: UIViewRepresentable {
    let initial: String
    let controller: NoteEditorController

    func makeCoordinator() -> Coordinator { Coordinator(controller) }

    func makeUIView(context: Context) -> UITextView {
        let c = context.coordinator
        // TextKit 1, for the hit test on a checklist's box and the pictures.
        let storage = NSTextStorage()
        let layout = NoteLayoutManager()
        layout.pictures = controller.pictures
        storage.addLayoutManager(layout)
        let container = NSTextContainer(size: CGSize(width: 0, height: CGFloat.greatestFiniteMagnitude))
        container.widthTracksTextView = true
        layout.addTextContainer(container)
        let tv = NoteUITextView(frame: .zero, textContainer: container)
        tv.controller = controller
        tv.textStorage.delegate = c
        tv.delegate = c
        tv.backgroundColor = .clear
        tv.font = .systemFont(ofSize: c.size)
        tv.textContainerInset = UIEdgeInsets(top: 12, left: 16, bottom: 48, right: 16)
        tv.alwaysBounceVertical = true
        tv.keyboardDismissMode = .interactive
        // Markdown's -- and quotes stay as typed.
        tv.smartDashesType = .no
        tv.smartQuotesType = .no
        tv.allowsEditingTextAttributes = false
        tv.text = initial
        let tap = UITapGestureRecognizer(target: c, action: #selector(Coordinator.tapped(_:)))
        tap.delegate = c
        tv.addGestureRecognizer(tap)
        c.view = tv
        controller.view = tv
        return tv
    }

    func updateUIView(_ tv: UITextView, context: Context) {}

    final class Coordinator: NSObject, UITextViewDelegate, NSTextStorageDelegate, UIGestureRecognizerDelegate {
        let controller: NoteEditorController
        let size = NoteMarkdown.bodySize
        weak var view: UITextView?
        init(_ c: NoteEditorController) { controller = c }

        func textStorage(_ s: NSTextStorage, didProcessEditing mask: NSTextStorage.EditActions, range: NSRange,
                         changeInLength: Int) {
            if mask.contains(.editedCharacters) {
                MainActor.assumeIsolated { NoteMarkdown.style(s, size: size, pictures: controller.pictures) }
            }
        }

        func textViewDidChange(_ tv: UITextView) { MainActor.assumeIsolated { controller.changed(tv.text) } }
        func textViewDidBeginEditing(_ tv: UITextView) { MainActor.assumeIsolated { controller.editing = true } }
        func textViewDidEndEditing(_ tv: UITextView) { MainActor.assumeIsolated { controller.editing = false } }

        func textView(_ tv: UITextView, shouldChangeTextIn r: NSRange, replacementText text: String) -> Bool {
            guard tv.markedTextRange == nil, !MainActor.assumeIsolated({ controller.applying }) else { return true }
            if text.isEmpty {
                return MainActor.assumeIsolated {
                    guard let edit = controller.backspace(r) else { return true }
                    controller.replace(edit.0, with: edit.1, select: edit.2)
                    return false
                }
            }
            guard text == "\n" else { return true }
            return MainActor.assumeIsolated { !controller.newline(at: r) }
        }

        private var lastSelection = NSRange(location: 0, length: 0)
        private var snapping = false

        /// The cursor never stands inside a hidden mark.
        func textViewDidChangeSelection(_ tv: UITextView) {
            guard !snapping, tv.markedTextRange == nil else { return }
            let now = tv.selectedRange
            let want = MainActor.assumeIsolated { controller.caret(now, from: lastSelection) }
            if want != now {
                snapping = true
                tv.selectedRange = want
                snapping = false
            }
            lastSelection = want
        }

        private func hit(_ g: UIGestureRecognizer) -> NoteHit? {
            guard let tv = view else { return nil }
            var p = g.location(in: tv)
            p.x -= tv.textContainerInset.left
            p.y -= tv.textContainerInset.top
            // Links open on a tap while reading; while typing, a tap puts the cursor there.
            return NoteMarkdown.hit(p, layout: tv.layoutManager, container: tv.textContainer, storage: tv.textStorage,
                                    links: !tv.isFirstResponder)
        }

        func gestureRecognizerShouldBegin(_ g: UIGestureRecognizer) -> Bool { hit(g) != nil }

        // The text view's own single tap waits for this one to fail, so a
        // tap on a box ticks it without moving the cursor there.
        func gestureRecognizer(_ g: UIGestureRecognizer, shouldBeRequiredToFailBy other: UIGestureRecognizer) -> Bool {
            (other as? UITapGestureRecognizer)?.numberOfTapsRequired == 1 && other.view === view
        }

        @objc func tapped(_ g: UITapGestureRecognizer) {
            guard let h = hit(g) else { return }
            MainActor.assumeIsolated {
                switch h {
                case .check(let box): controller.toggleCheck(box)
                case .link(let url): controller.open(url)
                }
            }
        }
    }
}
#else
final class NoteNSTextView: NSTextView {
    weak var controller: NoteEditorController?

    override func mouseDown(with e: NSEvent) {
        if e.clickCount == 1, let layoutManager, let textContainer, let textStorage {
            var p = convert(e.locationInWindow, from: nil)
            p.x -= textContainerOrigin.x
            p.y -= textContainerOrigin.y
            if let h = NoteMarkdown.hit(p, layout: layoutManager, container: textContainer, storage: textStorage, links: true) {
                MainActor.assumeIsolated {
                    switch h {
                    case .check(let box): controller?.toggleCheck(box)
                    case .link(let url): controller?.open(url)
                    }
                }
                return
            }
        }
        super.mouseDown(with: e)
    }

    override func setFrameSize(_ size: NSSize) {
        super.setFrameSize(size)
        let w = min(size.width - textContainerInset.width * 2 - 10, 640)
        MainActor.assumeIsolated {
            guard let c = controller, w > 50, abs(c.pictures.maxWidth - w) > 1 else { return }
            c.pictures.maxWidth = w
            c.restyle()
        }
    }

    /// A note is Markdown: pasted text comes in plain.
    override func paste(_ sender: Any?) { pasteAsPlainText(sender) }
}

struct NoteTextView: NSViewRepresentable {
    let initial: String
    let controller: NoteEditorController

    func makeCoordinator() -> Coordinator { Coordinator(controller) }

    func makeNSView(context: Context) -> NSScrollView {
        let c = context.coordinator
        // TextKit 1, for the hit test on a checklist's box.
        let storage = NSTextStorage()
        let layout = NoteLayoutManager()
        layout.pictures = controller.pictures
        storage.addLayoutManager(layout)
        let container = NSTextContainer(containerSize: NSSize(width: 0, height: CGFloat.greatestFiniteMagnitude))
        container.widthTracksTextView = true
        layout.addTextContainer(container)
        let tv = NoteNSTextView(frame: .zero, textContainer: container)
        tv.controller = controller
        tv.isVerticallyResizable = true
        tv.isHorizontallyResizable = false
        tv.autoresizingMask = [.width]
        tv.minSize = .zero
        tv.maxSize = NSSize(width: CGFloat.greatestFiniteMagnitude, height: CGFloat.greatestFiniteMagnitude)
        tv.drawsBackground = false
        tv.textContainerInset = NSSize(width: 28, height: 20)
        tv.isRichText = true
        tv.importsGraphics = false
        tv.allowsUndo = true
        tv.isAutomaticDashSubstitutionEnabled = false
        tv.isAutomaticQuoteSubstitutionEnabled = false
        tv.font = .systemFont(ofSize: c.size)
        tv.insertionPointColor = NoteMarkdown.Ink.gold
        storage.delegate = c
        tv.delegate = c
        storage.setAttributedString(NSAttributedString(string: initial))
        let scroll = NSScrollView()
        scroll.hasVerticalScroller = true
        scroll.drawsBackground = false
        scroll.documentView = tv
        controller.view = tv
        DispatchQueue.main.async { tv.window?.makeFirstResponder(tv) }
        return scroll
    }

    func updateNSView(_ v: NSScrollView, context: Context) {}

    final class Coordinator: NSObject, NSTextViewDelegate, NSTextStorageDelegate {
        let controller: NoteEditorController
        let size = NoteMarkdown.bodySize
        init(_ c: NoteEditorController) { controller = c }

        func textStorage(_ s: NSTextStorage, didProcessEditing mask: NSTextStorageEditActions, range: NSRange,
                         changeInLength: Int) {
            if mask.contains(.editedCharacters) {
                MainActor.assumeIsolated { NoteMarkdown.style(s, size: size, pictures: controller.pictures) }
            }
        }

        func textDidChange(_ n: Notification) {
            guard let tv = n.object as? NSTextView else { return }
            MainActor.assumeIsolated { controller.changed(tv.string) }
        }

        /// The cursor never stands inside a hidden mark.
        func textView(_ tv: NSTextView, willChangeSelectionFromCharacterRange old: NSRange,
                      toCharacterRange new: NSRange) -> NSRange {
            guard !tv.hasMarkedText() else { return new }
            return MainActor.assumeIsolated { controller.caret(new, from: old) }
        }

        func textView(_ tv: NSTextView, shouldChangeTextIn r: NSRange, replacementString s: String?) -> Bool {
            guard !tv.hasMarkedText(), !MainActor.assumeIsolated({ controller.applying }) else { return true }
            let edit: (NSRange, String, NSRange)? = MainActor.assumeIsolated {
                s == "\n" ? controller.listReturn(at: r) : s == "" ? controller.backspace(r) : nil
            }
            guard let edit else { return true }
            // Done after this keystroke, not inside it.
            DispatchQueue.main.async { [controller] in
                MainActor.assumeIsolated { controller.replace(edit.0, with: edit.1, select: edit.2) }
            }
            return false
        }
    }
}
#endif

// MARK: - the page

/// A note, full screen: just the text, saved as you go.
struct NotePage: View {
    /// The route that opens a new, empty note.
    static let newRoute = "note:new"

    @ObservedObject var model: AppModel
    @Binding var path: [String]
    @StateObject private var editor = NoteEditorController()
    private let initial: String
    /// Where a new note goes: the folder open on the Files side.
    private let folder: String
    @State private var noteId: String?
    @State private var text: String
    @State private var savedText: String
    @State private var saveTask: Task<Void, Never>?
    @State private var creating = false
    @State private var confirmDelete = false
    @State private var gone = false
    @State private var choosingPicture = false
    @State private var pickedPicture: PhotosPickerItem?
    /// Pictures added on this page: any no longer in the note when it is
    /// left are deleted again.
    @State private var addedPictures: Set<String> = []
    @Environment(\.openURL) private var openURL

    init(model: AppModel, entry: Entry?, path: Binding<[String]>) {
        self.model = model
        _path = path
        let start = entry.map { NoteMarkdown.opening(title: $0.item?.title ?? "", notes: $0.notes) } ?? ""
        initial = start
        folder = model.fileFolder
        _noteId = State(initialValue: entry?.id)
        _text = State(initialValue: start)
        _savedText = State(initialValue: entry?.notes ?? "")
    }

    private var entry: Entry? { noteId.flatMap { id in model.contents.entries.first { $0.id == id } } }

    var body: some View {
        NoteTextView(initial: initial, controller: editor)
            .background(Palette.surface.ignoresSafeArea())
            .onAppear {
                editor.changed = { t in
                    text = t
                    schedule()
                }
                editor.open = { openURL($0) }
                editor.pictures.load = { id in await picture(id) }
                editor.pictures.arrived = { [weak editor] in editor?.restyle() }
            }
            .onDisappear(perform: leave)
            #if os(iOS)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItemGroup(placement: .keyboard) { NoteFormatBar(editor: editor) { choosingPicture = true } }
                ToolbarItemGroup(placement: .primaryAction) {
                    if editor.editing {
                        Button(tr("Done")) { editor.endEditing(); commit() }.fontWeight(.semibold)
                    }
                    menu
                }
            }
            #else
            .safeAreaInset(edge: .top, spacing: 0) {
                NoteFormatBar(editor: editor) { choosingPicture = true }
                    .padding(.horizontal, 16).padding(.vertical, 6)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .background(.bar)
            }
            .navigationTitle(NoteMarkdown.title(text).isEmpty ? tr("Note") : NoteMarkdown.title(text))
            .toolbar { ToolbarItem(placement: .primaryAction) { menu } }
            #endif
            .photosPicker(isPresented: $choosingPicture, selection: $pickedPicture, matching: .images,
                          preferredItemEncoding: .current)
            .onChange(of: pickedPicture) { _, item in
                guard let item else { return }
                pickedPicture = nil
                Task { await addPicture(item) }
            }
            .confirmationDialog(tr("Delete this note?"), isPresented: $confirmDelete, titleVisibility: .visible) {
                Button(tr("Delete"), role: .destructive) {
                    gone = true
                    saveTask?.cancel()
                    if let e = entry {
                        deletePictures(Set(Self.pictureIds(text)).union(addedPictures))
                        model.delete(e)
                    }
                    if !path.isEmpty { path.removeLast() }
                }
            } message: {
                Text(tr("Deletes it from all your devices"))
            }
    }

    @ViewBuilder private var menu: some View {
        Menu {
            if let e = entry {
                MoveToMenu(model: model, entry: e)
                Toggle(tr("Show in decoy"), isOn: Binding(get: { model.decoyIds.contains(e.id) },
                                                      set: { model.setDecoy(e, $0) }))
                // The people it is shared with get it (SPEC.md 6.11); on and
                // disabled while Notes is switched on in Settings, Sharing.
                Toggle(tr("Shared"), isOn: Binding(get: { model.isMarkedShared(e) },
                                               set: { model.setShared(e, $0) }))
                    .disabled(model.kindShared(e))
                Divider()
                Button(tr("Delete"), systemImage: "trash", role: .destructive) { confirmDelete = true }
            }
        } label: { Image(systemName: "ellipsis.circle") }
            .vultiMenu()
            .disabled(entry == nil)
            .accessibilityLabel(tr("More"))
    }

    /// Saved a moment after typing stops, so a note is not saved at every key.
    private func schedule() {
        saveTask?.cancel()
        saveTask = Task {
            try? await Task.sleep(for: .seconds(1.5))
            if !Task.isCancelled { commit() }
        }
    }

    private func commit() {
        guard !gone else { return }
        let t = text
        guard t != savedText else { return }
        let title = NoteMarkdown.title(t)
        if let e = entry {
            savedText = t
            model.save(Items.edited(e, title: title, fields: e.item?.fields ?? [:], notes: t))
        } else if noteId == nil, !creating, !t.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            creating = true
            Task {
                if let id = await model.addItem(kind: "note", title: title, fields: [:], notes: t, folder: folder) {
                    noteId = id
                    savedText = t
                }
                creating = false
                // Typed on while it was being added.
                if text != savedText { schedule() }
            }
        }
    }

    /// Leaving saves what is left unsaved; a note left empty is deleted,
    /// as in Notes.
    private func leave() {
        saveTask?.cancel()
        guard !gone else { return }
        if text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            if let e = entry { gone = true; model.delete(e) }
            deletePictures(addedPictures)
            return
        }
        commit()
        deletePictures(addedPictures.subtracting(Self.pictureIds(text)))
    }
}

extension NotePage {
    /// Where a note's pictures are kept among the files.
    static let pictureFolder = "Note pictures"

    static func pictureIds(_ text: String) -> [String] {
        let ns = text as NSString
        var ids: [String] = []
        ns.enumerateLines { line, _ in
            let l = line as NSString
            if let m = NoteMarkdown.picture.firstMatch(in: line, range: NSRange(location: 0, length: l.length)) {
                ids.append(l.substring(with: m.range(at: 1)))
            }
        }
        return ids
    }

    /// A picture's file entry, opened in memory.
    @MainActor fileprivate func picture(_ id: String) async -> NoteImage? {
        guard let e = model.contents.entries.first(where: { $0.id == id && !$0.deleted }),
              let data = await model.imageData(e) else { return nil }
        return NoteImage(data: data)
    }

    /// A picked photo: cleaned of everything but its pixels (Photos.clean),
    /// sealed as a file in Note pictures, and its mark put at the cursor.
    @MainActor fileprivate func addPicture(_ item: PhotosPickerItem) async {
        guard let device = model.device else { return }
        guard let raw = try? await item.loadTransferable(type: Data.self),
              let clean = try? await Task.detached(operation: { try Photos.clean(raw, maxPixels: 2048) }).value else {
            model.error = tr("The picture could not be read")
            return
        }
        do {
            let e = try await device.addFile(clean, name: Photos.name(at: Date()), mime: Photos.mime, label: "",
                                             notes: "", folder: Self.pictureFolder)
            addedPictures.insert(e.id)
            editor.insertPicture(e.id)
        } catch {
            model.error = FailureText.describe(error)
        }
    }

    /// Deletes these pictures' files, unless another note shows them too.
    @MainActor fileprivate func deletePictures(_ ids: Set<String>) {
        guard !ids.isEmpty else { return }
        let others = model.contents.entries.filter { $0.item?.kind == "note" && $0.id != noteId && !$0.deleted }
        let used = Set(others.flatMap { Self.pictureIds($0.notes) })
        for id in ids.subtracting(used) {
            if let e = model.contents.entries.first(where: { $0.id == id && $0.file != nil && !$0.deleted }) { model.delete(e) }
        }
    }
}

/// The formatting buttons: over the keyboard on iPhone, along the top on the Mac.
struct NoteFormatBar: View {
    @ObservedObject var editor: NoteEditorController
    /// Nil: no Picture (the item form's note, whose locked save carries no files).
    var picture: (() -> Void)? = nil

    var body: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 2) {
                tool(tr("Heading"), "textformat.size") { editor.line(.heading) }
                tool(tr("Bold"), "bold", key: "b") { editor.wrap("**") }
                tool(tr("Italic"), "italic", key: "i") { editor.wrap("*") }
                tool(tr("Strikethrough"), "strikethrough", key: "x", shift: true) { editor.wrap("~~") }
                tool(tr("Checklist"), "checklist", key: "l", shift: true) { editor.line(.check) }
                tool(tr("Bulleted list"), "list.bullet", key: "7", shift: true) { editor.line(.bullet) }
                tool(tr("Numbered list"), "list.number", key: "8", shift: true) { editor.line(.number) }
                tool(tr("Quote"), "text.quote", key: "'") { editor.line(.quote) }
                tool(tr("Code"), "chevron.left.forwardslash.chevron.right") { editor.code() }
                tool(tr("Link"), "link", key: "k") { editor.link() }
                tool(tr("Table"), "tablecells") { editor.table() }
                if let picture { tool(tr("Picture"), "photo") { picture() } }
            }
        }
    }

    private func tool(_ name: String, _ symbol: String, key: Character? = nil, shift: Bool = false,
                      _ action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Image(systemName: symbol)
                .font(.body.weight(.medium))
                .foregroundStyle(Palette.primary)
                .frame(width: 40, height: 34)
                .contentShape(Rectangle())
        }
        .buttonStyle(PressStyle())
        .help(name)
        .accessibilityLabel(name)
        .modifier(Shortcut(key: key, shift: shift))
    }

    private struct Shortcut: ViewModifier {
        let key: Character?
        let shift: Bool
        func body(content: Content) -> some View {
            if let key {
                content.keyboardShortcut(KeyEquivalent(key), modifiers: shift ? [.command, .shift] : .command)
            } else {
                content
            }
        }
    }
}

#if os(iOS)
private extension UITextView {
    var selectedRangeValue: NSRange { selectedRange }
}
#else
private extension NSTextView {
    var selectedRangeValue: NSRange { selectedRange() }
}
#endif
