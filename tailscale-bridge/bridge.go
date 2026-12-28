// SPDX-FileCopyrightText: 2026 KDE Connect contributors
// SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL

// Package tailnetbridge embeds a Tailscale tsnet node in the KDE Connect
// process. It deliberately does not create an Android VpnService: KDE Connect
// only needs its own LAN transport to travel over the tailnet.
//
// The Android side opens an ordinary TCP connection to a loopback listener
// returned by OpenLocalProxy. That listener relays bytes to the requested
// tailnet peer. In the other direction, ForwardTCP listens on this node's
// tailnet address and hands connections to KDE Connect's normal LAN server.
package tailnetbridge

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"sync"
	"time"

	"tailscale.com/ipn"
	"tailscale.com/ipn/ipnstate"
	"tailscale.com/tsnet"
)

const (
	lanUDPPort        = 1716
	relayLoopbackIPv4 = "127.77.0.1"
	statusInterval    = 500 * time.Millisecond
)

var (
	hostnamePattern = regexp.MustCompile(`^[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?$`)
	authKeyPattern  = regexp.MustCompile(`tskey-[A-Za-z0-9_-]+`)
)

// Status is the JSON document returned by Bridge.StatusJSON.
type Status struct {
	State        string `json:"state"`
	Message      string `json:"message"`
	IP           string `json:"ip"`
	Hostname     string `json:"hostname"`
	SelfHostname string `json:"selfHostname,omitempty"`
}

// Bridge owns one in-process tsnet node. A Bridge is safe for concurrent use.
// gomobile creates a Java wrapper for this type.
type Bridge struct {
	mu           sync.RWMutex
	opMu         sync.Mutex
	server       *tsnet.Server
	cancel       context.CancelFunc
	state        string
	message      string
	ip           string
	hostname     string
	selfHostname string
	dir          string

	udpPackets chan []byte

	forwardMu       sync.Mutex
	forwardListener net.Listener
	forwardPort     int
}

// NewBridge creates a stopped bridge. It does not load or start the Tailscale
// backend until Start is called.
func NewBridge() *Bridge {
	return &Bridge{state: "disconnected", message: "Not connected"}
}

// Start (re)starts the tailnet node. authKey is only used for this login attempt
// and is not persisted by this package. Once the node has state on disk, an
// empty authKey reconnects using the saved node identity.
func (b *Bridge) Start(dataDir, hostname, authKey string) (retErr error) {
	defer func() {
		if r := recover(); r != nil {
			retErr = fmt.Errorf("tailnet startup panic: %v", r)
		}
	}()

	hostname = strings.TrimSpace(hostname)
	authKey = strings.TrimSpace(authKey)
	if dataDir == "" {
		return errors.New("tailnet data directory is empty")
	}
	if !hostnamePattern.MatchString(hostname) {
		return errors.New("device name must be 1-63 letters, digits or hyphens and cannot begin or end with a hyphen")
	}
	if authKey != "" && !strings.HasPrefix(authKey, "tskey-auth-") {
		return errors.New("auth key must start with tskey-auth-")
	}

	b.opMu.Lock()
	defer b.opMu.Unlock()

	b.stopLocked()

	dir := filepath.Join(dataDir, "tailnet")
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return fmt.Errorf("creating tailnet state directory: %w", err)
	}
	// Tailscale's log policy panics when neither TS_LOGS_DIR nor a usable
	// per-user cache directory exists. Android app processes have neither a
	// HOME nor an XDG cache dir by default, so point all of them at our
	// private files directory (the same setup the official Android client
	// performs). Without this, clicking Save kills the app with a Go panic.
	logsDir := filepath.Join(dir, "logs")
	cacheDir := filepath.Join(dir, "cache")
	configDir := filepath.Join(dir, "config")
	for _, d := range []string{logsDir, cacheDir, configDir} {
		if err := os.MkdirAll(d, 0o700); err != nil {
			return fmt.Errorf("creating Tailscale support directory: %w", err)
		}
	}
	_ = os.Setenv("TS_LOGS_DIR", logsDir)
	_ = os.Setenv("XDG_CACHE_HOME", cacheDir)
	_ = os.Setenv("XDG_CONFIG_HOME", configDir)
	_ = os.Setenv("HOME", dir)

	b.mu.Lock()
	b.state = "starting"
	b.message = "Connecting to tailnet"
	b.ip = ""
	b.hostname = hostname
	b.selfHostname = ""
	b.dir = dir
	b.mu.Unlock()

	ctx, cancel := context.WithCancel(context.Background())
	srv := &tsnet.Server{
		Dir:      dir,
		Hostname: hostname,
		AuthKey:  authKey,
		// Do not log Tailscale internals: verbose logs can include peer metadata
		// and make it too easy to accidentally expose an auth key or user data.
		Logf:     func(string, ...any) {},
		UserLogf: func(string, ...any) {},
	}
	// Start initialises the backend and starts connecting in the background.
	// A bad/expired auth key leaves the backend in NeedsLogin; status polling
	// below surfaces that as a retryable error.
	if err := srv.Start(); err != nil {
		cancel()
		message := sanitizeError(err, authKey)
		b.setFailure(message, authKey)
		return errors.New(message)
	}

	b.mu.Lock()
	b.server = srv
	b.cancel = cancel
	b.mu.Unlock()

	go b.run(ctx, srv, hostname, authKey)
	return nil
}

// Stop disconnects the node and releases its listeners.
func (b *Bridge) Stop() {
	b.opMu.Lock()
	defer b.opMu.Unlock()
	b.stopLocked()
}

func (b *Bridge) stopLocked() {
	forward := b.takeForwardListener()
	if forward != nil {
		_ = forward.Close()
	}

	b.mu.Lock()
	cancel := b.cancel
	srv := b.server
	b.cancel = nil
	b.server = nil
	b.state = "disconnected"
	b.message = "Not connected"
	b.ip = ""
	b.selfHostname = ""
	b.udpPackets = nil
	b.mu.Unlock()

	if cancel != nil {
		cancel()
	}
	if srv != nil {
		if err := srv.Close(); err != nil && !errors.Is(err, net.ErrClosed) {
			log.Printf("tailnet: close failed: %v", err)
		}
	}
}

func (b *Bridge) run(ctx context.Context, srv *tsnet.Server, hostname, authKey string) {
	defer func() {
		if r := recover(); r != nil {
			b.mu.Lock()
			if b.server == srv {
				b.state = "error"
				b.message = sanitizeError(fmt.Errorf("tailnet backend panic: %v", r), authKey)
				b.ip = ""
			}
			b.mu.Unlock()
		}
	}()

	// Listen for UDP identity packets addressed to this node on the LAN port.
	// KDE Connect's LAN protocol exchanges identities over UDP and then opens a
	// TCP connection back to the advertised tcpPort.
	udp := make(chan []byte, 64)
	b.mu.Lock()
	if b.server == srv {
		b.udpPackets = udp
	}
	b.mu.Unlock()

	lc, err := srv.LocalClient()
	if err != nil {
		b.setFailure(sanitizeError(fmt.Errorf("starting Tailscale local client: %w", err), authKey), authKey)
		return
	}

	hostnameApplied := false
	udpStarted := false
	ticker := time.NewTicker(statusInterval)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}

		statusCtx, cancel := context.WithTimeout(ctx, 4*time.Second)
		status, err := lc.Status(statusCtx)
		cancel()
		if err != nil {
			if ctx.Err() != nil {
				return
			}
			// Status can briefly fail while the backend is starting. Keep the
			// last state, but do not spam the UI with transient failures.
			continue
		}

		if status.BackendState == "Running" && !hostnameApplied {
			prefsCtx, prefsCancel := context.WithTimeout(ctx, 10*time.Second)
			_, editErr := lc.EditPrefs(prefsCtx, &ipn.MaskedPrefs{
				Prefs:       ipn.Prefs{Hostname: hostname},
				HostnameSet: true,
			})
			prefsCancel()
			if editErr == nil {
				hostnameApplied = true
			}
		}
		if status.BackendState == "Running" && !udpStarted && len(status.TailscaleIPs) > 0 {
			// tsnet.ListenPacket requires an explicit tailnet IP (unlike
			// Listen, it cannot use a wildcard). Wait for the node to get its
			// 100.x address, then listen for identity packets there.
			startedAny := false
			for _, addr := range status.TailscaleIPs {
				if !addr.IsValid() {
					continue
				}
				network := "udp4"
				if addr.Is6() {
					network = "udp6"
				}
				packetConn, listenErr := srv.ListenPacket(network, net.JoinHostPort(addr.String(), fmt.Sprintf("%d", lanUDPPort)))
				if listenErr != nil {
					log.Printf("tailnet: listening for UDP identity packets on %s failed: %v", addr, listenErr)
					continue
				}
				go b.readUDP(ctx, packetConn, udp)
				startedAny = true
			}
			// Outbound UDP and the TCP listener still work even if the UDP
			// listener could not be opened, so do not fail the connection. Retry
			// on the next tick if no listener was opened (the status can report
			// Running a moment before TailscaleIPs is populated).
			udpStarted = startedAny
		}

		b.applyStatus(srv, status, authKey)
	}
}

func (b *Bridge) readUDP(ctx context.Context, pc net.PacketConn, out chan<- []byte) {
	buf := make([]byte, 64<<10)
	for {
		n, addr, err := pc.ReadFrom(buf)
		if err != nil {
			return
		}
		if ctx.Err() != nil {
			return
		}
		udpAddr, ok := addr.(*net.UDPAddr)
		if !ok || udpAddr == nil {
			continue
		}
		data := make([]byte, n+len(udpAddr.IP.String())+24)
		header := fmt.Sprintf("%s %d\n", udpAddr.IP.String(), udpAddr.Port)
		copy(data, header)
		copy(data[len(header):], buf[:n])
		select {
		case out <- data[:len(header)+n]:
		default:
			// The Android side is not reading identity packets right now.
			// Dropping is preferable to blocking the Tailscale reader.
		}
	}
}

func (b *Bridge) applyStatus(srv *tsnet.Server, status *ipnstate.Status, authKey string) {
	state := status.BackendState
	ip := ""
	for _, candidate := range status.TailscaleIPs {
		if candidate.IsValid() {
			ip = candidate.String()
			if candidate.Is4() {
				break
			}
		}
	}
	selfHostname := ""
	if status.Self != nil {
		selfHostname = status.Self.HostName
	}
	message := statusMessage(state, authKey != "", status.AuthURL != "")
	if state == "Running" && ip == "" {
		state = "Starting"
		message = "Connected to control plane, waiting for a tailnet address"
	}

	b.mu.Lock()
	if b.server != srv {
		b.mu.Unlock()
		return
	}
	b.state = mapBackendState(state)
	b.message = message
	b.ip = ip
	b.selfHostname = selfHostname
	b.mu.Unlock()
}

func (b *Bridge) setFailure(message, authKey string) {
	b.mu.Lock()
	defer b.mu.Unlock()
	b.state = "error"
	b.message = sanitizeError(errors.New(message), authKey)
	b.ip = ""
}

func statusMessage(backendState string, hadAuthKey, hasAuthURL bool) string {
	switch backendState {
	case "Running":
		return "Connected to tailnet"
	case "Starting", "NoState":
		return "Connecting to tailnet"
	case "NeedsLogin":
		if hadAuthKey {
			return "Sign-in required. The auth key may be invalid, expired, or already used; save a new auth key to retry."
		}
		if hasAuthURL {
			return "Sign-in required. Enter a Tailscale auth key and save again."
		}
		return "Sign-in required. Enter a Tailscale auth key and save again."
	case "NeedsMachineAuth":
		return "Device approval is required in the Tailscale admin console."
	case "Stopped":
		return "Tailscale is stopped. Save the settings to reconnect."
	default:
		return "Connecting to tailnet"
	}
}

func mapBackendState(state string) string {
	switch state {
	case "Running":
		return "connected"
	case "Starting", "NoState":
		return "connecting"
	case "NeedsLogin":
		return "needs_login"
	case "NeedsMachineAuth":
		return "needs_machine_auth"
	case "Stopped":
		return "stopped"
	default:
		return "connecting"
	}
}

// StatusJSON returns a JSON snapshot. It never contains the auth key.
func (b *Bridge) StatusJSON() string {
	b.mu.RLock()
	status := Status{
		State:        b.state,
		Message:      b.message,
		IP:           b.ip,
		Hostname:     b.hostname,
		SelfHostname: b.selfHostname,
	}
	b.mu.RUnlock()
	data, err := json.Marshal(status)
	if err != nil {
		return `{"state":"error","message":"Could not encode Tailscale status"}`
	}
	return string(data)
}

// ForwardTCP listens on this node's tailnet address at localPort and relays
// accepted connections to KDE Connect's loopback TCP listener. A stable
// 127.77.0.1 source address lets LanLinkProvider recognise tailnet-relayed
// connections without treating arbitrary local apps as trusted transport.
func (b *Bridge) ForwardTCP(localPort int) error {
	if localPort < 1 || localPort > 65535 {
		return fmt.Errorf("invalid local TCP port %d", localPort)
	}

	b.opMu.Lock()
	defer b.opMu.Unlock()

	b.forwardMu.Lock()
	oldListener := b.forwardListener
	oldPort := b.forwardPort
	b.forwardMu.Unlock()
	if oldPort == localPort && oldListener != nil {
		return nil
	}
	if oldListener != nil {
		_ = oldListener.Close()
	}

	b.mu.RLock()
	srv := b.server
	b.mu.RUnlock()
	if srv == nil {
		return errors.New("tailnet is not started")
	}

	ln, err := srv.Listen("tcp", fmt.Sprintf(":%d", localPort))
	if err != nil {
		return fmt.Errorf("listening on tailnet TCP port %d: %w", localPort, err)
	}

	b.forwardMu.Lock()
	if b.forwardListener != nil && b.forwardListener != oldListener {
		_ = ln.Close()
		b.forwardMu.Unlock()
		return nil
	}
	b.forwardListener = ln
	b.forwardPort = localPort
	b.forwardMu.Unlock()

	go b.acceptForwarded(ln, localPort)
	return nil
}

func (b *Bridge) takeForwardListener() net.Listener {
	b.forwardMu.Lock()
	defer b.forwardMu.Unlock()
	ln := b.forwardListener
	b.forwardListener = nil
	b.forwardPort = 0
	return ln
}

func (b *Bridge) acceptForwarded(ln net.Listener, localPort int) {
	for {
		incoming, err := ln.Accept()
		if err != nil {
			return
		}
		go b.relayToLocal(incoming, localPort)
	}
}

func (b *Bridge) relayToLocal(incoming net.Conn, localPort int) {
	defer incoming.Close()
	dialer := net.Dialer{
		Timeout:   15 * time.Second,
		LocalAddr: &net.TCPAddr{IP: net.ParseIP(relayLoopbackIPv4)},
	}
	outgoing, err := dialer.Dial("tcp", fmt.Sprintf("127.0.0.1:%d", localPort))
	if err != nil {
		log.Printf("tailnet: forwarding to KDE Connect failed: %v", err)
		return
	}
	defer outgoing.Close()
	bridgeConnections(incoming, outgoing)
}

func bridgeConnections(a, b net.Conn) {
	done := make(chan struct{}, 2)
	go func() {
		_, _ = io.Copy(a, b)
		done <- struct{}{}
	}()
	go func() {
		_, _ = io.Copy(b, a)
		done <- struct{}{}
	}()
	<-done
	_ = a.Close()
	_ = b.Close()
	<-done
}

// OpenLocalProxy dials host:port over Tailscale and returns a loopback port.
// KDE Connect connects its ordinary Socket to that port; the accepted socket is
// spliced to the already-established tailnet TCP connection.
func (b *Bridge) OpenLocalProxy(host string, port int, timeoutMs int) (int, error) {
	host = strings.TrimSpace(host)
	if host == "" {
		return 0, errors.New("tailnet target host is empty")
	}
	if port < 1 || port > 65535 {
		return 0, fmt.Errorf("invalid tailnet target port %d", port)
	}
	if timeoutMs < 1000 {
		timeoutMs = 1000
	}
	if timeoutMs > 60000 {
		timeoutMs = 60000
	}

	b.mu.RLock()
	srv := b.server
	b.mu.RUnlock()
	if srv == nil {
		return 0, errors.New("tailnet is not started")
	}

	ctx, cancel := context.WithTimeout(context.Background(), time.Duration(timeoutMs)*time.Millisecond)
	defer cancel()
	remote, err := srv.Dial(ctx, "tcp", net.JoinHostPort(host, fmt.Sprintf("%d", port)))
	if err != nil {
		return 0, fmt.Errorf("dialing %s over tailnet: %w", host, err)
	}

	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		_ = remote.Close()
		return 0, fmt.Errorf("opening local tailnet proxy: %w", err)
	}
	deadline := time.Now().Add(20 * time.Second)
	if tcpLn, ok := ln.(*net.TCPListener); ok {
		_ = tcpLn.SetDeadline(deadline)
	}
	localPort := ln.Addr().(*net.TCPAddr).Port
	go func() {
		defer ln.Close()
		local, acceptErr := ln.Accept()
		if acceptErr != nil {
			_ = remote.Close()
			return
		}
		bridgeConnections(local, remote)
	}()
	return localPort, nil
}

// SendUDP sends one datagram over the tailnet. It is used for KDE Connect's
// UDP identity exchange with a peer on the tailnet.
func (b *Bridge) SendUDP(host string, port int, data []byte) error {
	host = strings.TrimSpace(host)
	if host == "" {
		return errors.New("tailnet UDP target host is empty")
	}
	if port < 1 || port > 65535 {
		return fmt.Errorf("invalid tailnet UDP port %d", port)
	}
	if len(data) == 0 {
		return errors.New("tailnet UDP packet is empty")
	}

	b.mu.RLock()
	srv := b.server
	b.mu.RUnlock()
	if srv == nil {
		return errors.New("tailnet is not started")
	}

	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	conn, err := srv.Dial(ctx, "udp", net.JoinHostPort(host, fmt.Sprintf("%d", port)))
	if err != nil {
		return fmt.Errorf("dialing %s over tailnet UDP: %w", host, err)
	}
	defer conn.Close()
	_ = conn.SetWriteDeadline(time.Now().Add(10 * time.Second))
	if _, err := conn.Write(data); err != nil {
		return fmt.Errorf("sending tailnet UDP packet: %w", err)
	}
	return nil
}

// PollUDP returns the next datagram received on the node's tailnet UDP port as
// "sourceIP sourcePort\n" followed by the raw payload. It returns nil when the
// timeout expires. The Android side parses the small header and feeds the
// payload into LanLinkProvider's existing UDP identity handler.
func (b *Bridge) PollUDP(timeoutMs int) []byte {
	if timeoutMs < 0 {
		timeoutMs = 0
	}
	if timeoutMs > 5000 {
		timeoutMs = 5000
	}
	b.mu.RLock()
	packets := b.udpPackets
	b.mu.RUnlock()
	if packets == nil {
		time.Sleep(time.Duration(timeoutMs) * time.Millisecond)
		return nil
	}
	if timeoutMs == 0 {
		select {
		case packet := <-packets:
			return packet
		default:
			return nil
		}
	}
	timer := time.NewTimer(time.Duration(timeoutMs) * time.Millisecond)
	defer timer.Stop()
	select {
	case packet := <-packets:
		return packet
	case <-timer.C:
		return nil
	}
}

// Probe reports whether a TCP connection to host:port succeeds over the
// tailnet. It backs the reachability indicator in the custom-device UI.
func (b *Bridge) Probe(host string, port int, timeoutMs int) bool {
	host = strings.TrimSpace(host)
	if host == "" || port < 1 || port > 65535 {
		return false
	}
	if timeoutMs < 500 || timeoutMs > 30000 {
		timeoutMs = 3000
	}
	b.mu.RLock()
	srv := b.server
	b.mu.RUnlock()
	if srv == nil {
		return false
	}
	ctx, cancel := context.WithTimeout(context.Background(), time.Duration(timeoutMs)*time.Millisecond)
	defer cancel()
	conn, err := srv.Dial(ctx, "tcp", net.JoinHostPort(host, fmt.Sprintf("%d", port)))
	if err != nil {
		return false
	}
	_ = conn.Close()
	return true
}

func sanitizeError(err error, authKey string) string {
	if err == nil {
		return ""
	}
	message := err.Error()
	if authKey != "" {
		if idx := strings.Index(message, authKey); idx >= 0 {
			message = message[:idx] + "[redacted]" + message[idx+len(authKey):]
		}
	}
	return authKeyPattern.ReplaceAllString(message, "[redacted]")
}
