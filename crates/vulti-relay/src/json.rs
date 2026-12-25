//! One member of a JSON object, found byte by byte: nothing of the text is
//! kept or decoded but the member's name, so a line may be of any length and
//! come in any pieces. The rules are RFC 8259 and those of the Mac's
//! `apple/Shared/Core/RawJSON.swift` and `PassingId`: the member is one of the
//! object itself, the last one counts when it is there twice, and a text that
//! is not one whole JSON object, or nests more than 512 deep, has none.

use std::ops::Range;

use zeroize::Zeroizing;

/// The longest id that is kept of a line too long to keep, as on the Mac.
const LONGEST_ID: usize = 1 << 16;
const DEEPEST: usize = 512;

#[derive(Clone, Copy)]
enum Escape {
    None,
    Begun,
    Hex(u8),
}

#[derive(Clone, Copy)]
enum Number {
    Minus,
    Zero,
    Whole,
    Point,
    Fraction,
    E,
    Sign,
    Exponent,
}

impl Number {
    /// The number with `c` after it; `None` when `c` is no part of it.
    fn then(self, c: u8) -> Option<Number> {
        use Number::*;
        Some(match (self, c) {
            (Minus, b'0') => Zero,
            (Minus | Whole, b'0'..=b'9') => Whole,
            (Zero | Whole, b'.') => Point,
            (Point | Fraction, b'0'..=b'9') => Fraction,
            (Zero | Whole | Fraction, b'e' | b'E') => E,
            (E, b'+' | b'-') => Sign,
            (E | Sign | Exponent, b'0'..=b'9') => Exponent,
            _ => return None,
        })
    }

    fn may_end(self) -> bool {
        use Number::*;
        matches!(self, Zero | Whole | Fraction | Exponent)
    }
}

/// What comes next in the text. `first`: a closing bracket may come instead.
#[derive(Clone, Copy)]
enum Next {
    Object,
    Name { first: bool },
    Colon,
    Value { first: bool },
    AfterValue,
    Text { name: bool, escape: Escape },
    Number(Number),
    Word(&'static [u8]),
    End,
    Broken,
}

struct Scan {
    key: &'static str,
    next: Next,
    /// What is open, the object itself first: true for an object, false for an array.
    open: Vec<bool>,
    /// How many bytes were read.
    at: usize,
    /// A member's name with its quotes, as far as it can be `key`.
    name: Zeroizing<Vec<u8>>,
    wanted: bool,
    /// Where the value of `key` at hand began.
    from: Option<usize>,
    found: Option<Range<usize>>,
}

impl Scan {
    fn new(key: &'static str) -> Scan {
        Scan {
            key,
            next: Next::Object,
            open: Vec::with_capacity(DEEPEST + 1),
            at: 0,
            name: Zeroizing::new(Vec::with_capacity(longest(key) + 1)),
            wanted: false,
            from: None,
            found: None,
        }
    }

    /// Where the member's value is, once the whole text was read.
    fn end(&self) -> Option<Range<usize>> {
        matches!(self.next, Next::End)
            .then(|| self.found.clone())
            .flatten()
    }

    /// Whether the byte read last is one of the value.
    fn in_value(&self) -> bool {
        self.from.is_some() || self.found.as_ref().is_some_and(|f| f.end == self.at)
    }

    fn read(&mut self, c: u8) {
        self.next = self.after(c);
        self.at += 1;
    }

    fn after(&mut self, c: u8) -> Next {
        match self.next {
            Next::Text { name, escape } => {
                if name && self.open.len() == 1 && self.name.len() <= longest(self.key) {
                    self.name.push(c);
                }
                let escape = match (escape, c) {
                    (Escape::None, b'"') if name => {
                        self.wanted = self.open.len() == 1 && is_text(&self.name, self.key);
                        return Next::Colon;
                    }
                    (Escape::None, b'"') => return self.value_ended(self.at + 1),
                    (Escape::None, b'\\') => Escape::Begun,
                    (Escape::None, 0x20..) => Escape::None,
                    (Escape::Begun, b'u') => Escape::Hex(4),
                    (Escape::Begun, b'"' | b'\\' | b'/' | b'b' | b'f' | b'n' | b'r' | b't') => {
                        Escape::None
                    }
                    (Escape::Hex(n), _) if c.is_ascii_hexdigit() => match n {
                        1 => Escape::None,
                        n => Escape::Hex(n - 1),
                    },
                    _ => return Next::Broken,
                };
                Next::Text { name, escape }
            }
            Next::Number(n) => match n.then(c) {
                Some(n) => Next::Number(n),
                // What ends a number is not part of it.
                None if n.may_end() => {
                    self.next = self.value_ended(self.at);
                    self.between(c)
                }
                None => Next::Broken,
            },
            Next::Word([first, rest @ ..]) if *first == c => match rest {
                [] => self.value_ended(self.at + 1),
                rest => Next::Word(rest),
            },
            Next::Word(_) => Next::Broken,
            _ => self.between(c),
        }
    }

    /// A byte outside texts, numbers and words.
    fn between(&mut self, c: u8) -> Next {
        if matches!(c, b' ' | b'\t' | b'\n' | b'\r') {
            return self.next;
        }
        match (self.next, c) {
            (Next::Object, b'{') => {
                self.open.push(true);
                Next::Name { first: true }
            }
            (Next::Name { .. }, b'"') => {
                self.name.clear();
                self.name.push(c);
                Next::Text {
                    name: true,
                    escape: Escape::None,
                }
            }
            (Next::Name { first: true }, b'}') | (Next::Value { first: true }, b']') => {
                self.close()
            }
            (Next::Colon, b':') => Next::Value { first: false },
            (Next::Value { .. }, c) => self.value(c),
            (Next::AfterValue, b',') if self.open.last() == Some(&true) => {
                Next::Name { first: false }
            }
            (Next::AfterValue, b',') => Next::Value { first: false },
            (Next::AfterValue, b'}') if self.open.last() == Some(&true) => self.close(),
            (Next::AfterValue, b']') if self.open.last() == Some(&false) => self.close(),
            _ => Next::Broken,
        }
    }

    fn value(&mut self, c: u8) -> Next {
        if self.open.len() > DEEPEST {
            return Next::Broken;
        }
        if self.open.len() == 1 && self.wanted {
            self.from = Some(self.at);
        }
        match c {
            b'{' => {
                self.open.push(true);
                Next::Name { first: true }
            }
            b'[' => {
                self.open.push(false);
                Next::Value { first: true }
            }
            b'"' => Next::Text {
                name: false,
                escape: Escape::None,
            },
            b't' => Next::Word(b"rue"),
            b'f' => Next::Word(b"alse"),
            b'n' => Next::Word(b"ull"),
            b'-' => Next::Number(Number::Minus),
            b'0' => Next::Number(Number::Zero),
            b'1'..=b'9' => Next::Number(Number::Whole),
            _ => Next::Broken,
        }
    }

    fn close(&mut self) -> Next {
        self.open.pop();
        if self.open.is_empty() {
            return Next::End;
        }
        self.value_ended(self.at + 1)
    }

    fn value_ended(&mut self, at: usize) -> Next {
        if self.open.len() == 1 {
            if let Some(from) = self.from.take() {
                self.found = Some(from..at);
            }
        }
        Next::AfterValue
    }
}

/// The value of the object's member `key`.
fn member<'a>(text: &'a [u8], key: &'static str) -> Option<&'a [u8]> {
    let mut scan = Scan::new(key);
    text.iter().for_each(|c| scan.read(*c));
    Some(&text[scan.end()?])
}

/// A request's id as it was sent: a long number would come out of a parser
/// rounded. `None` for a notification (no id).
pub fn request_id(line: &[u8]) -> Option<&str> {
    as_id(member(line, "id")?)
}

/// Whether the object's member `key` is the text `word`.
pub fn is_member(text: &[u8], key: &'static str, word: &str) -> bool {
    member(text, key).is_some_and(|value| is_text(value, word))
}

/// How long `word` can be as a JSON text: each character as \uXXXX, and the quotes.
const fn longest(word: &str) -> usize {
    word.len() * 6 + 2
}

/// Whether `raw`, a JSON value, is the text `word`, escapes read.
fn is_text(raw: &[u8], word: &str) -> bool {
    raw.len() <= longest(word)
        && serde_json::from_slice::<String>(raw).is_ok_and(|text| text == word)
}

/// An id is given back as it was sent, so it must be UTF-8. null is none.
fn as_id(raw: &[u8]) -> Option<&str> {
    std::str::from_utf8(raw).ok().filter(|id| *id != "null")
}

/// The id of a line too long to keep, found as the line goes by: wherever in
/// it the id is, and the same one however the line is cut into reads. `None`
/// for a line that has none, that is not JSON to its end, or whose id is over
/// 64 KiB.
pub struct PassingId {
    scan: Scan,
    /// Its room is there from the start: memory that grows leaves a copy behind.
    kept: Zeroizing<Vec<u8>>,
}

impl PassingId {
    pub fn new() -> PassingId {
        PassingId {
            scan: Scan::new("id"),
            kept: Zeroizing::new(Vec::with_capacity(LONGEST_ID + 1)),
        }
    }

    pub fn read(&mut self, piece: &[u8]) {
        for &c in piece {
            let new = self.scan.from.is_none();
            self.scan.read(c);
            if !self.scan.in_value() {
                continue;
            }
            // Another id: the last one counts.
            if new && self.scan.from.is_some() {
                self.kept.clear();
            }
            // One byte over tells that it was too long.
            if self.kept.len() <= LONGEST_ID {
                self.kept.push(c);
            }
        }
    }

    pub fn id(&self) -> Option<&str> {
        self.scan.end()?;
        Some(&self.kept[..])
            .filter(|id| id.len() <= LONGEST_ID)
            .and_then(as_id)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn passing(line: &[u8], piece: usize) -> Option<String> {
        let mut p = PassingId::new();
        line.chunks(piece).for_each(|c| p.read(c));
        p.id().map(str::to_owned)
    }

    #[test]
    fn a_member_that_is_a_word() {
        let is = |text: &str| is_member(text.as_bytes(), "method", "initialize");
        assert!(is(r#"{"id":1,"method":"initialize"}"#));
        assert!(is(r#"{"m\u0065thod":"\u0069nitialize"}"#));
        assert!(!is(r#"{"method":"initialized"}"#));
        assert!(!is(r#"{"params":{"method":"initialize"}}"#));
        assert!(!is(r#"{"method":1}"#));
        assert!(!is(r#"{"method":"initialize""#));
    }

    #[test]
    fn the_id_of_a_line_whatever_the_pieces() {
        let deep = |n: usize| format!(r#"{{"id":1,"x":{}{}}}"#, "[".repeat(n), "]".repeat(n));
        let (fits, over) = ("9".repeat(LONGEST_ID), "9".repeat(LONGEST_ID + 1));
        let cases: Vec<(String, Option<&str>)> = vec![
            (r#"{"x":"a","id":7}"#.into(), Some("7")),
            (
                r#" { "id" : -1.50e+9 , "x" : [ ] } "#.into(),
                Some("-1.50e+9"),
            ),
            (
                r#"{"\u0069d":"a\u0041\"}"}"#.into(),
                Some(r#""a\u0041\"}""#),
            ),
            (
                r#"{"id":[1, {"id":2}],"x":{"id":3}}"#.into(),
                Some(r#"[1, {"id":2}]"#),
            ),
            (r#"{"id":{},"y":"\\"}"#.into(), Some("{}")),
            (r#"{"id":1,"id":true}"#.into(), Some("true")),
            (r#"{"id":1,"id":null}"#.into(), None),
            (
                r#"{"x":{"id":3},"y":[{"id":4}],"z":"\"id\":5"}"#.into(),
                None,
            ),
            ("{}".into(), None),
            ("".into(), None),
            (r#"[{"id":1}]"#.into(), None),
            // Not JSON to its end: no id can be told for sure.
            (r#"{"id":7"#.into(), None),
            (r#"{"id":7,"x":"a"#.into(), None),
            (r#"{"id":7,"x":tru}"#.into(), None),
            (r#"{"id":7,"x":[1}}"#.into(), None),
            (r#"{"id":7,}"#.into(), None),
            (r#"{"id":7} x"#.into(), None),
            (r#"{"id":7,"x":"\q"}"#.into(), None),
            (r#"{"id":7,"x":"\u12g4"}"#.into(), None),
            ("{\"id\":7,\"x\":\"\t\"}".into(), None),
            (r#"{"id":01}"#.into(), None),
            (r#"{"id":1.}"#.into(), None),
            (r#"{"id":-}"#.into(), None),
            (r#"{"id":7,"x":1e}"#.into(), None),
            (r#"{x"id":7}"#.into(), None),
            (deep(DEEPEST), Some("1")),
            (deep(DEEPEST + 1), None),
            (format!(r#"{{"id":{fits}}}"#), Some(&fits)),
            (format!(r#"{{"id":{over}}}"#), None),
            (format!(r#"{{"id":{over},"id":2}}"#), Some("2")),
        ];
        for (line, id) in &cases {
            for piece in [1, 3, 1 << 20] {
                assert_eq!(
                    passing(line.as_bytes(), piece).as_deref(),
                    *id,
                    "{:.80}, {piece} at a time",
                    line
                );
            }
        }
        // Only the id has to be UTF-8.
        assert_eq!(
            passing(b"{\"id\":7,\"x\":\"\xff\"}", 1).as_deref(),
            Some("7")
        );
        assert_eq!(passing(b"{\"id\":\"\xff\"}", 1), None);
    }
}
