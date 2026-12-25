//! The client's lines, read ahead into memory of one size. A line over
//! `MAX_FRAME` is dropped as it goes by, and only its id is kept.

use std::io::{ErrorKind, Read};

use crate::json::PassingId;
use crate::MAX_FRAME;

const CHUNK: usize = 1 << 16;
/// A whole line with its "\r\n", and one more read.
const ROOM: usize = MAX_FRAME + 2 + CHUNK;

pub enum Got<'a> {
    Line(&'a [u8]),
    TooLong(PassingId),
    End,
}

pub struct Lines<R> {
    from: R,
    bytes: Vec<u8>,
    /// Read and not answered: `start..end`; the line in hand ends at `next`.
    start: usize,
    end: usize,
    next: usize,
}

impl<R: Read> Lines<R> {
    pub fn new(from: R) -> Lines<R> {
        Lines {
            from,
            bytes: vec![0; ROOM],
            start: 0,
            end: 0,
            next: 0,
        }
    }

    /// The next line, without its line break. The one before it is done with.
    pub fn read(&mut self) -> Got<'_> {
        self.done();
        let mut looked = self.start;
        let to = loop {
            if let Some(at) = self.line_break(looked) {
                self.next = at + 1;
                break at;
            }
            if self.end - self.start > MAX_FRAME + 1 {
                return self.drop_line();
            }
            let kept = self.end - self.start;
            if !self.more() {
                if kept == 0 {
                    return Got::End;
                }
                self.next = self.end;
                break self.end;
            }
            looked = self.start + kept;
        };
        let line = self.start..to;
        let line = match self.bytes[line.clone()] {
            [.., b'\r'] => line.start..line.end - 1,
            _ => line,
        };
        if line.len() > MAX_FRAME {
            let mut passing = PassingId::new();
            passing.read(&self.bytes[line]);
            return Got::TooLong(passing);
        }
        Got::Line(&self.bytes[line])
    }

    fn done(&mut self) {
        self.start = self.next;
        if self.start == self.end {
            (self.start, self.end, self.next) = (0, 0, 0);
        }
    }

    fn line_break(&self, after: usize) -> Option<usize> {
        let at = self.bytes[after..self.end]
            .iter()
            .position(|c| *c == b'\n')?;
        Some(after + at)
    }

    /// Reads on. False at the end, or when the client cannot be read.
    fn more(&mut self) -> bool {
        if ROOM - self.end < CHUNK && self.start > 0 {
            self.bytes.copy_within(self.start..self.end, 0);
            self.end -= self.start;
            (self.start, self.next) = (0, 0);
        }
        loop {
            match self.from.read(&mut self.bytes[self.end..]) {
                Ok(0) => return false,
                Ok(n) => {
                    self.end += n;
                    return true;
                }
                Err(e) if e.kind() == ErrorKind::Interrupted => {}
                Err(_) => return false,
            }
        }
    }

    /// Drops a line too long to keep, to its end.
    fn drop_line(&mut self) -> Got<'_> {
        let mut passing = PassingId::new();
        loop {
            let at = self.line_break(self.start);
            passing.read(&self.bytes[self.start..at.unwrap_or(self.end)]);
            self.next = at.map_or(self.end, |at| at + 1);
            self.done();
            if at.is_some() || !self.more() {
                return Got::TooLong(passing);
            }
        }
    }
}
