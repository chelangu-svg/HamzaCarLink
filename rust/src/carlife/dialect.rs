// SPDX-License-Identifier: GPL-3.0-only

/// 手机车联说的几种 CarLife。小米、OPPO 固定用 4.1；其它品牌的系统组件可能只认旧的明文版本。
#[derive(Debug, Clone, Copy, PartialEq)]
pub enum Dialect { Encrypted41, Plain30, Plain32 }

impl Dialect {
    pub fn version(self) -> (i64, i64) { match self { Dialect::Encrypted41 => (4, 1), Dialect::Plain30 => (3, 0), Dialect::Plain32 => (3, 2) } }
    pub fn plain(self) -> bool { self != Dialect::Encrypted41 }
}

/// 一轮连接的结果。`negotiating` 表示断在握手阶段，而不是中途掉了某个通道。
#[derive(Default, Clone, Copy)]
pub struct Outcome { pub picture: bool, pub authenticated: bool, pub rejected: bool, pub negotiating: bool }

/// 不知道对方版本时逐个试：4.1 → 3.0 → 3.2 → 再从头来。出过画面就固定下来；
/// 对方已经开始加密认证，说明它就是 4.1，绝不降级到明文。
pub struct Picker { automatic: bool, pub current: Dialect, confirmed: bool, failures: u32 }

impl Picker {
    pub fn new(automatic: bool) -> Self { Picker { automatic, current: Dialect::Encrypted41, confirmed: false, failures: 0 } }

    pub fn ended(&mut self, r: Outcome) {
        if !self.automatic { return; }
        if r.authenticated { self.select(Dialect::Encrypted41); self.confirmed = true; return; }
        if r.picture { self.confirmed = true; self.failures = 0; return; }
        self.failures += 1;
        if self.confirmed && !r.rejected && self.failures < 3 { return; }
        let tired = r.rejected || self.failures >= 2;
        match self.current {
            Dialect::Encrypted41 if r.rejected || r.negotiating => self.select(Dialect::Plain30),
            Dialect::Plain30 if tired => self.select(Dialect::Plain32),
            Dialect::Plain32 if tired => self.select(Dialect::Encrypted41),
            _ => {}
        }
    }

    fn select(&mut self, d: Dialect) {
        if d != self.current { self.current = d; self.failures = 0; }
        self.confirmed = false;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn an_authenticated_phone_is_never_downgraded() {
        let mut p = Picker::new(true);
        for _ in 0..5 { p.ended(Outcome { authenticated: true, negotiating: true, ..Default::default() }); assert_eq!(p.current, Dialect::Encrypted41); }
    }

    #[test]
    fn xiaomi_and_oppo_are_never_probed() {
        let mut p = Picker::new(false);
        for _ in 0..5 { p.ended(Outcome { rejected: true, negotiating: true, ..Default::default() }); }
        assert_eq!(p.current, Dialect::Encrypted41);
    }

    #[test]
    fn silent_phones_get_every_version_in_turn() {
        let mut p = Picker::new(true);
        let mut seen = vec![p.current];
        for _ in 0..5 { p.ended(Outcome { negotiating: true, ..Default::default() }); seen.push(p.current); }
        use Dialect::*;
        assert_eq!(seen, [Encrypted41, Plain30, Plain30, Plain32, Plain32, Encrypted41]);
    }

    #[test]
    fn a_working_version_survives_two_drops() {
        let mut p = Picker::new(true);
        p.ended(Outcome { rejected: true, ..Default::default() });
        p.ended(Outcome { picture: true, ..Default::default() });
        p.ended(Outcome::default()); p.ended(Outcome::default());
        assert_eq!(p.current, Dialect::Plain30);
        p.ended(Outcome::default());
        assert_eq!(p.current, Dialect::Plain32);
    }
}
