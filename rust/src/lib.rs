// SPDX-License-Identifier: GPL-3.0-only
//! HamzaCarLink 的协议核心。协议、加密、网络线程都在这里，Kotlin 只留安卓系统接口。
pub mod aap;
pub mod audio;
pub mod carbit;
pub mod carlife;
pub mod iccoa;
pub mod receiver;
mod bridge;
mod proto;
