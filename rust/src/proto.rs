// SPDX-License-Identifier: GPL-3.0-only
//! 够用的 protobuf 读写：只需要 varint 和 length-delimited。

#[derive(Default, Clone)]
pub struct Writer(Vec<u8>);

impl Writer {
    pub fn new() -> Self { Self::default() }
    fn raw(&mut self, mut v: u64) {
        while v > 0x7F { self.0.push(v as u8 | 0x80); v >>= 7; }
        self.0.push(v as u8);
    }
    pub fn varint(mut self, field: u32, value: i64) -> Self {
        self.raw((field as u64) << 3);
        self.raw(value as u64);
        self
    }
    pub fn bytes(mut self, field: u32, value: &[u8]) -> Self {
        self.raw((field as u64) << 3 | 2);
        self.raw(value.len() as u64);
        self.0.extend_from_slice(value);
        self
    }
    /// 已经编码好的字段，原样放入。
    pub fn raw_field(mut self, encoded: &[u8]) -> Self { self.0.extend_from_slice(encoded); self }
    /// 只写数字，用于打包的重复字段。
    pub fn number(mut self, value: i64) -> Self { self.raw(value as u64); self }
    pub fn string(self, field: u32, value: &str) -> Self { self.bytes(field, value.as_bytes()) }
    pub fn build(self) -> Vec<u8> { self.0 }
}

enum Value<'a> { Int(u64), Bytes(&'a [u8]) }

pub struct Reader<'a>(Vec<(u32, Value<'a>, &'a [u8])>);

fn varint(b: &[u8], at: &mut usize) -> Option<u64> {
    let mut v = 0u64;
    for shift in (0..64).step_by(7) {
        let c = *b.get(*at)?;
        *at += 1;
        v |= ((c & 0x7F) as u64) << shift;
        if c & 0x80 == 0 { return Some(v); }
    }
    None
}

impl<'a> Reader<'a> {
    /// 整条消息是否能完整解析。
    pub fn complete(b: &'a [u8]) -> bool { Self::scan(b).1 == b.len() }
    /// 截断或损坏的尾部直接丢弃，已解析的字段仍然有效。
    pub fn parse(b: &'a [u8]) -> Self { Self::scan(b).0 }
    fn scan(b: &'a [u8]) -> (Self, usize) {
        let mut out = Vec::new();
        let (mut i, mut good) = (0, 0);
        while i < b.len() {
            let Some(tag) = varint(b, &mut i) else { break };
            let fixed = |i: &mut usize, n: usize| { let s = b.get(*i..*i + n)?; *i += n; Some(Value::Bytes(s)) };
            let value = match tag & 7 {
                0 => varint(b, &mut i).map(Value::Int),
                1 => fixed(&mut i, 8),
                2 => varint(b, &mut i).filter(|n| *n <= (b.len() - i) as u64).and_then(|n| fixed(&mut i, n as usize)),
                5 => fixed(&mut i, 4),
                _ => None,
            };
            let Some(value) = value else { break };
            out.push(((tag >> 3) as u32, value, &b[good..i]));
            good = i;
        }
        (Reader(out), good)
    }
    fn all(&self, field: u32) -> impl Iterator<Item = &Value<'a>> { self.0.iter().filter(move |(f, ..)| *f == field).map(|(_, v, _)| v) }
    pub fn int(&self, field: u32) -> Option<i32> { self.all(field).find_map(|v| if let Value::Int(n) = v { Some(*n as i32) } else { None }) }
    pub fn bytes(&self, field: u32) -> Option<&'a [u8]> { self.all(field).find_map(|v| if let Value::Bytes(b) = v { Some(*b) } else { None }) }
    /// 重复的整数，打包或不打包的写法都认。
    pub fn ints(&self, field: u32) -> Vec<i32> {
        let mut out = Vec::new();
        for v in self.all(field) {
            match v {
                Value::Int(n) => out.push(*n as i32),
                Value::Bytes(b) => { let mut i = 0; while i < b.len() { match varint(b, &mut i) { Some(n) => out.push(n as i32), None => break } } }
            }
        }
        out
    }
    /// 每个字段的编号和原样编码。
    pub fn raw(&self) -> impl Iterator<Item = (u32, &'a [u8])> + '_ { self.0.iter().map(|(f, _, raw)| (*f, *raw)) }
    pub fn string(&self, field: u32) -> Option<String> { self.bytes(field).map(|b| String::from_utf8_lossy(b).into_owned()) }
    pub fn messages(&self, field: u32) -> Vec<Reader<'a>> {
        self.all(field).filter_map(|v| if let Value::Bytes(b) = v { Some(Reader::parse(b)) } else { None }).collect()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn known_vectors_and_round_trip() {
        // protobuf 官方文档的例子：字段 1 = 150，字段 2 = "testing"。
        assert_eq!(Writer::new().varint(1, 150).build(), [8, 0x96, 1]);
        assert_eq!(Writer::new().string(2, "testing").build(), b"\x12\x07testing");
        let b = Writer::new().varint(1, 300).string(2, "小米").bytes(3, &Writer::new().varint(1, 5).build()).build();
        let p = Reader::parse(&b);
        assert_eq!((p.int(1), p.string(2).as_deref(), p.messages(3)[0].int(1), p.int(9)), (Some(300), Some("小米"), Some(5), None));
    }

    #[test]
    fn repeated_numbers_packed_or_not() {
        assert_eq!(Reader::parse(&[8, 1, 8, 0x96, 1, 10, 2, 7, 9]).ints(1), [1, 150, 7, 9]);
        assert_eq!(Reader::parse(&[8, 1, 18, 1, 65]).raw().collect::<Vec<_>>(), [(1, &[8, 1][..]), (2, &[18, 1, 65][..])]);
    }

    #[test]
    fn negative_numbers_take_ten_bytes_and_come_back() {
        let b = Writer::new().varint(1, -5).build();
        assert_eq!((b.len(), Reader::parse(&b).int(1)), (11, Some(-5)));
    }

    #[test]
    fn damage_keeps_the_fields_before_it() {
        for tail in [&[0x12, 50, 1][..], &[0x12, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 1], &[0x0B], &[0x80]] {
            let b = [&[8, 1][..], tail].concat();
            assert_eq!(Reader::parse(&b).int(1), Some(1));
        }
    }
}
