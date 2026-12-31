// SPDX-License-Identifier: GPL-3.0-only
//! 向手机要多大的画面，以及告诉手机“车机”有哪些服务。字段和取值来自 openauto、aasdk，经 AA-Bridge 在真机上确认。
use crate::proto::Writer;

/// 协议只有这九种尺寸，编号从 1 开始：前五种横屏，后四种竖屏。
const SIZES: [(i32, i32); 9] = [(800, 480), (1280, 720), (1920, 1080), (2560, 1440), (3840, 2160), (720, 1280), (1080, 1920), (1440, 2560), (2160, 3840)];

pub const SENSOR: u8 = 1;
pub const VIDEO: u8 = 3;
pub const AUDIO: u8 = 4;
pub const INPUT: u8 = 8;
pub const MIC: u8 = 9;

/// 设置页和车机给出的条件，0 表示没有指定。
pub struct Wish { pub custom: (i32, i32), /** 0 看车机，1 横屏，2 竖屏 */ pub orientation: i32, pub car: (i32, i32), pub small: bool, pub fps: i32, pub density: i32, pub crop: bool, pub phone_audio: bool }

#[derive(Debug, PartialEq, Clone, Copy)]
pub struct Layout { pub size: usize, pub fps: i32, pub density: i32, pub margin: (i32, i32), /** 音乐留在手机上播放，只声明必需的系统声音 */ pub phone_audio: bool }

impl Layout {
    pub fn choose(w: &Wish) -> Self {
        let custom = (w.custom.0 > 0 && w.custom.1 > 0).then_some(w.custom);
        let portrait = match (custom, w.orientation) { (Some((x, y)), _) => y > x, (_, 1) => false, (_, 2) => true, _ => w.car.1 > w.car.0 };
        let size = match custom {
            // 只能在方向相同的尺寸里挑最接近的，不然竖屏车机会收到横过来的画面。
            Some((x, y)) => (0..SIZES.len()).filter(|i| (SIZES[*i].1 > SIZES[*i].0) == portrait).min_by_key(|i| (SIZES[*i].0 as i64 * SIZES[*i].1 as i64 - x as i64 * y as i64).abs()).unwrap(),
            None => match (portrait, w.small) { (false, true) => 1, (false, false) => 2, (true, true) => 5, (true, false) => 6 },
        };
        let (width, height) = SIZES[size];
        let density = if w.density > 0 { w.density } else { ((width.min(height) as f32 / 720. * 213.) as i32).clamp(120, 320) };
        Self { size, fps: if w.fps >= 60 { 60 } else { 30 }, density, margin: if w.crop { margin((width, height), w.car) } else { (0, 0) }, phone_audio: w.phone_audio }
    }
    pub fn width(&self) -> i32 { SIZES[self.size].0 }
    pub fn height(&self) -> i32 { SIZES[self.size].1 }

    /// 服务发现的回答。
    pub fn services(&self) -> Vec<u8> {
        let w = Writer::new;
        let service = |id: u8, field: u32, body: Vec<u8>| w().varint(1, id as i64).bytes(field, &body).build();
        let video = w().varint(1, self.size as i64 + 1).varint(2, if self.fps == 60 { 1 } else { 2 }).varint(3, self.margin.0 as i64).varint(4, self.margin.1 as i64)
            .varint(5, self.density as i64).varint(10, 3).build();
        let pcm = |rate, channels| w().varint(1, rate).varint(2, 16).varint(3, channels).build();
        // 只声明系统声音（PCM）时，Android Auto 就在手机上放音乐；否则声明音乐（AAC）。
        let audio = if self.phone_audio { w().varint(1, 1).varint(2, 2).bytes(3, &pcm(16_000, 1)) } else { w().varint(1, 2).varint(2, 3).bytes(3, &pcm(48_000, 2)) };
        // 触摸范围是实际显示的内容，不含裁掉的边。
        let touch = w().varint(1, (self.width() - self.margin.0).max(1) as i64).varint(2, (self.height() - self.margin.1).max(1) as i64).build();
        let sensors = [13, 1, 10].iter().fold(w(), |b, k| b.bytes(1, &w().varint(1, *k).build()));
        let mut all = w()
            .bytes(1, &service(VIDEO, 3, w().varint(1, 3).varint(5, 1).bytes(4, &video).build()))
            .bytes(1, &service(AUDIO, 3, audio.build()))
            .bytes(1, &service(INPUT, 4, w().bytes(2, &touch).build()))
            .bytes(1, &service(SENSOR, 2, sensors.build()))
            // 麦克风必须带格式，否则手机会以“没有麦克风”为由断开。
            .bytes(1, &service(MIC, 5, w().varint(1, 1).bytes(2, &pcm(16_000, 1)).build()));
        for (id, field) in [(13, 9), (14, 10), (15, 11), (17, 13), (18, 14)] { all = all.bytes(1, &service(id, field, vec![])); }
        let name = "HamzaCarLink";
        let ping = w().varint(1, 3000).varint(2, 1000).varint(3, 200).varint(4, 5).build();
        let info = w().string(1, name).string(2, "Universal").string(3, "2026").string(4, "caraalink").string(5, name).string(6, name).string(7, "1").string(8, "0.1.0").build();
        all.bytes(1, &service(16, 12, w().string(1, name).build()))
            .varint(6, 0).string(14, name).varint(15, 0).bytes(16, &w().bytes(1, &ping).build()).bytes(17, &info).build()
    }
}

/// 让 Android Auto 自己留出边，画面正好是车机的形状。不知道车机尺寸就不留。
fn margin((w, h): (i32, i32), (cw, ch): (i32, i32)) -> (i32, i32) {
    if cw <= 0 || ch <= 0 { return (0, 0); }
    let (car, own) = (cw as f32 / ch as f32, w as f32 / h as f32);
    if own > car + 0.01 { ((w - (h as f32 * car) as i32).max(0), 0) } else if own < car - 0.01 { (0, (h - (w as f32 / car) as i32).max(0)) } else { (0, 0) }
}

/// 太阳低于地平线 0.833° 就算夜间，按《天文年历》的低精度公式。
pub fn is_night(latitude: f64, longitude: f64, epoch_ms: i64) -> bool {
    let n = epoch_ms as f64 / 86_400_000. + 2440587.5 - 2451545.;
    let mean = 280.460 + 0.9856474 * n;
    let anomaly = (357.528 + 0.9856003 * n).to_radians();
    let ecliptic = (mean + 1.915 * anomaly.sin() + 0.020 * (2. * anomaly).sin()).to_radians();
    let tilt = (23.439 - 0.0000004 * n).to_radians();
    let declination = (tilt.sin() * ecliptic.sin()).asin();
    let ascension = (tilt.cos() * ecliptic.sin()).atan2(ecliptic.cos()).to_degrees();
    let sidereal = (18.697374558 + 24.06570982441908 * n) * 15.;
    let hour = (sidereal + longitude - ascension).to_radians();
    let lat = latitude.to_radians();
    (lat.sin() * declination.sin() + lat.cos() * declination.cos() * hour.cos()).asin().to_degrees() < -0.833
}

#[cfg(test)]
mod tests {
    use super::*;
    fn hex(b: Vec<u8>) -> String { b.iter().map(|x| format!("{x:02x}")).collect() }
    const WISH: Wish = Wish { custom: (0, 0), orientation: 0, car: (0, 0), small: true, fps: 30, density: 0, crop: true, phone_audio: false };

    /// 期望值由原来的 Kotlin 实现生成，那一份在真机上连通过。
    #[test]
    fn the_service_list_is_byte_for_byte_the_one_phones_accepted() {
        // 第一份样本的触摸区是 1920×720、没有留边；这里用 1080 高，只差这一处。
        let a = Layout { size: 2, fps: 30, density: 160, margin: (0, 0), phone_audio: false };
        assert_eq!(hex(a.services()), include_str!("golden_media.txt").trim().replace("08800f10d005", "08800f10b808"));
        let b = Layout { size: 5, fps: 60, density: 213, margin: (20, 0), phone_audio: true };
        assert_eq!(hex(b.services()), include_str!("golden_phone_audio.txt").trim());
    }

    #[test]
    fn the_size_follows_the_car_and_the_settings() {
        let of = |w: Wish| { let l = Layout::choose(&w); (l.width(), l.height(), l.density, l.margin) };
        assert_eq!(of(WISH), (1280, 720, 213, (0, 0)));
        assert_eq!(of(Wish { car: (1920, 720), small: false, ..WISH }), (1920, 1080, 319, (0, 360)));
        assert_eq!(of(Wish { car: (1920, 720), crop: false, ..WISH }).3, (0, 0));
        assert_eq!(of(Wish { car: (1280, 720), ..WISH }).3, (0, 0));
        assert_eq!(of(Wish { car: (720, 720), ..WISH }).3, (560, 0));
        assert_eq!(of(Wish { car: (1080, 1920), density: 200, ..WISH }), (720, 1280, 200, (0, 0)));
        assert_eq!(of(Wish { car: (1080, 1920), orientation: 1, crop: false, ..WISH }).0, 1280);
        assert_eq!(of(Wish { orientation: 2, small: false, ..WISH }).1, 1920);
        assert_eq!(of(Wish { custom: (1900, 1000), orientation: 2, ..WISH }).0, 1920);
        assert_eq!(of(Wish { custom: (500, 900), ..WISH }).1, 1280);
        assert_eq!((Layout::choose(&Wish { fps: 60, ..WISH }).fps, Layout::choose(&Wish { fps: 45, ..WISH }).fps), (60, 30));
    }

    /// sunrise-sunset.org，开罗 2026-11-07：日出 06:13，日落 17:03（UTC+2）。
    #[test]
    fn night_falls_with_the_real_sun() {
        let at = |h: i64, m: i64| is_night(30.04, 31.24, 1_794_009_600_000 + ((h - 2) * 60 + m) * 60_000);
        assert_eq!([at(6, 6), at(6, 20), at(12, 0), at(16, 56), at(17, 10), at(23, 0)], [true, false, false, false, true, true]);
    }
}
