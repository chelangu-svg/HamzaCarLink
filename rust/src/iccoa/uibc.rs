// SPDX-License-Identifier: GPL-3.0-only
//! 触摸回传：一串首尾相接的单层 JSON，数值都是整数。type=1 是触摸，其它是按键。

#[derive(Debug, PartialEq, Clone)]
pub enum Input {
    /// 动作码与安卓一致；坐标以车机给出的宽高为准。
    Touch { action: i32, width: i32, height: i32, points: Vec<(i32, i32, i32)> },
    Key { action: i32, code: i32 },
}

#[derive(Default)]
pub struct Parser(Vec<u8>);

impl Parser {
    pub fn feed(&mut self, chunk: &[u8]) -> Vec<Input> {
        self.0.extend_from_slice(chunk);
        let mut out = Vec::new();
        let mut done = 0;
        while let Some(end) = self.0[done..].iter().position(|b| *b == b'}').map(|i| done + i) {
            if let Some(start) = self.0[done..end].iter().rposition(|b| *b == b'{') { out.extend(parse(&self.0[done + start..end])); }
            done = end + 1;
        }
        self.0.drain(..done);
        if self.0.len() > 65536 { self.0.clear(); }
        out
    }
}

fn parse(b: &[u8]) -> Option<Input> {
    let text = std::str::from_utf8(b).ok()?;
    let get = |name: &str| -> Option<i32> {
        text.trim_start_matches('{').split(',').filter_map(|p| p.split_once(':')).filter(|(k, _)| k.trim().trim_matches('"') == name).last()?.1.trim().parse().ok()
    };
    let action = get("action")?;
    if get("type") != Some(1) { return Some(Input::Key { action, code: get("keycode")? }); }
    let count = get("count").filter(|c| (1..=10).contains(c))?;
    let points = (0..count).map(|i| Some((get(&format!("trackID{i}")).unwrap_or(i), get(&format!("x{i}"))?, get(&format!("y{i}"))?))).collect::<Option<_>>()?;
    Some(Input::Touch { action, width: get("width").unwrap_or(0), height: get("height").unwrap_or(0), points })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pieces_are_joined_and_noise_is_skipped() {
        let mut p = Parser::default();
        assert!(p.feed(br#"{"type":1,"action":0,"width":1280,"height":720,"count":2,"trackID0":3,"x0":10,"y0"#).is_empty());
        let two = p.feed(b"\": 20 , \"trackID1\":4,\"x1\":-1,\"y1\":40}{\"type\":2,\"action\":1,\"keycode\":4,\"metaState\":0}junk}{\"action\":");
        assert_eq!(two, [Input::Touch { action: 0, width: 1280, height: 720, points: vec![(3, 10, 20), (4, -1, 40)] }, Input::Key { action: 1, code: 4 }]);
        assert!(p.feed(b"5}").is_empty(), "没有按键码");
        for bad in [r#"{"type":1,"action":0,"count":11}"#, r#"{"type":1,"action":0,"count":1,"x0":1}"#, "{}", "\u{7f}{\"a\":}"] { assert!(p.feed(bad.as_bytes()).is_empty(), "{bad}"); }
        p.feed(&[b'x'; 70000]);
        assert!(p.0.is_empty());
    }
}
