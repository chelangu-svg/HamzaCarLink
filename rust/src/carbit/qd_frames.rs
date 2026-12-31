// SPDX-License-Identifier: GPL-3.0-only
//! QDLink（东软）的两种报文：新的 5A5A 帧，和旧的 `!BIN` 512 字节块。都是大端，按 512 补零。
pub const CHUNK: usize = 512;
pub const HEADER: usize = 16;
pub const CMD: u8 = 0;
pub const VIDEO: u8 = 1;
pub const TOUCH: u8 = 2;
pub const APP: u8 = 13;
pub const JSON: u8 = 1;
pub const H264: u8 = 2;

pub const BIN_CMD: i32 = 0;
pub const BIN_SCREEN: i32 = 1;
pub const BIN_HU: i32 = 3;
pub const BIN_TOUCH: i32 = 10;
pub const BIN_SPEECH: i32 = 12;
pub const CMD_VERSION: i32 = 3;
pub const CMD_LAND_MODE: i32 = 5;
pub const CMD_HEARTBEAT: i32 = 10;
pub const CMD_PLAY_STATUS: i32 = 12;
const CMD_UPGRADE: i32 = 13;
pub const CMD_CAPTURE_SUPPORT: i32 = 16;
pub const CMD_KEY_FRAME: i32 = 17;
pub const ACTION_ENCODER_ARGS: i32 = 18;
/// 旧格式文本里的整数 1。
pub const INT_1: &str = r#"{"D":0,"T":"i","V":1}"#;

const MAX_FRAME: i32 = 4 << 20;
const MAGIC: &[u8] = b"5A5A";
const BIN: &[u8] = b"!BIN";

pub fn get(b: &[u8], at: usize) -> i32 { i32::from_be_bytes(b[at..at + 4].try_into().unwrap()) }
pub fn get16(b: &[u8], at: usize) -> i16 { i16::from_be_bytes(b[at..at + 2].try_into().unwrap()) }
fn padded(n: usize) -> usize { n.div_ceil(CHUNK) * CHUNK }

/// 报文头、扩展头、内容，补零到 512 的倍数；长度字段不含补的零。
pub fn frame(kind: u8, format: u8, payload: &[u8], ext: &[u8]) -> Vec<u8> {
    let total = HEADER + ext.len() + payload.len();
    let mut out = Vec::with_capacity(padded(total));
    out.extend(MAGIC);
    out.extend((total as i32).to_be_bytes());
    out.extend((ext.len() as u16).to_be_bytes());
    out.extend([kind, 0, 0, format, 0, 0]);
    out.extend(ext);
    out.extend(payload);
    out.resize(padded(total), 0);
    out
}

/// 画面的扩展头：横屏（90）、应用内显示，后面是车机要的编码参数。
pub fn video_ext(w: i32, h: i32, encoding: i32, fps: i32, rate: i32, interval: i32) -> Vec<u8> {
    let mut e = vec![0, 32, 1, 0];
    e.extend(w.to_be_bytes());
    e.extend(h.to_be_bytes());
    e.extend([0, 90, 1, encoding as u8]);
    for v in [fps, rate, interval] { e.extend(v.to_be_bytes()); }
    e.push(1);
    e.resize(32, 0);
    e
}

/// 一个旧格式的块，按位置填数。
pub struct Block(pub Vec<u8>);
impl Block {
    pub fn new(kind: i32, action: i32, request: i32, response: i32) -> Self {
        let mut b = BIN.to_vec();
        for v in [kind, 512, 512, 64, request, response, action] { b.extend(v.to_be_bytes()); }
        b.extend(32..64u8);
        b.resize(CHUNK, 0);
        Self(b)
    }
    /// 答复：照抄请求的前 `keep` 个字节，其余清零，从 192 开始填。
    pub fn reply(request: &[u8], keep: usize) -> Self {
        let mut b = request[..keep.min(request.len())].to_vec();
        b.resize(CHUNK, 0);
        Self(b)
    }
    pub fn put(mut self, at: usize, values: &[i32]) -> Self {
        for (i, v) in values.iter().enumerate() { self.0[at + i * 4..at + i * 4 + 4].copy_from_slice(&v.to_be_bytes()); }
        self
    }
}

/// 连上以后先发一次的旧格式“应用状态”。
pub fn app_status(sdk: i32) -> Vec<u8> { Block::new(0, 2, 128, 128).put(64, &[0, 1, 1, sdk, 2]).0 }
pub fn upgrade() -> Vec<u8> { Block::new(BIN_CMD, 2, 128, 128).put(68, &[CMD_UPGRADE, 5]).0 }
pub fn speech() -> Vec<u8> { Block::new(BIN_SPEECH, 0, 16, 16).put(64, &[1, 16000, 1, 16]).0 }

pub fn hu_message(text: &[u8]) -> Vec<u8> {
    let total = CHUNK + padded(text.len());
    let mut b = Block::new(BIN_HU, 2, 64, 0).put(8, &[total as i32]).put(64, &[text.len() as i32]).0;
    b.extend(text);
    b.resize(total, 0);
    b
}

/// `A6A6` 文本：总长度、应用名、功能名和每个参数前面都有十六进制长度，最后是 CRC-16/XMODEM。
pub fn a6a6(logic: &str, args: &[&str]) -> Vec<u8> {
    const NAME: &str = "QDRIVE_ASSISTANT";
    let mut body = format!("{:02x}{NAME}{:02x}{logic}{:02x}", NAME.len(), logic.len(), args.len());
    for a in args { body += &format!("{:08x}{a}", a.len()); }
    let text = format!("A6A600{:08x}{body}", 14 + body.len() + 4);
    format!("{text}{:04x}", crc16(text.as_bytes())).into_bytes()
}

/// A6A6 文本里的功能名，例如 HUINFO。
pub fn logic_id(b: &[u8]) -> Option<&[u8]> {
    let size = |at: usize| usize::from_str_radix(std::str::from_utf8(b.get(at..at + 2)?).ok()?, 16).ok();
    if !b.starts_with(b"A6A6") { return None; }
    let i = 16 + size(14)?;
    b.get(i + 2..i + 2 + size(i)?)
}

pub fn crc16(b: &[u8]) -> u16 {
    b.iter().fold(0, |crc, &x| (0..8).fold(crc ^ ((x as u16) << 8), |c, _| if c & 0x8000 != 0 { (c << 1) ^ 0x1021 } else { c << 1 }))
}

/// 一段 Annex-B 数据里第一个 NAL 的类型。
pub fn nal_type(b: &[u8]) -> u8 {
    let i = if b.len() > 3 && b[2] == 1 { 3 } else { 4 };
    b.get(i).map_or(255, |x| x & 0x1F)
}

#[derive(Debug, PartialEq)]
pub enum Piece { Frame { kind: u8, format: u8, payload: Vec<u8> }, Bin { block: Vec<u8>, extra: Vec<u8> }, Junk(Vec<u8>) }

/// 从 512 字节一段的读取里拼出完整报文。报文之间的零是填充，其他内容当作杂音报告。
#[derive(Default)]
pub struct Reader(Vec<u8>);

impl Reader {
    pub fn feed(&mut self, data: &[u8]) { self.0.extend_from_slice(data); }

    pub fn next(&mut self) -> Option<Piece> {
        let zeros = self.0.iter().position(|&x| x != 0).unwrap_or(self.0.len());
        self.0.drain(..zeros);
        if self.0.is_empty() { return None; }
        match self.0.windows(4).position(|w| w == MAGIC || w == BIN) {
            None => return Some(Piece::Junk(std::mem::take(&mut self.0))),
            Some(0) => {}
            Some(n) => return Some(Piece::Junk(self.0.drain(..n).collect())),
        }
        let b = &self.0;
        if b.starts_with(BIN) {
            if b.len() < CHUNK { return None; }
            let extra = match get(b, 4) {
                BIN_HU if get(b, 28) == 1 => get(b, 8).wrapping_sub(get(b, 12)),
                BIN_SPEECH => get(b, 8).wrapping_sub(CHUNK as i32),
                _ => 0,
            };
            if !(0..=MAX_FRAME).contains(&extra) { return Some(self.skip()); }
            let total = CHUNK + extra as usize;
            if b.len() < total { return None; }
            let mut block: Vec<u8> = self.0.drain(..total).collect();
            let extra = block.split_off(CHUNK);
            return Some(Piece::Bin { block, extra });
        }
        if b.len() < HEADER { return None; }
        let (total, body) = (get(b, 4), HEADER + get16(b, 8) as u16 as usize);
        if total > MAX_FRAME || total < body as i32 { return Some(self.skip()); }
        if b.len() < total as usize { return None; }
        let (kind, format) = (b[10], b[13]);
        let mut payload: Vec<u8> = self.0.drain(..total as usize).collect();
        payload.drain(..body);
        Some(Piece::Frame { kind, format, payload })
    }

    fn skip(&mut self) -> Piece {
        let head = self.0[..HEADER].to_vec();
        self.0.drain(..4);
        Piece::Junk(head)
    }
}
