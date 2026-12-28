// SPDX-FileCopyrightText: 2026 KDE Connect contributors
// SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL

//go:build android

package tailnetbridge

import (
	"errors"
	"net"
	"net/netip"
	"time"

	"tailscale.com/net/netmon"
)

// Android app UIDs cannot use netlink or /proc/net. Go's net.Interfaces
// therefore fails, which makes netmon (and tsnet) fail at startup. Register a
// small synthetic interface list, like Tailscale's androidbin feature does for
// terminal binaries. cgo builds cannot use that feature's init hook, so this
// bridge installs the equivalent fallback itself.
func init() {
	netmon.RegisterInterfaceGetter(androidInterfaces)
}

func androidInterfaces() ([]netmon.Interface, error) {
	var addrs []net.Addr
	v4, err4 := outboundIP("udp4", "8.8.8.8:53")
	v6, err6 := outboundIP("udp6", "[2001:4860:4860::8888]:53")
	if err4 == nil {
		addrs = append(addrs, &net.IPNet{IP: v4.AsSlice(), Mask: net.CIDRMask(32, 32)})
	}
	if err6 == nil {
		addrs = append(addrs, &net.IPNet{IP: v6.AsSlice(), Mask: net.CIDRMask(128, 128)})
	}
	if len(addrs) == 0 {
		return nil, errors.New("tailnet: no usable Android network interface yet")
	}
	return []netmon.Interface{{
		Interface: &net.Interface{
			MTU:   1500,
			Name:  "android",
			Flags: net.FlagUp | net.FlagRunning,
		},
		AltAddrs: addrs,
	}}, nil
}

// outboundIP asks the kernel for the source address of a route without sending
// any packets. This works within Android's app sandbox.
func outboundIP(network, addr string) (netip.Addr, error) {
	d := net.Dialer{Timeout: 2 * time.Second}
	c, err := d.Dial(network, addr)
	if err != nil {
		return netip.Addr{}, err
	}
	defer c.Close()
	ua, ok := c.LocalAddr().(*net.UDPAddr)
	if !ok {
		return netip.Addr{}, errors.New("tailnet: unexpected local address type")
	}
	ip, ok := netip.AddrFromSlice(ua.IP)
	if !ok {
		return netip.Addr{}, errors.New("tailnet: invalid local address")
	}
	ip = ip.Unmap()
	if ip.IsLoopback() || ip.IsUnspecified() {
		return netip.Addr{}, errors.New("tailnet: loopback-only network")
	}
	return ip, nil
}
