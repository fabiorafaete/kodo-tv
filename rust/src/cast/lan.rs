//! Talks to the TV. TVs only speak plain HTTP, so this only speaks to addresses of the home network:
//! whatever a device answers, nothing goes to the internet.

use std::io::{self, BufRead, BufReader, Read, Write};
use std::net::{IpAddr, SocketAddr, TcpStream, ToSocketAddrs, UdpSocket};
use std::time::Duration;

const TIMEOUT: Duration = Duration::from_secs(5);
const MAX_BYTES: usize = 512 * 1024;
const MAX_LINE: u64 = 8 * 1024;

pub struct Answer {
    pub status: u16,
    pub body: String,
}

pub fn fail(why: &str) -> io::Error {
    io::Error::other(why.to_string())
}

fn resolve(url: &str) -> io::Result<(url::Url, SocketAddr)> {
    let u = url::Url::parse(url).map_err(|_| fail("strange address"))?;
    if u.scheme() != "http" {
        return Err(fail("strange address"));
    }
    let host = u.host_str().ok_or_else(|| fail("strange address"))?.to_string();
    let addr = (host.as_str(), u.port().unwrap_or(80)).to_socket_addrs()?.find(|a| a.is_ipv4()).ok_or_else(|| fail("no address"))?;
    Ok((u, addr))
}

pub fn address_towards(url: &str) -> io::Result<IpAddr> {
    let (_, addr) = resolve(url)?;
    let socket = UdpSocket::bind("0.0.0.0:0")?;
    socket.connect((addr.ip(), 9))?;
    Ok(socket.local_addr()?.ip())
}

pub fn is_at_home(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(a) => a.is_private() || a.is_link_local() || a.is_loopback(),
        IpAddr::V6(a) => a.to_ipv4_mapped().is_some_and(|a| is_at_home(IpAddr::V4(a))) || a.is_loopback(),
    }
}

pub fn send(method: &str, url: &str, headers: &[(&str, String)], body: &str, timeout: Option<Duration>) -> io::Result<Answer> {
    let (u, addr) = resolve(url)?;
    if !is_at_home(addr.ip()) {
        return Err(fail("not in the home network"));
    }
    let mut socket = TcpStream::connect_timeout(&addr, TIMEOUT)?;
    socket.set_read_timeout(Some(timeout.unwrap_or(TIMEOUT)))?;
    socket.set_write_timeout(Some(TIMEOUT))?;
    let query = u.query().map(|q| format!("?{q}")).unwrap_or_default();
    let mut ask = format!("{method} {}{query} HTTP/1.1\r\nHost: {addr}\r\nConnection: close\r\n", u.path());
    for (k, v) in headers {
        ask.push_str(&format!("{k}: {v}\r\n"));
    }
    if !body.is_empty() {
        ask.push_str(&format!("Content-Length: {}\r\n", body.len()));
    }
    ask.push_str("\r\n");
    ask.push_str(body);
    socket.write_all(ask.as_bytes())?;
    let mut input = BufReader::new(socket);
    let status = line(&mut input)?.split(' ').nth(1).and_then(|s| s.parse().ok()).ok_or_else(|| fail("strange answer"))?;
    let headers = headers_of(&mut input)?;
    let get = |name: &str| headers.iter().find(|(k, _)| k == name).map(|(_, v)| v.as_str());
    let data = if method == "HEAD" {
        Vec::new()
    } else if get("transfer-encoding").is_some_and(|v| v.eq_ignore_ascii_case("chunked")) {
        chunked(&mut input)?
    } else {
        whole(&mut input, get("content-length").and_then(|v| v.parse().ok()))?
    };
    Ok(Answer { status, body: String::from_utf8_lossy(&data).into_owned() })
}

pub fn line(input: &mut impl BufRead) -> io::Result<String> {
    let mut out = Vec::new();
    input.by_ref().take(MAX_LINE).read_until(b'\n', &mut out)?;
    if out.len() as u64 >= MAX_LINE {
        return Err(fail("line too long"));
    }
    Ok(String::from_utf8_lossy(&out).trim_end_matches(['\r', '\n']).to_string())
}

pub fn headers_of(input: &mut impl BufRead) -> io::Result<Vec<(String, String)>> {
    let mut all = Vec::new();
    loop {
        let l = line(input)?;
        if l.is_empty() || all.len() > 100 {
            return Ok(all);
        }
        let (k, v) = l.split_once(':').unwrap_or((&l, ""));
        all.push((k.trim().to_lowercase(), v.trim().to_string()));
    }
}

fn chunked(input: &mut impl BufRead) -> io::Result<Vec<u8>> {
    let mut out = Vec::new();
    loop {
        let l = line(input)?;
        let size = usize::from_str_radix(l.split(';').next().unwrap_or("").trim(), 16).map_err(|_| fail("strange piece"))?;
        if size == 0 {
            return Ok(out);
        }
        if size > MAX_BYTES || out.len() + size > MAX_BYTES {
            return Err(fail("answer too long"));
        }
        out.extend(whole(input, Some(size))?);
        line(input)?;
    }
}

fn whole(input: &mut impl BufRead, size: Option<usize>) -> io::Result<Vec<u8>> {
    if size.is_some_and(|s| s > MAX_BYTES) {
        return Err(fail("answer too long"));
    }
    let mut out = Vec::new();
    input.by_ref().take(size.unwrap_or(MAX_BYTES + 1) as u64).read_to_end(&mut out)?;
    match size {
        Some(s) if out.len() < s => Err(fail("answer cut")),
        None if out.len() > MAX_BYTES => Err(fail("answer too long")),
        _ => Ok(out),
    }
}

pub fn xml_text<'a>(xml: &'a str, tag: &str) -> &'a str {
    xml_at(xml, tag, 0).map(|(a, b, _)| xml[a..b].trim()).unwrap_or("")
}

pub fn xml_all<'a>(xml: &'a str, tag: &str) -> Vec<&'a str> {
    let mut all = Vec::new();
    let mut from = 0;
    while let Some((a, b, end)) = xml_at(xml, tag, from) {
        all.push(&xml[a..b]);
        from = end;
    }
    all
}

fn xml_at(xml: &str, tag: &str, from: usize) -> Option<(usize, usize, usize)> {
    let named = |inside: &str| {
        let name = inside.split(|c: char| c.is_whitespace() || c == '/').next().unwrap_or("");
        name.rsplit(':').next() == Some(tag)
    };
    let mut at = from;
    let mut start = None;
    while let Some(open) = xml[at..].find('<').map(|i| i + at) {
        let close = xml[open..].find('>')? + open;
        let inside = &xml[open + 1..close];
        match start {
            None if !inside.starts_with('/') && !inside.ends_with('/') && named(inside) => start = Some(close + 1),
            Some(s) if inside.strip_prefix('/').is_some_and(named) => return Some((s, open, close + 1)),
            _ => {}
        }
        at = close + 1;
    }
    None
}

pub fn xml_escape(text: &str) -> String {
    let clean: String = text.chars().filter(|c| *c >= ' ').collect();
    clean.replace('&', "&amp;").replace('<', "&lt;").replace('>', "&gt;").replace('"', "&quot;")
}

pub fn xml_unescape(text: &str) -> String {
    text.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&")
}

pub fn time_text(ms: i64) -> String {
    let s = ms.max(0) / 1000;
    format!("{}:{:02}:{:02}", s / 3600, s / 60 % 60, s % 60)
}

pub fn time_ms(text: &str) -> i64 {
    let parts: Option<Vec<i64>> = text.trim().split('.').next().unwrap_or("").split(':').map(|p| p.parse().ok()).collect();
    match parts.as_deref() {
        Some([h, m, s]) => (h * 3600 + m * 60 + s) * 1000,
        _ => 0,
    }
}
