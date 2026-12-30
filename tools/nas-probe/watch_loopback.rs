// 东看看通用版。只探测 IPv4 回环 TCP，不监听、不发包，也不选择物理网络。
use socket2::{Domain, Protocol, Socket, Type};
use std::{net::SocketAddr, sync::OnceLock};

fn probe() -> i32 {
    let address = SocketAddr::from(([127, 0, 0, 1], 0));
    let socket = match Socket::new(Domain::IPV4, Type::STREAM, Some(Protocol::TCP)) {
        Ok(s) => s,
        Err(_) => return -1,
    };
    if socket.bind(&address.into()).is_err() {
        return -2;
    }
    match socket.bind_device(Some(b"lo")) {
        Ok(()) => 0,
        Err(error) => error.raw_os_error().unwrap_or(-3),
    }
}

// 原生转发和设置页共用进程内检测结果。仅绑定网卡的 EPERM / EACCES 启用兼容。
pub fn status() -> i32 {
    static RESULT: OnceLock<i32> = OnceLock::new();
    *RESULT.get_or_init(probe)
}

pub fn restricted() -> bool {
    matches!(status(), 1 | 13)
}
