use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};

fn is_alibaba_metadata_ipv4(v4: Ipv4Addr) -> bool {
    v4.octets() == [100, 100, 100, 200]
}

fn is_ipv4_always_blocked(v4: Ipv4Addr) -> bool {
    let a = v4.octets()[0];
    a == 0
        || v4.is_link_local()
        || is_alibaba_metadata_ipv4(v4)
        || v4.is_broadcast()
        || v4.is_multicast()
        || v4.is_documentation()
        || a >= 240
}

fn is_ipv4_non_zero_restricted(v4: Ipv4Addr) -> bool {
    let a = v4.octets()[0];
    v4.is_loopback()
        || v4.is_link_local()
        || is_alibaba_metadata_ipv4(v4)
        || v4.is_broadcast()
        || v4.is_multicast()
        || v4.is_documentation()
        || a >= 240
}

/// Extract embedded IPv4 candidates from RFC 8215 / RFC 6052 §2.2 Local-Use NAT64 (`64:ff9b:1::/48`)
/// across all valid prefix lengths (`/96` incl. non-zero subnets, `/48`, `/56`, `/64`) and return
/// the first candidate that lands in a restricted range (loopback, `0.0.0.0/8`, link-local,
/// multicast, broadcast, or `240.0.0.0/4` reserved) without false-flagging benign addresses whose
/// inner zero bytes or trailing octet overlap another prefix length's layout.
fn extract_restricted_local_nat64_ipv4(bytes: [u8; 16]) -> Option<Ipv4Addr> {
    let is_restricted = |v4: Ipv4Addr| v4.is_loopback() || is_ipv4_always_blocked(v4);

    // 1. Zero-subnet `/96` (`64:ff9b:1::a.b.c.d`): unambiguous `/96` encoding.
    let zero_upper = bytes[6..12].iter().all(|&b| b == 0);
    if zero_upper {
        let v4 = Ipv4Addr::new(bytes[12], bytes[13], bytes[14], bytes[15]);
        return is_restricted(v4).then_some(v4);
    }

    // 2. Non-zero subnet `/96`: only unambiguous when bytes[13..16] has a non-zero byte
    // (cannot be `/48`, `/56`, or `/64` which require bytes[13..16] == 0 per RFC 6052 §2.2),
    // OR when bytes[8] != 0 (cannot be `/48`, `/56`, or `/64`) and bytes[12..16] != 0.
    let tail_low3_nonzero = (bytes[13] | bytes[14] | bytes[15]) != 0;
    let tail_all4_nonzero = tail_low3_nonzero || bytes[12] != 0;
    if tail_low3_nonzero || (bytes[8] != 0 && tail_all4_nonzero) {
        let v4 = Ipv4Addr::new(bytes[12], bytes[13], bytes[14], bytes[15]);
        if is_restricted(v4) {
            return Some(v4);
        }
    }

    // RFC 6052 §2.2 requires reserved byte 8 (`u`) to be 0 for `/48`, `/56`, and `/64` formats.
    if bytes[8] == 0 {
        let matches_48 = bytes[11] == 0
            && bytes[12] == 0
            && bytes[13] == 0
            && bytes[14] == 0
            && bytes[15] == 0
            && (bytes[6] | bytes[7] | bytes[9] | bytes[10]) != 0;
        let matches_56 = bytes[12] == 0
            && bytes[13] == 0
            && bytes[14] == 0
            && bytes[15] == 0
            && (bytes[7] | bytes[9] | bytes[10] | bytes[11]) != 0;
        let matches_64 = bytes[13] == 0
            && bytes[14] == 0
            && bytes[15] == 0
            && (bytes[9] | bytes[10] | bytes[11] | bytes[12]) != 0;

        // 3. `/48`: bytes[6..8] + bytes[9..11], suffix bytes[11..16] == 0.
        if matches_48 {
            let v4 = Ipv4Addr::new(bytes[6], bytes[7], bytes[9], bytes[10]);
            if is_restricted(v4) {
                return Some(v4);
            }
        }
        // 4. `/56`: byte[7] + bytes[9..12], suffix bytes[12..16] == 0.
        if matches_56 {
            let v4 = Ipv4Addr::new(bytes[7], bytes[9], bytes[10], bytes[11]);
            // Only flag `0.0.0.0/8` when the address is not already a `/48` layout carrying a non-zero first octet.
            if is_ipv4_non_zero_restricted(v4) || (!matches_48 && v4.octets()[0] == 0) {
                return Some(v4);
            }
        }
        // 5. `/64`: bits 72..103 = bytes[9..13], suffix bytes[13..16] == 0.
        if matches_64 {
            let v4 = Ipv4Addr::new(bytes[9], bytes[10], bytes[11], bytes[12]);
            if is_ipv4_non_zero_restricted(v4)
                || (!matches_48 && !matches_56 && v4.octets()[0] == 0)
            {
                return Some(v4);
            }
        }
    }

    None
}

/// Canonicalize mapped/NAT64 IP representations so SSRF and TUN checks cannot be bypassed by
/// IPv4-mapped (`::ffff:0:0/96`), IPv4-compatible (`::/96`), RFC 6052 (`64:ff9b::/96`), or
/// RFC 8215 (`64:ff9b:1::/48`) encodings.
pub fn canonicalize_ip_addr(ip: IpAddr) -> IpAddr {
    match ip {
        IpAddr::V4(v4) => IpAddr::V4(v4),
        IpAddr::V6(v6) => {
            if let Some(mapped) = v6.to_ipv4_mapped() {
                return IpAddr::V4(mapped);
            }
            let seg = v6.segments();
            // Deprecated IPv4-compatible IPv6 `::a.b.c.d` (excluding `::` and `::1`).
            if seg[0] == 0
                && seg[1] == 0
                && seg[2] == 0
                && seg[3] == 0
                && seg[4] == 0
                && seg[5] == 0
                && !(seg[6] == 0 && (seg[7] == 0 || seg[7] == 1))
            {
                return IpAddr::V4(Ipv4Addr::new(
                    (seg[6] >> 8) as u8,
                    (seg[6] & 0xff) as u8,
                    (seg[7] >> 8) as u8,
                    (seg[7] & 0xff) as u8,
                ));
            }
            // RFC 6052 Well-Known NAT64 prefix `64:ff9b::/96`.
            if seg[0] == 0x0064
                && seg[1] == 0xff9b
                && seg[2] == 0
                && seg[3] == 0
                && seg[4] == 0
                && seg[5] == 0
            {
                return IpAddr::V4(Ipv4Addr::new(
                    (seg[6] >> 8) as u8,
                    (seg[6] & 0xff) as u8,
                    (seg[7] >> 8) as u8,
                    (seg[7] & 0xff) as u8,
                ));
            }
            // RFC 8215 / RFC 6052 §2.2 Local-Use NAT64 prefix `64:ff9b:1::/48`.
            if seg[0] == 0x0064 && seg[1] == 0xff9b && seg[2] == 0x0001 {
                if let Some(restricted) = extract_restricted_local_nat64_ipv4(v6.octets()) {
                    return IpAddr::V4(restricted);
                }
            }
            IpAddr::V6(v6)
        }
    }
}

/// RFC 2544 Benchmarking range `198.18.0.0/15`: canonical Fake-IPv4 pool used by
/// Clash Mi / Mihomo, Surge, Stash, Shadowrocket, and Quantumult X TUN adapters.
pub fn is_tun_fake_ip_v4(ip: IpAddr) -> bool {
    match canonicalize_ip_addr(ip) {
        IpAddr::V4(v4) => {
            let [a, b, _, _] = v4.octets();
            a == 198 && (b == 18 || b == 19)
        }
        IpAddr::V6(_) => false,
    }
}

/// Known Mihomo / Clash Mi IPv6 Fake-IP pools that never collide with RFC 4193 local LAN ULA (`fd00::/8`):
/// - `fc00::/8`: RFC 4193 `L=0` globally unassigned block (Mihomo/Clash Mi default `fake-ip-range6: fc00::/18`);
/// - `fdfe:dcba:9876::/48`: Mihomo / Clash.Meta hardcoded default TUN & Fake-IPv6 prefix.
pub fn is_known_tun_fake_ip_v6(ip: IpAddr) -> bool {
    match canonicalize_ip_addr(ip) {
        IpAddr::V6(v6) => {
            let seg = v6.segments();
            (seg[0] & 0xff00) == 0xfc00
                || (seg[0] == 0xfdfe && seg[1] == 0xdcba && seg[2] == 0x9876)
        }
        IpAddr::V4(_) => false,
    }
}

pub fn is_ipv6_ula(ip: IpAddr) -> bool {
    match canonicalize_ip_addr(ip) {
        IpAddr::V6(v6) => (v6.segments()[0] & 0xfe00) == 0xfc00,
        IpAddr::V4(_) => false,
    }
}

pub fn is_unspecified_ip(ip: IpAddr) -> bool {
    match canonicalize_ip_addr(ip) {
        IpAddr::V4(v4) => v4.is_unspecified() || v4 == Ipv4Addr::new(0, 0, 0, 0),
        IpAddr::V6(v6) => v6.is_unspecified() || v6 == Ipv6Addr::UNSPECIFIED,
    }
}

pub fn is_link_local_ip(ip: IpAddr) -> bool {
    match canonicalize_ip_addr(ip) {
        IpAddr::V4(v4) => v4.is_link_local(),
        IpAddr::V6(v6) => (v6.segments()[0] & 0xffc0) == 0xfe80,
    }
}

pub fn is_loopback_ip(ip: IpAddr) -> bool {
    match canonicalize_ip_addr(ip) {
        IpAddr::V4(v4) => v4.is_loopback(),
        IpAddr::V6(v6) => v6.is_loopback(),
    }
}

pub fn is_private_lan_ip(ip: IpAddr) -> bool {
    match canonicalize_ip_addr(ip) {
        IpAddr::V4(v4) => {
            let [a, b, _, _] = v4.octets();
            !is_alibaba_metadata_ipv4(v4)
                && (v4.is_private() || (a == 100 && (64..=127).contains(&b)))
        }
        IpAddr::V6(v6) => {
            let seg = v6.segments();
            (seg[0] & 0xfe00) == 0xfc00
                || (seg[0] == 0x0064 && seg[1] == 0xff9b && seg[2] == 0x0001)
        }
    }
}

pub fn is_always_blocked_cross_origin_ip(ip: IpAddr) -> bool {
    match canonicalize_ip_addr(ip) {
        IpAddr::V4(v4) => is_ipv4_always_blocked(v4),
        IpAddr::V6(v6) => {
            v6.is_unspecified()
                || v6.is_multicast()
                || (v6.segments()[0] & 0xffc0) == 0xfe80
                || v6 == Ipv6Addr::UNSPECIFIED
        }
    }
}

/// Static, zero-PII diagnostic message classifying which restricted IP category caused a
/// cross-origin DNS block. Never includes any literal IP address bytes.
pub fn blocked_cross_origin_dns_message(ip: IpAddr) -> &'static str {
    match canonicalize_ip_addr(ip) {
        IpAddr::V4(v4) => {
            let [a, b, _, _] = v4.octets();
            if v4.is_loopback() {
                "blocked cross-origin DNS resolution to restricted IP range (loopback)"
            } else if a == 0 {
                "blocked cross-origin DNS resolution to restricted IP range (unspecified)"
            } else if v4.is_link_local() {
                "blocked cross-origin DNS resolution to restricted IP range (link-local)"
            } else if v4.is_broadcast() || v4.is_multicast() {
                "blocked cross-origin DNS resolution to restricted IP range (multicast)"
            } else if a >= 240 {
                "blocked cross-origin DNS resolution to restricted IP range (reserved-v4)"
            } else if v4.is_documentation() {
                "blocked cross-origin DNS resolution to restricted IP range (documentation)"
            } else if a == 10 {
                "blocked cross-origin DNS resolution to restricted IP range (private-10)"
            } else if a == 172 && (16..=31).contains(&b) {
                "blocked cross-origin DNS resolution to restricted IP range (private-172)"
            } else if a == 192 && b == 168 {
                "blocked cross-origin DNS resolution to restricted IP range (private-192.168)"
            } else if a == 100 && (64..=127).contains(&b) {
                "blocked cross-origin DNS resolution to restricted IP range (cgnat-100.64)"
            } else {
                "blocked cross-origin DNS resolution to restricted IP range (other-v4)"
            }
        }
        IpAddr::V6(v6) => {
            let seg = v6.segments();
            if v6.is_loopback() {
                "blocked cross-origin DNS resolution to restricted IP range (loopback-v6)"
            } else if v6.is_unspecified() {
                "blocked cross-origin DNS resolution to restricted IP range (unspecified-v6)"
            } else if (seg[0] & 0xffc0) == 0xfe80 {
                "blocked cross-origin DNS resolution to restricted IP range (link-local-v6)"
            } else if v6.is_multicast() {
                "blocked cross-origin DNS resolution to restricted IP range (multicast-v6)"
            } else if (seg[0] & 0xfe00) == 0xfc00 {
                "blocked cross-origin DNS resolution to restricted IP range (ula-v6)"
            } else if seg[0] == 0x0064 && seg[1] == 0xff9b && seg[2] == 0x0001 {
                "blocked cross-origin DNS resolution to restricted IP range (nat64-local)"
            } else {
                "blocked cross-origin DNS resolution to restricted IP range (other-v6)"
            }
        }
    }
}

/// Sanitize OS DNS lookup results under VPN/TUN proxies (e.g. Clash Mi / Mihomo, Surge, Stash,
/// Shadowrocket, Sing-box):
/// 1. When unspecified placeholder records (`::` or `0.0.0.0`, returned by DNS filters that block
///    AAAA queries) appear alongside real/Fake-IP addresses, drop the placeholder records.
///    If *all* records are unspecified, preserve them so the caller fails closed.
/// 2. When RFC 2544 Fake-IPv4 (`198.18.0.0/15`) is present alongside `fc00::/7` ULA IPv6, drop
///    the ULA IPv6 entries so connections use IPv4 Fake-IP cleanly without IPv6 node timeouts.
/// 3. When any IPv4 address is present alongside known Mihomo Fake-IPv6 (`fc00::/8` or
///    `fdfe:dcba:9876::/48`) — or, when `allow_runtime_vpn_tun` is enabled on Apple platforms,
///    an IPv6 ULA actively routed into a safe `utun*` interface — drop those Fake-IPv6 entries
///    and prefer the IPv4 record.
///
/// Security invariant: NEVER drops loopback (`127/8`, `::1`), link-local (`169.254/16`, `fe80::/10`),
/// or RFC1918 LAN records (`192.168/16`, `10/8`, `172.16/12`), so mixed public + LAN DNS rebinding
/// continues to fail closed.
pub fn sanitize_tun_dns_addrs(
    mut addrs: Vec<SocketAddr>,
    allow_runtime_vpn_tun: bool,
) -> Vec<SocketAddr> {
    if addrs.iter().any(|sa| !is_unspecified_ip(sa.ip())) {
        addrs.retain(|sa| !is_unspecified_ip(sa.ip()));
    }

    let has_fake_v4 = addrs.iter().any(|sa| is_tun_fake_ip_v4(sa.ip()));
    if has_fake_v4 && addrs.iter().any(|sa| is_ipv6_ula(sa.ip())) {
        addrs.retain(|sa| !is_ipv6_ula(sa.ip()));
        return addrs;
    }

    let has_any_v4 = addrs
        .iter()
        .any(|sa| matches!(canonicalize_ip_addr(sa.ip()), IpAddr::V4(_)));
    if has_any_v4 {
        let filtered: Vec<SocketAddr> = addrs
            .iter()
            .copied()
            .filter(|sa| {
                let ip = sa.ip();
                if is_known_tun_fake_ip_v6(ip) {
                    return false;
                }
                if allow_runtime_vpn_tun && is_ipv6_ula(ip) && is_active_apple_utun_vpn_ip(ip) {
                    return false;
                }
                true
            })
            .collect();
        if !filtered.is_empty() {
            addrs = filtered;
        }
    }

    addrs
}

/// Snapshot of an active OS network interface address and subnet prefix length.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct InterfaceAddrNet {
    pub if_name: String,
    pub addr: IpAddr,
    pub prefix_len: u8,
}

/// Returns `true` for Apple VPN packet-tunnel interfaces (`utun<N>`, `ipsec<N>`).
pub fn is_apple_vpn_tun_iface(if_name: &str) -> bool {
    for prefix in ["utun", "ipsec"] {
        if let Some(rest) = if_name.strip_prefix(prefix) {
            if !rest.is_empty() && rest.bytes().all(|b| b.is_ascii_digit()) {
                return true;
            }
        }
    }
    false
}

pub fn ip_in_subnet(ip: IpAddr, net: IpAddr, prefix_len: u8) -> bool {
    match (canonicalize_ip_addr(ip), canonicalize_ip_addr(net)) {
        (IpAddr::V4(ip4), IpAddr::V4(net4)) => {
            if prefix_len == 0 {
                return false;
            }
            let bits = prefix_len.min(32);
            let mask = !0u32 << (32 - bits);
            (u32::from_be_bytes(ip4.octets()) & mask) == (u32::from_be_bytes(net4.octets()) & mask)
        }
        (IpAddr::V6(ip6), IpAddr::V6(net6)) => {
            if prefix_len == 0 {
                return false;
            }
            let bits = prefix_len.min(128);
            let mask = !0u128 << (128 - bits);
            (u128::from_be_bytes(ip6.octets()) & mask)
                == (u128::from_be_bytes(net6.octets()) & mask)
        }
        _ => false,
    }
}

fn is_rfc1918_192_168(ip: IpAddr) -> bool {
    matches!(canonicalize_ip_addr(ip), IpAddr::V4(v4) if {
        let [a, b, _, _] = v4.octets();
        a == 192 && b == 168
    })
}

/// Returns `true` when `ip` falls inside any active non-TUN physical/local interface's
/// directly connected subnet (e.g. Wi-Fi `en0` `192.168.1.0/24` or enterprise `en0` `10.10.0.0/16`).
pub fn is_ip_in_active_non_tun_subnet(ip: IpAddr, active_ifaces: &[InterfaceAddrNet]) -> bool {
    let canon = canonicalize_ip_addr(ip);
    active_ifaces.iter().any(|iface| {
        !is_apple_vpn_tun_iface(&iface.if_name)
            && iface.prefix_len > 0
            && ip_in_subnet(canon, iface.addr, iface.prefix_len)
    })
}

/// Pure, deterministic core decision function for Apple VPN TUN Fake-IP verification.
///
/// Returns `true` ONLY when ALL 4 security invariants hold simultaneously:
/// 1. `dest_ip` is NEVER loopback (`127/8`, `::1`), link-local/metadata (`169.254/16`, `fe80::/10`),
///    unspecified (`0.0.0.0`, `::`), multicast, broadcast, or documentation.
/// 2. `egress_src_ip` (selected by the OS kernel FIB via zero-packet UDP `connect`) matches an
///    active `IFF_UP` `utun*`/`ipsec*` VPN tunnel interface.
/// 3. `dest_ip` does NOT fall inside ANY active non-TUN interface (`en*`, `bridge*`, `lo*`, etc.)
///    directly connected subnet.
/// 4. Anti-VLAN-SSRF guard: `192.168.0.0/16` is NEVER allowed unless the matched `utun*` interface
///    itself carries an address inside `192.168.0.0/16` (and still does not overlap any `en*` LAN).
pub fn is_ip_routed_to_safe_apple_utun(
    dest_ip: IpAddr,
    egress_src_ip: IpAddr,
    active_ifaces: &[InterfaceAddrNet],
) -> bool {
    let dest = canonicalize_ip_addr(dest_ip);
    let src = canonicalize_ip_addr(egress_src_ip);

    if is_always_blocked_cross_origin_ip(dest) || is_loopback_ip(dest) {
        return false;
    }

    let Some(matched_tun) = active_ifaces.iter().find(|iface| {
        is_apple_vpn_tun_iface(&iface.if_name) && canonicalize_ip_addr(iface.addr) == src
    }) else {
        return false;
    };

    if is_ip_in_active_non_tun_subnet(dest, active_ifaces) {
        return false;
    }

    if is_rfc1918_192_168(dest) && !is_rfc1918_192_168(matched_tun.addr) {
        return false;
    }

    true
}

#[cfg(any(target_os = "ios", target_os = "macos"))]
mod apple_route_probe {
    use super::{
        canonicalize_ip_addr, is_always_blocked_cross_origin_ip, is_ip_in_active_non_tun_subnet,
        is_ip_routed_to_safe_apple_utun, is_loopback_ip, InterfaceAddrNet,
    };
    use std::ffi::CStr;
    use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr, UdpSocket};

    struct IfAddrsGuard(*mut libc::ifaddrs);
    impl Drop for IfAddrsGuard {
        fn drop(&mut self) {
            if !self.0.is_null() {
                unsafe { libc::freeifaddrs(self.0) };
            }
        }
    }

    unsafe fn extract_sockaddr_ip(sa: *const libc::sockaddr) -> Option<IpAddr> {
        if sa.is_null() {
            return None;
        }
        match (*sa).sa_family as i32 {
            libc::AF_INET => {
                let sin = &*(sa.cast::<libc::sockaddr_in>());
                let octets = sin.sin_addr.s_addr.to_ne_bytes();
                Some(IpAddr::V4(Ipv4Addr::from(octets)))
            }
            libc::AF_INET6 => {
                let sin6 = &*(sa.cast::<libc::sockaddr_in6>());
                let mut bytes = sin6.sin6_addr.s6_addr;
                // BSD/Apple encodes link-local scope ID into bytes [2..4]; normalize it out.
                if bytes[0] == 0xfe && (bytes[1] & 0xc0) == 0x80 {
                    bytes[2] = 0;
                    bytes[3] = 0;
                }
                Some(IpAddr::V6(Ipv6Addr::from(bytes)))
            }
            _ => None,
        }
    }

    fn mask_prefix_len(mask_ip: Option<IpAddr>, is_v4: bool) -> u8 {
        match mask_ip {
            Some(IpAddr::V4(v4)) if is_v4 => u32::from_be_bytes(v4.octets()).leading_ones() as u8,
            Some(IpAddr::V6(v6)) if !is_v4 => u128::from_be_bytes(v6.octets()).leading_ones() as u8,
            _ => {
                if is_v4 {
                    32
                } else {
                    128
                }
            }
        }
    }

    pub(super) fn enumerate_active_ifaces() -> Vec<InterfaceAddrNet> {
        let mut head: *mut libc::ifaddrs = std::ptr::null_mut();
        if unsafe { libc::getifaddrs(&mut head) } != 0 || head.is_null() {
            return Vec::new();
        }
        let _guard = IfAddrsGuard(head);
        let mut out = Vec::new();
        let mut cur = head;
        while !cur.is_null() {
            unsafe {
                let ifa = &*cur;
                let is_up = (ifa.ifa_flags & (libc::IFF_UP as u32)) != 0;
                if is_up && !ifa.ifa_name.is_null() && !ifa.ifa_addr.is_null() {
                    if let Ok(name) = CStr::from_ptr(ifa.ifa_name).to_str() {
                        if let Some(addr) = extract_sockaddr_ip(ifa.ifa_addr) {
                            let is_v4 = matches!(addr, IpAddr::V4(_));
                            let mask_ip = extract_sockaddr_ip(ifa.ifa_netmask);
                            let prefix_len = mask_prefix_len(mask_ip, is_v4);
                            out.push(InterfaceAddrNet {
                                if_name: name.to_string(),
                                addr,
                                prefix_len,
                            });
                        }
                    }
                }
                cur = ifa.ifa_next;
            }
        }
        out
    }

    /// Zero-packet kernel FIB egress interface source-IP lookup via unconnected UDP `connect()`.
    fn probe_kernel_egress_source_ip(dest: IpAddr) -> Option<IpAddr> {
        let bind_addr: SocketAddr = match dest {
            IpAddr::V4(_) => SocketAddr::new(IpAddr::V4(Ipv4Addr::UNSPECIFIED), 0),
            IpAddr::V6(_) => SocketAddr::new(IpAddr::V6(Ipv6Addr::UNSPECIFIED), 0),
        };
        let sock = UdpSocket::bind(bind_addr).ok()?;
        sock.connect(SocketAddr::new(dest, 443)).ok()?;
        sock.local_addr().ok().map(|a| a.ip())
    }

    pub(super) fn is_active_utun_vpn_ip(dest_ip: IpAddr) -> bool {
        let dest = canonicalize_ip_addr(dest_ip);
        if is_always_blocked_cross_origin_ip(dest) || is_loopback_ip(dest) {
            return false;
        }
        let Some(egress_src) = probe_kernel_egress_source_ip(dest) else {
            return false;
        };
        let ifaces = enumerate_active_ifaces();
        is_ip_routed_to_safe_apple_utun(dest, egress_src, &ifaces)
    }

    pub(super) fn is_in_active_non_tun_subnet(dest_ip: IpAddr) -> bool {
        let ifaces = enumerate_active_ifaces();
        is_ip_in_active_non_tun_subnet(dest_ip, &ifaces)
    }
}

/// Checks whether the Apple OS kernel currently routes `dest_ip` into an active `utun*`/`ipsec*`
/// VPN tunnel interface without overlapping any physical LAN (`en*`/`bridge*`) subnet and while
/// unconditionally blocking loopback/link-local/metadata ranges.
///
/// Always returns `false` on non-Apple targets.
pub fn is_active_apple_utun_vpn_ip(dest_ip: IpAddr) -> bool {
    #[cfg(any(target_os = "ios", target_os = "macos"))]
    {
        apple_route_probe::is_active_utun_vpn_ip(dest_ip)
    }
    #[cfg(not(any(target_os = "ios", target_os = "macos")))]
    {
        let _ = dest_ip;
        false
    }
}

/// Checks whether `dest_ip` falls inside an active Apple non-TUN physical/local interface subnet.
/// Always returns `false` on non-Apple targets.
pub fn is_in_active_apple_non_tun_subnet(dest_ip: IpAddr) -> bool {
    #[cfg(any(target_os = "ios", target_os = "macos"))]
    {
        apple_route_probe::is_in_active_non_tun_subnet(dest_ip)
    }
    #[cfg(not(any(target_os = "ios", target_os = "macos")))]
    {
        let _ = dest_ip;
        false
    }
}

/// Cross-origin DNS guard specifically when forwarding a hostname through an active OS system HTTP
/// proxy (e.g. Clash Mi / Surge / Shadowrocket `127.0.0.1:<port>`):
/// - Literal IP / `localhost` URLs have already been validated and blocked before reaching here.
/// - Local DNS under an active proxy may return standard Fake-IPs (`198.18/15`, `172.19/16`,
///   `100.64/10`, `fc00::/8`, `fdfe:dcba:9876::/48`), custom `utun*`-routed TUN IPs, or empty
///   DNS-sinkhole placeholders (`0.0.0.0`, `::`) that the trusted proxy itself will resolve remotely.
/// - Strictly blocks loopback (`127.0.0.0/8`, `::1`), cloud metadata / link-local (`169.254/16`,
///   `fe80::/10`), multicast/broadcast, any active physical `en*`/`bridge*` LAN subnet, and
///   unrouted RFC1918 LAN ranges (`10/8`, `172.16/12` outside `172.19/16`, `192.168/16`) so a
///   proxy `DIRECT` rule can never be abused for loopback or cross-VLAN SSRF.
pub fn is_system_proxied_dns_ip_blocked(
    ip: IpAddr,
    origin_allows_private_lan: bool,
    allow_runtime_iface_probe: bool,
) -> bool {
    let canon = canonicalize_ip_addr(ip);
    if is_link_local_ip(canon) {
        return true;
    }
    match canon {
        IpAddr::V4(v4)
            if v4.is_broadcast()
                || v4.is_multicast()
                || v4.is_documentation()
                || is_alibaba_metadata_ipv4(v4)
                || v4.octets()[0] >= 240
                || (v4.octets()[0] == 0 && v4 != Ipv4Addr::UNSPECIFIED) =>
        {
            return true;
        }
        IpAddr::V6(v6) if v6.is_multicast() => return true,
        _ => {}
    }
    if origin_allows_private_lan {
        return false;
    }
    if is_loopback_ip(canon) {
        return true;
    }
    if is_tun_fake_ip_v4(canon) || is_known_tun_fake_ip_v6(canon) || is_unspecified_ip(canon) {
        return false;
    }
    if let IpAddr::V4(v4) = canon {
        let [a, b, _, _] = v4.octets();
        // Common Clash Mi / Sing-box / Tailscale Fake-IP pools (172.19/16, 100.64/10) unless
        // explicitly colliding with an active physical non-tun LAN subnet.
        let is_known_proxy_pool = (a == 172 && b == 19) || (a == 100 && (64..=127).contains(&b));
        if is_known_proxy_pool {
            if allow_runtime_iface_probe && is_in_active_apple_non_tun_subnet(canon) {
                return true;
            }
            return false;
        }
    }
    if is_private_lan_ip(canon) {
        if allow_runtime_iface_probe && is_in_active_apple_non_tun_subnet(canon) {
            return true;
        }
        if allow_runtime_iface_probe && is_active_apple_utun_vpn_ip(canon) {
            return false;
        }
        return true;
    }
    false
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample_ifaces(tun_v4: &str, tun_v6: &str, en0_v4: &str) -> Vec<InterfaceAddrNet> {
        vec![
            InterfaceAddrNet {
                if_name: "lo0".to_string(),
                addr: "127.0.0.1".parse().unwrap(),
                prefix_len: 8,
            },
            InterfaceAddrNet {
                if_name: "en0".to_string(),
                addr: en0_v4.parse().unwrap(),
                prefix_len: 24,
            },
            InterfaceAddrNet {
                if_name: "utun4".to_string(),
                addr: tun_v4.parse().unwrap(),
                prefix_len: 30,
            },
            InterfaceAddrNet {
                if_name: "utun4".to_string(),
                addr: tun_v6.parse().unwrap(),
                prefix_len: 126,
            },
        ]
    }

    #[test]
    fn apple_utun_policy_allows_clash_mi_fake_ip_pools_and_blocks_lan_loopback_metadata() {
        let ifaces = sample_ifaces("172.19.0.1", "fdfe:dcba:9876::1", "192.168.1.50");

        // Clash Mi / Sing-box / Karing Fake-IPs routed via utun4 are allowed
        for fake in ["198.18.0.42", "172.19.0.42", "100.64.0.88", "10.8.0.42"] {
            assert!(
                is_ip_routed_to_safe_apple_utun(
                    fake.parse().unwrap(),
                    "172.19.0.1".parse().unwrap(),
                    &ifaces,
                ),
                "Expected TUN-routed Fake-IP {fake} via utun4 to be allowed"
            );
        }
        for fake_v6 in ["fc00::42", "fdfe:dcba:9876::42", "fd12:3456::42"] {
            assert!(
                is_ip_routed_to_safe_apple_utun(
                    fake_v6.parse().unwrap(),
                    "fdfe:dcba:9876::1".parse().unwrap(),
                    &ifaces,
                ),
                "Expected TUN-routed IPv6 Fake-IP {fake_v6} via utun4 to be allowed"
            );
        }

        // Security redlines: loopback, link-local/metadata, unspecified, physical en0 LAN,
        // and cross-VLAN 192.168.x.x MUST ALL FAIL CLOSED even if egress source claims utun4!
        for blocked in [
            "127.0.0.1",
            "169.254.169.254",
            "0.0.0.0",
            "192.168.1.1",  // directly on en0 /24
            "192.168.50.1", // cross-VLAN home router (utun4 is not 192.168.x.x)
            "::1",
            "fe80::1",
            "::",
        ] {
            let egress = if blocked.contains(':') {
                "fdfe:dcba:9876::1"
            } else {
                "172.19.0.1"
            };
            assert!(
                !is_ip_routed_to_safe_apple_utun(
                    blocked.parse().unwrap(),
                    egress.parse().unwrap(),
                    &ifaces,
                ),
                "Expected restricted/LAN IP {blocked} to remain strictly blocked"
            );
        }

        // If kernel routes via physical en0 instead of utun*, MUST fail closed!
        assert!(!is_ip_routed_to_safe_apple_utun(
            "172.19.0.42".parse().unwrap(),
            "192.168.1.50".parse().unwrap(),
            &ifaces,
        ));
    }

    #[test]
    fn apple_utun_policy_fails_closed_when_fake_ip_overlaps_physical_en0_subnet() {
        // Corporate Wi-Fi on en0 uses 10.10.0.0/16; even if global VPN routes 10.10.5.5 via utun4,
        // overlapping en0's physical subnet MUST fail closed!
        let ifaces = vec![
            InterfaceAddrNet {
                if_name: "en0".to_string(),
                addr: "10.10.1.50".parse().unwrap(),
                prefix_len: 16,
            },
            InterfaceAddrNet {
                if_name: "utun4".to_string(),
                addr: "172.19.0.1".parse().unwrap(),
                prefix_len: 30,
            },
        ];
        assert!(!is_ip_routed_to_safe_apple_utun(
            "10.10.5.5".parse().unwrap(),
            "172.19.0.1".parse().unwrap(),
            &ifaces,
        ));
        assert!(is_ip_routed_to_safe_apple_utun(
            "172.19.0.42".parse().unwrap(),
            "172.19.0.1".parse().unwrap(),
            &ifaces,
        ));
    }

    #[test]
    fn sanitize_tun_dns_addrs_strips_unspecified_and_known_fake_v6_without_hiding_lan_ssrf() {
        // 198.18.0.42 + :: (AAAA blocked placeholder) -> keeps 198.18.0.42
        let out = sanitize_tun_dns_addrs(
            vec![
                "198.18.0.42:443".parse().unwrap(),
                "[::]:443".parse().unwrap(),
            ],
            false,
        );
        assert_eq!(out, vec!["198.18.0.42:443".parse::<SocketAddr>().unwrap()]);

        // Only :: -> preserved so caller rejects it!
        let only_unspec = sanitize_tun_dns_addrs(vec!["[::]:443".parse().unwrap()], false);
        assert_eq!(only_unspec, vec!["[::]:443".parse::<SocketAddr>().unwrap()]);

        // Public IPv4 + Mihomo Fake-IPv6 (fc00::/8 or fdfe:dcba:9876::/48) -> drops Fake-IPv6
        let pub_plus_fake6 = sanitize_tun_dns_addrs(
            vec![
                "93.184.216.34:443".parse().unwrap(),
                "[fc00::42]:443".parse().unwrap(),
                "[fdfe:dcba:9876::42]:443".parse().unwrap(),
            ],
            false,
        );
        assert_eq!(
            pub_plus_fake6,
            vec!["93.184.216.34:443".parse::<SocketAddr>().unwrap()]
        );

        // Public IPv4 + real random RFC 4193 ULA (fd12::1) -> NOT stripped so SSRF check catches it!
        let pub_plus_real_ula = sanitize_tun_dns_addrs(
            vec![
                "93.184.216.34:443".parse().unwrap(),
                "[fd12:3456:789a::1]:443".parse().unwrap(),
            ],
            false,
        );
        assert_eq!(pub_plus_real_ula.len(), 2);

        // 198.18.0.42 + 192.168.1.1 -> NOT stripped so SSRF check catches it!
        let fake_plus_lan = sanitize_tun_dns_addrs(
            vec![
                "198.18.0.42:443".parse().unwrap(),
                "192.168.1.1:443".parse().unwrap(),
            ],
            false,
        );
        assert_eq!(fake_plus_lan.len(), 2);
    }

    #[test]
    fn rfc6052_nat64_all_prefixes_and_zero_slash_8_and_reserved_240_are_strictly_blocked() {
        // 0.0.0.0/8 (including 0.0.0.1, ::ffff:0.0.0.1, 64:ff9b::0.0.0.1) & 240.0.0.0/4 MUST stay blocked
        for blocked in [
            "0.0.0.1",
            "::ffff:0.0.0.1",
            "64:ff9b::0.0.0.1",
            "240.0.0.1",
            "255.255.255.255",
        ] {
            let ip: IpAddr = blocked.parse().unwrap();
            assert!(
                is_always_blocked_cross_origin_ip(ip),
                "Expected {blocked} to be always blocked"
            );
            assert!(
                is_system_proxied_dns_ip_blocked(ip, false, false),
                "Expected {blocked} to be blocked under system proxy"
            );
        }

        // `/48`: 64:ff9b:1:7f00:0000:0100:: embeds 127.0.0.1
        assert_eq!(
            canonicalize_ip_addr("64:ff9b:1:7f00:0000:0100::".parse().unwrap()),
            IpAddr::V4(Ipv4Addr::new(127, 0, 0, 1))
        );
        // `/48`: 64:ff9b:1:a9fe:00a9:fe00:: embeds 169.254.169.254
        assert_eq!(
            canonicalize_ip_addr("64:ff9b:1:a9fe:00a9:fe00::".parse().unwrap()),
            IpAddr::V4(Ipv4Addr::new(169, 254, 169, 254))
        );
        // `/48`: 64:ff9b:1:ffff:00ff:ff00:: embeds 255.255.255.255
        let nat64_bcast: IpAddr = "64:ff9b:1:ffff:00ff:ff00::".parse().unwrap();
        assert_eq!(
            canonicalize_ip_addr(nat64_bcast),
            IpAddr::V4(Ipv4Addr::new(255, 255, 255, 255))
        );
        assert!(is_always_blocked_cross_origin_ip(nat64_bcast));

        // `/56`: 64:ff9b:1:017f:0000:0001:: embeds 127.0.0.1 (byte[7]=0x7f, byte[8]=0x00, bytes[9..12]=00,00,01)
        assert_eq!(
            canonicalize_ip_addr("64:ff9b:1:017f:0000:0001::".parse().unwrap()),
            IpAddr::V4(Ipv4Addr::new(127, 0, 0, 1))
        );
        // `/64`: 64:ff9b:1:0001:00a9:fea9:fe00:: embeds 169.254.169.254 (byte[8]=0x00, bytes[9..13]=a9,fe,a9,fe)
        assert_eq!(
            canonicalize_ip_addr("64:ff9b:1:0001:00a9:fea9:fe00::".parse().unwrap()),
            IpAddr::V4(Ipv4Addr::new(169, 254, 169, 254))
        );
        // Non-zero subnet `/96`: 64:ff9b:1:1::127.0.0.1 & 64:ff9b:1:1::0.0.0.1
        assert_eq!(
            canonicalize_ip_addr("64:ff9b:1:1::7f00:1".parse().unwrap()),
            IpAddr::V4(Ipv4Addr::new(127, 0, 0, 1))
        );
        assert_eq!(
            canonicalize_ip_addr("64:ff9b:1:1::1".parse().unwrap()),
            IpAddr::V4(Ipv4Addr::new(0, 0, 0, 1))
        );

        // Legitimate public/LAN local-use NAT64 addresses MUST NOT be false-flagged as restricted IPv4
        for benign in [
            "64:ff9b:1:1::8.8.8.8",
            "64:ff9b:1:0808:0008:0800::",
            "64:ff9b:1::10.0.0.1",
            "64:ff9b:1:0001:000a:0000:0100::",
        ] {
            let ip: IpAddr = benign.parse().unwrap();
            assert!(
                !is_always_blocked_cross_origin_ip(ip) && !is_loopback_ip(ip),
                "Legitimate local NAT64 {benign} must not false-block"
            );
            assert!(is_private_lan_ip(ip));
        }
    }

    #[test]
    fn system_proxied_dns_guard_allows_fake_ip_and_sinkhole_while_blocking_loopback_metadata_and_unrouted_lan(
    ) {
        // Standard Fake-IPs & DNS sinkhole placeholders pass through to the user-trusted system HTTP proxy
        for allowed in [
            "198.18.0.42",
            "172.19.0.42",
            "100.64.0.88",
            "fc00::42",
            "fdfe:dcba:9876::42",
            "0.0.0.0",
            "::",
            "93.184.216.34",
        ] {
            assert!(
                !is_system_proxied_dns_ip_blocked(allowed.parse().unwrap(), false, false),
                "Expected {allowed} not to false-block trusted system HTTP proxy forwarding"
            );
        }

        // Loopback, cloud metadata, link-local, and unrouted RFC1918 LAN stay strictly blocked
        for blocked in [
            "127.0.0.1",
            "::1",
            "169.254.169.254",
            "100.100.100.200",
            "::ffff:100.100.100.200",
            "fe80::1",
            "192.168.1.1",
            "10.8.0.1",
            "172.16.0.5",
            "224.0.0.1",
        ] {
            assert!(
                is_system_proxied_dns_ip_blocked(blocked.parse().unwrap(), false, false),
                "Expected {blocked} to stay blocked even under system HTTP proxy"
            );
        }
        assert!(is_always_blocked_cross_origin_ip(
            "100.100.100.200".parse().unwrap()
        ));
        assert!(is_always_blocked_cross_origin_ip(
            "::ffff:100.100.100.200".parse().unwrap()
        ));
        assert!(!is_private_lan_ip("100.100.100.200".parse().unwrap()));
    }

    #[test]
    fn blocked_dns_diagnostic_messages_never_leak_literal_ip_bytes() {
        let samples = [
            ("127.0.0.1", "(loopback)"),
            ("169.254.169.254", "(link-local)"),
            ("0.0.0.0", "(unspecified)"),
            ("10.1.2.3", "(private-10)"),
            ("172.19.0.42", "(private-172)"),
            ("192.168.1.1", "(private-192.168)"),
            ("100.64.0.88", "(cgnat-100.64)"),
            ("::1", "(loopback-v6)"),
            ("::", "(unspecified-v6)"),
            ("fe80::1", "(link-local-v6)"),
            ("fd12:3456::1", "(ula-v6)"),
            ("64:ff9b:1::10.0.0.1", "(nat64-local)"),
            ("64:ff9b:1::1", "(unspecified)"),
            ("0.0.0.1", "(unspecified)"),
            ("240.0.0.1", "(reserved-v4)"),
        ];
        for (ip_str, expected_tag) in samples {
            let msg = blocked_cross_origin_dns_message(ip_str.parse().unwrap());
            assert!(msg.starts_with("blocked cross-origin DNS resolution to restricted IP range "));
            assert!(
                msg.ends_with(expected_tag),
                "unexpected msg for {ip_str}: {msg}"
            );
            assert!(
                !msg.contains(ip_str),
                "diagnostic must never leak IP {ip_str}"
            );
        }
    }
}
