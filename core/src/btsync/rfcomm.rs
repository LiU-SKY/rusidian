//! A Bluetooth RFCOMM server on Windows (Winsock `AF_BTH` sockets).
//!
//! The server listens on any free RFCOMM channel and announces it in the
//! computer's SDP records under [`SERVICE_UUID`], which is how the phone
//! (`createRfcommSocketToServiceRecord`) finds it. Only paired (bonded)
//! devices get in, over an encrypted link.

use super::proto::{SERVICE_NAME, SERVICE_UUID};
use std::io::{self, Read, Write};
use std::sync::Once;
use std::time::Duration;
use windows_sys::Win32::Devices::Bluetooth::{
    AF_BTH, BLUETOOTH_FIND_RADIO_PARAMS, BTHPROTO_RFCOMM, BluetoothFindFirstRadio, BluetoothFindRadioClose, NS_BTH,
    SO_BTH_AUTHENTICATE, SO_BTH_ENCRYPT, SOCKADDR_BTH, SOL_RFCOMM,
};
use windows_sys::Win32::Foundation::{CloseHandle, HANDLE, SYSTEMTIME};
use windows_sys::Win32::Networking::WinSock::{
    CSADDR_INFO, INVALID_SOCKET, RNRSERVICE_DELETE, RNRSERVICE_REGISTER, SOCK_STREAM, SOCKADDR, SOCKET, SOCKET_ADDRESS,
    SOCKET_ERROR, SOL_SOCKET, SO_RCVTIMEO, SO_SNDTIMEO, WSADATA, WSAGetLastError, WSAQUERYSETW, WSASetServiceW,
    WSAStartup, accept, bind, closesocket, getsockname, listen, recv, send, setsockopt, socket,
};
use windows_sys::core::GUID;

const BT_PORT_ANY: u32 = u32::MAX;

fn startup() {
    static INIT: Once = Once::new();
    INIT.call_once(|| unsafe {
        let mut data: WSADATA = std::mem::zeroed();
        WSAStartup(0x0202, &mut data);
    });
}

fn last_error(what: &str) -> String {
    let code = unsafe { WSAGetLastError() };
    match code {
        10047 | 10050 | 10051 => "블루투스가 꺼져 있거나 이 PC에 블루투스가 없습니다.".into(),
        _ => format!("{what} 실패 (Winsock 오류 {code})"),
    }
}

fn service_guid() -> GUID {
    GUID::from_u128(u128::from_str_radix(&SERVICE_UUID.replace('-', ""), 16).expect("valid UUID"))
}

/// A Bluetooth radio is present and on.
pub fn radio_on() -> bool {
    unsafe {
        let params = BLUETOOTH_FIND_RADIO_PARAMS { dwSize: std::mem::size_of::<BLUETOOTH_FIND_RADIO_PARAMS>() as u32 };
        let mut radio: HANDLE = std::ptr::null_mut();
        let find = BluetoothFindFirstRadio(&params, &mut radio);
        if find.is_null() {
            return false;
        }
        CloseHandle(radio);
        BluetoothFindRadioClose(find);
        true
    }
}

/// The local time as `2026-12-09 1130`, for conflict copy names.
pub fn local_stamp() -> String {
    let mut t: SYSTEMTIME = unsafe { std::mem::zeroed() };
    unsafe { windows_sys::Win32::System::SystemInformation::GetLocalTime(&mut t) };
    format!("{:04}-{:02}-{:02} {:02}{:02}", t.wYear, t.wMonth, t.wDay, t.wHour, t.wMinute)
}

/// A listening socket with its SDP record; both go away on drop.
pub struct Listener {
    sock: SOCKET,
    addr: Box<SOCKADDR_BTH>,
    name: Vec<u16>,
    guid: Box<GUID>,
    csaddr: Box<CSADDR_INFO>,
}

// The raw pointers only point into the boxes this struct owns.
unsafe impl Send for Listener {}

impl Listener {
    pub fn bind() -> Result<Listener, String> {
        startup();
        unsafe {
            let sock = socket(AF_BTH as i32, SOCK_STREAM, BTHPROTO_RFCOMM as i32);
            if sock == INVALID_SOCKET {
                return Err(last_error("블루투스 소켓 만들기"));
            }
            let mut l = Listener {
                sock,
                addr: Box::new(SOCKADDR_BTH { addressFamily: AF_BTH, btAddr: 0, serviceClassId: std::mem::zeroed(), port: BT_PORT_ANY }),
                name: SERVICE_NAME.encode_utf16().chain(Some(0)).collect(),
                guid: Box::new(service_guid()),
                csaddr: Box::new(std::mem::zeroed()),
            };
            // Only authenticated (paired), encrypted links.
            let on: u32 = 1;
            for opt in [SO_BTH_AUTHENTICATE, SO_BTH_ENCRYPT] {
                setsockopt(sock, SOL_RFCOMM as i32, opt as i32, &on as *const u32 as *const u8, 4);
            }
            let len = std::mem::size_of::<SOCKADDR_BTH>() as i32;
            if bind(sock, &*l.addr as *const SOCKADDR_BTH as *const SOCKADDR, len) == SOCKET_ERROR {
                return Err(last_error("블루투스 채널 열기"));
            }
            let mut got = len;
            if getsockname(sock, &mut *l.addr as *mut SOCKADDR_BTH as *mut SOCKADDR, &mut got) == SOCKET_ERROR {
                return Err(last_error("블루투스 채널 확인"));
            }
            if listen(sock, 2) == SOCKET_ERROR {
                return Err(last_error("블루투스 연결 대기"));
            }
            *l.csaddr = CSADDR_INFO {
                LocalAddr: SOCKET_ADDRESS { lpSockaddr: &mut *l.addr as *mut SOCKADDR_BTH as *mut SOCKADDR, iSockaddrLength: len },
                RemoteAddr: SOCKET_ADDRESS { lpSockaddr: &mut *l.addr as *mut SOCKADDR_BTH as *mut SOCKADDR, iSockaddrLength: len },
                iSocketType: SOCK_STREAM,
                iProtocol: BTHPROTO_RFCOMM as i32,
            };
            if WSASetServiceW(&l.query_set(), RNRSERVICE_REGISTER, 0) == SOCKET_ERROR {
                return Err(last_error("블루투스 서비스 등록"));
            }
            Ok(l)
        }
    }

    fn query_set(&mut self) -> WSAQUERYSETW {
        let mut q: WSAQUERYSETW = unsafe { std::mem::zeroed() };
        q.dwSize = std::mem::size_of::<WSAQUERYSETW>() as u32;
        q.lpszServiceInstanceName = self.name.as_mut_ptr();
        q.lpServiceClassId = &mut *self.guid;
        q.dwNameSpace = NS_BTH;
        q.dwNumberOfCsAddrs = 1;
        q.lpcsaBuffer = &mut *self.csaddr;
        q
    }

    /// Wait for the next phone.
    pub fn accept(&self) -> Result<Stream, String> {
        let sock = unsafe { accept(self.sock, std::ptr::null_mut(), std::ptr::null_mut()) };
        if sock == INVALID_SOCKET {
            return Err(last_error("블루투스 연결 받기"));
        }
        let s = Stream { sock };
        s.set_timeout(Duration::from_secs(60));
        Ok(s)
    }
}

impl Drop for Listener {
    fn drop(&mut self) {
        unsafe {
            let q = self.query_set();
            WSASetServiceW(&q, RNRSERVICE_DELETE, 0);
            closesocket(self.sock);
        }
    }
}

/// One connected phone.
pub struct Stream {
    sock: SOCKET,
}

impl Stream {
    fn set_timeout(&self, d: Duration) {
        let ms = d.as_millis() as u32;
        for opt in [SO_RCVTIMEO, SO_SNDTIMEO] {
            unsafe { setsockopt(self.sock, SOL_SOCKET, opt, &ms as *const u32 as *const u8, 4) };
        }
    }
}

fn io_error() -> io::Error {
    let code = unsafe { WSAGetLastError() };
    match code {
        10060 => io::Error::new(io::ErrorKind::TimedOut, "timed out"),
        10053 | 10054 => io::Error::new(io::ErrorKind::ConnectionReset, "connection reset"),
        _ => io::Error::from_raw_os_error(code),
    }
}

impl Read for Stream {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let len = buf.len().min(i32::MAX as usize) as i32;
        let n = unsafe { recv(self.sock, buf.as_mut_ptr(), len, 0) };
        if n == SOCKET_ERROR { Err(io_error()) } else { Ok(n as usize) }
    }
}

impl Write for Stream {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        let len = buf.len().min(i32::MAX as usize) as i32;
        let n = unsafe { send(self.sock, buf.as_ptr(), len, 0) };
        if n == SOCKET_ERROR { Err(io_error()) } else { Ok(n as usize) }
    }

    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

impl Drop for Stream {
    fn drop(&mut self) {
        unsafe { closesocket(self.sock) };
    }
}
