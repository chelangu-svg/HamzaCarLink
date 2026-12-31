// SPDX-License-Identifier: GPL-3.0-only
//! ICCOA CarLink 手机端：配对认证、控制通道、Wi-Fi Display 源、TS/RTP 封装和触摸回传。
//! 协议事实和流程来自 AionLink Open（https://github.com/codepdbh/aionlink-open，GPL-3.0-or-later）v0.42，提交 0c999df。
pub mod auth;
pub mod control;
pub mod frame;
pub mod keys;
pub mod link;
pub mod net;
pub mod pairing;
pub mod rtsp;
pub mod ts;
pub mod uibc;
pub mod wfd;
