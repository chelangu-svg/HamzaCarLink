// SPDX-License-Identifier: GPL-3.0-only
//! 分帧：通道、标志、长度，分段消息的第一帧再带总长度，都是大端。加密的帧里是一个 TLS 记录。
use std::collections::{HashMap, HashSet};
use std::io::{self, Read};

const FIRST: u8 = 1;
const LAST: u8 = 2;
const CONTROL: u8 = 4;
const ENCRYPTED: u8 = 8;
/// 官方手机发出的最大整帧是 16128 字节，有些车机按它准备缓冲区；扣去帧头和 TLS 记录的额外部分。
pub const MAX_PAYLOAD: usize = 16128 - 8 - (5 + 8 + 16);
const MAX_MESSAGE: usize = 8 << 20;

#[derive(Debug, PartialEq, Clone)]
pub struct Message { pub channel: u8, pub control: bool, pub encrypted: bool, pub id: u16, pub body: Vec<u8> }

#[derive(Debug, PartialEq)]
pub enum Broken { /** 连接断了或解密失败 */ Read(String), /** 对方的分帧错了，之后的数据没法再读 */ Framing(String) }
impl From<io::Error> for Broken { fn from(e: io::Error) -> Self { Broken::Read(e.to_string()) } }

struct Partial { total: usize, data: Vec<u8>, encrypted: bool }

/// 读出完整的消息。不同通道的分段可能交错到达。
pub struct Reader<R> { input: R, partial: HashMap<u8, Partial>, skipping: HashSet<u8>, tolerant: bool }

impl<R: Read> Reader<R> {
    pub fn new(input: R) -> Self { Self { input, partial: HashMap::new(), skipping: HashSet::new(), tolerant: false } }
    /// 不核对声明的总长度，没有开头的分段直接丢弃。手机一侧的 Android Auto 有时会这样发。
    pub fn tolerant(input: R) -> Self { Self { tolerant: true, ..Self::new(input) } }

    /// `open` 解密一帧；还没有建立 TLS 时是 None，提前到的加密消息会被跳过。
    pub fn read(&mut self, open: Option<&dyn Fn(&[u8]) -> Result<Vec<u8>, String>>, log: &dyn Fn(String)) -> Result<Message, Broken> {
        loop {
            let mut h = [0; 4];
            self.input.read_exact(&mut h)?;
            let [channel, flags, ..] = h;
            let (first, last, encrypted) = (flags & FIRST != 0, flags & LAST != 0, flags & ENCRYPTED != 0);
            let mut total = [0; 4];
            if first && !last { self.input.read_exact(&mut total)?; }
            let mut data = vec![0; u16::from_be_bytes([h[2], h[3]]) as usize];
            self.input.read_exact(&mut data)?;

            if self.skipping.contains(&channel) {
                if first || last { self.skipping.remove(&channel); }
                if !first { continue; }
            }
            if encrypted {
                let Some(open) = open else {
                    log(format!("skipping a message encrypted before TLS is up (ch={channel})"));
                    self.partial.remove(&channel);
                    if !last { self.skipping.insert(channel); }
                    continue;
                };
                data = open(&data).map_err(Broken::Read)?;
            }
            if first && last { return message(channel, flags, encrypted, data); }
            let mut p = if first {
                let total = u32::from_be_bytes(total) as usize;
                if total > MAX_MESSAGE { return Err(Broken::Framing(format!("declared message size {total} out of range (ch={channel})"))); }
                Partial { total, data: Vec::with_capacity(total.min(data.len() * 4)), encrypted: true }
            } else if self.tolerant && !self.partial.contains_key(&channel) {
                log(format!("dropping a continuation without a first frame (ch={channel})"));
                continue;
            } else {
                self.partial.remove(&channel).ok_or_else(|| Broken::Framing(format!("continuation frame without a first frame (ch={channel})")))?
            };
            if !self.tolerant && p.data.len() + data.len() > p.total { return Err(Broken::Framing(format!("reassembled message exceeds declared size {} (ch={channel})", p.total))); }
            if self.partial.iter().filter(|(c, _)| **c != channel).map(|(_, p)| p.data.len()).sum::<usize>() + p.data.len() + data.len() > 2 * MAX_MESSAGE {
                return Err(Broken::Framing(format!("too much partial data buffered (ch={channel})")));
            }
            p.data.extend(data);
            p.encrypted &= encrypted; // 有一段是明文，整条就算明文
            if last { return message(channel, flags, p.encrypted, p.data); }
            self.partial.insert(channel, p);
        }
    }
}

fn message(channel: u8, flags: u8, encrypted: bool, mut data: Vec<u8>) -> Result<Message, Broken> {
    if data.len() < 2 { return Err(Broken::Read(format!("message too short on ch={channel}"))); }
    let id = u16::from_be_bytes([data[0], data[1]]);
    data.drain(..2);
    Ok(Message { channel, control: flags & CONTROL != 0, encrypted, id, body: data })
}

/// 消息的明文：编号加内容。
pub fn plain(id: u16, body: &[u8]) -> Vec<u8> { [&id.to_be_bytes()[..], body].concat() }

/// 把一条消息拆成帧写出去。每一帧一次写入：现代、起亚的车机要求一次 USB 传输正好是一帧，合在一起写会让它停止读取。
pub fn write(channel: u8, control: bool, seal: Option<&dyn Fn(&[u8]) -> Result<Vec<u8>, String>>, plain: &[u8], put: &mut dyn FnMut(&[u8]) -> io::Result<()>) -> Result<(), String> {
    let base = if control { CONTROL } else { 0 } | if seal.is_some() { ENCRYPTED } else { 0 };
    let count = plain.chunks(MAX_PAYLOAD).len();
    for (i, chunk) in plain.chunks(MAX_PAYLOAD).enumerate() {
        let (first, last) = (i == 0, i + 1 == count);
        let sealed;
        let body = match seal { Some(s) => { sealed = s(chunk)?; &sealed[..] } None => chunk };
        let size = u16::try_from(body.len()).map_err(|_| format!("frame too large: {}", body.len()))?;
        let mut f = Vec::with_capacity(8 + body.len());
        f.extend([channel, base | if first { FIRST } else { 0 } | if last { LAST } else { 0 }]);
        f.extend(size.to_be_bytes());
        if first && !last { f.extend((plain.len() as u32).to_be_bytes()); }
        f.extend(body);
        put(&f).map_err(|e| e.to_string())?;
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    fn quiet(_: String) {}
    fn all(channel: u8, plain: &[u8]) -> Vec<Vec<u8>> { let mut v = vec![]; write(channel, false, None, plain, &mut |f| { v.push(f.to_vec()); Ok(()) }).unwrap(); v }

    #[test]
    fn long_messages_are_split_and_joined_even_when_interleaved() {
        let long = plain(0x8001, &(0..40_000).map(|i| i as u8).collect::<Vec<_>>());
        let (a, b) = (all(1, &long), all(2, &long));
        assert_eq!((a.len(), a[0].len(), &a[0][..8]), (3, MAX_PAYLOAD + 8, &[1, 1, 0x3E, 0xDB, 0, 0, 0x9C, 0x42][..]));
        assert_eq!((a[1][1], a[2][1]), (0, 2));
        let wire = [&a[0], &b[0], &a[1], &b[1], &all(3, &[0, 5])[0], &b[2], &a[2]].map(|f| f.clone()).concat();
        let mut r = Reader::new(&wire[..]);
        let mut next = || { let m = r.read(None, &quiet).unwrap(); (m.channel, m.id, m.body.len()) };
        assert_eq!([next(), next(), next()], [(3, 5, 0), (2, 0x8001, 40_000), (1, 0x8001, 40_000)]);
    }

    #[test]
    fn sealed_frames_fit_the_official_size_and_early_ones_are_skipped() {
        let mut v = vec![];
        write(1, true, Some(&|p| Ok([&[9; 29][..], p].concat())), &vec![7; 20_000], &mut |f| { v.push(f.to_vec()); Ok(()) }).unwrap();
        assert_eq!((v[0].len(), v[0][1], v[1][1]), (16128, 1 | 4 | 8, 2 | 4 | 8));
        let wire = [v.concat(), all(0, &[0, 1, 2]).concat()].concat();
        assert_eq!(Reader::new(&wire[..]).read(None, &quiet).unwrap().body, [2]);
        let m = Reader::new(&wire[..]).read(Some(&|r| Ok(r[29..].to_vec())), &quiet).unwrap();
        assert!(m.encrypted && m.control && m.body.len() == 19_998);
    }

    #[test]
    fn broken_framing_is_told_apart_from_a_lost_link() {
        let read = |b: &[u8]| Reader::new(b).read(None, &quiet).unwrap_err();
        assert!(matches!(read(&[1, 0, 0, 1, 5]), Broken::Framing(_)));
        assert!(matches!(read(&[1, 1, 0, 1, 0x7F, 0, 0, 0, 5]), Broken::Framing(_)));
        assert!(matches!(read(&[1, 1, 0, 2, 0, 0, 0, 1, 5, 5]), Broken::Framing(_)));
        assert!(matches!(read(&[1, 3, 0, 1, 5]), Broken::Read(_)));
        assert!(matches!(read(&[1, 3]), Broken::Read(_)));
    }
}
