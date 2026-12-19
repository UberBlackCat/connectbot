// Package tsbridge embeds a Tailscale node (tsnet) for ConnectBot.
//
// The app becomes its own node in the tailnet without using Android's
// VpnService; SSH connections to tailnet hosts are dialed through the
// userspace network stack. The API is shaped for gomobile bind.
package tsbridge

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/netip"
	"os"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"tailscale.com/ipn/ipnstate"
	"tailscale.com/net/netmon"
	"tailscale.com/net/tsaddr"
	"tailscale.com/tsnet"
)

// Platform is implemented on the Android side.
type Platform interface {
	// InterfacesJSON returns the device's network interfaces as JSON,
	// see parseInterfaces. Android denies net.Interfaces to apps.
	InterfacesJSON() (string, error)
	// Log receives backend log lines.
	Log(line string)
}

var (
	mu       sync.Mutex
	srv      *tsnet.Server
	startErr string

	// platform is read by loggers that run while mu is held.
	platform atomic.Pointer[Platform]
)

// Start brings up the node with state in stateDir. It returns immediately;
// progress (login URL, Running) is visible through StatusJSON. authKey is
// only used when the node has no stored identity yet.
func Start(stateDir, hostname, authKey string, p Platform) error {
	mu.Lock()
	defer mu.Unlock()
	if srv != nil {
		return nil
	}
	if err := os.MkdirAll(stateDir, 0o700); err != nil {
		return err
	}
	platform.Store(&p)
	netmon.RegisterInterfaceGetter(getInterfaces)
	log.SetOutput(logWriter{})
	log.SetFlags(0)

	s := &tsnet.Server{
		Dir:      stateDir,
		Hostname: hostname,
		AuthKey:  strings.TrimSpace(authKey),
		Logf:     func(format string, args ...any) { emit("backend: " + fmt.Sprintf(format, args...)) },
		UserLogf: func(format string, args ...any) { emit(fmt.Sprintf(format, args...)) },
	}
	startErr = ""
	if err := s.Start(); err != nil {
		startErr = err.Error()
		return err
	}
	srv = s
	return nil
}

// Stop shuts the node down. Its identity stays in stateDir.
func Stop() {
	mu.Lock()
	s := srv
	srv = nil
	mu.Unlock()
	if s != nil {
		_ = s.Close()
	}
}

// Logout removes the node's identity from the tailnet and stops it.
func Logout() error {
	s := current()
	if s == nil {
		return errors.New("not running")
	}
	lc, err := s.LocalClient()
	if err != nil {
		return err
	}
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	err = lc.Logout(ctx)
	Stop()
	return err
}

type peerJSON struct {
	Name    string   `json:"name"`
	DNSName string   `json:"dnsName"`
	OS      string   `json:"os"`
	IPs     []string `json:"ips"`
	Online  bool     `json:"online"`
}

type statusJSON struct {
	State   string     `json:"state"`
	AuthURL string     `json:"authUrl,omitempty"`
	Error   string     `json:"error,omitempty"`
	Self    *peerJSON  `json:"self,omitempty"`
	Tailnet string     `json:"tailnet,omitempty"`
	Peers   []peerJSON `json:"peers"`
}

// StatusJSON reports the node state. State is "Stopped" when Start was not
// called, otherwise the ipn backend state (NeedsLogin, Starting, Running, ...).
func StatusJSON() string {
	out := statusJSON{State: "Stopped", Peers: []peerJSON{}}
	s := current()
	if s == nil {
		mu.Lock()
		out.Error = startErr
		mu.Unlock()
		return encode(out)
	}
	st, err := status(s)
	if err != nil {
		out.State = "Starting"
		out.Error = err.Error()
		return encode(out)
	}
	out.State = st.BackendState
	out.AuthURL = st.AuthURL
	if st.CurrentTailnet != nil {
		out.Tailnet = st.CurrentTailnet.Name
	}
	if st.Self != nil {
		p := toPeer(st.Self)
		out.Self = &p
	}
	for _, ps := range st.Peer {
		out.Peers = append(out.Peers, toPeer(ps))
	}
	return encode(out)
}

// ShouldRoute reports whether host is reached through the tailnet: a
// Tailscale address, a MagicDNS name, or the short name of a peer.
func ShouldRoute(host string) bool {
	host = strings.TrimSuffix(strings.TrimSpace(strings.Trim(host, "[]")), ".")
	if host == "" {
		return false
	}
	if ip, err := netip.ParseAddr(host); err == nil {
		return tsaddr.IsTailscaleIP(ip.Unmap())
	}
	s := current()
	if s == nil {
		return strings.HasSuffix(strings.ToLower(host), ".ts.net")
	}
	st, err := status(s)
	if err != nil {
		return strings.HasSuffix(strings.ToLower(host), ".ts.net")
	}
	if st.CurrentTailnet != nil && st.CurrentTailnet.MagicDNSSuffix != "" &&
		strings.HasSuffix(strings.ToLower(host), "."+strings.ToLower(st.CurrentTailnet.MagicDNSSuffix)) {
		return true
	}
	for _, ps := range st.Peer {
		if matchesPeer(host, ps) {
			return true
		}
	}
	return false
}

// Conn is a TCP connection through the tailnet.
type Conn struct {
	c net.Conn
}

// Dial opens a TCP connection to host:port through the tailnet. It waits up
// to timeoutMillis for the node to reach Running.
func Dial(host string, port int, timeoutMillis int) (*Conn, error) {
	s := current()
	if s == nil {
		return nil, errors.New("Tailscale is not running")
	}
	if timeoutMillis <= 0 {
		timeoutMillis = 30000
	}
	ctx, cancel := context.WithTimeout(context.Background(), time.Duration(timeoutMillis)*time.Millisecond)
	defer cancel()
	target := resolvePeer(s, host)
	c, err := s.Dial(ctx, "tcp", net.JoinHostPort(target, strconv.Itoa(port)))
	if err != nil {
		return nil, err
	}
	return &Conn{c: c}, nil
}

// Read returns up to max bytes. An empty result means EOF.
func (c *Conn) Read(max int) ([]byte, error) {
	if max <= 0 {
		max = 32 * 1024
	}
	buf := make([]byte, max)
	n, err := c.c.Read(buf)
	if n > 0 {
		return buf[:n], nil
	}
	if errors.Is(err, io.EOF) {
		return []byte{}, nil
	}
	if err != nil {
		return nil, err
	}
	return []byte{}, nil
}

// Write writes all of b.
func (c *Conn) Write(b []byte) error {
	_, err := c.c.Write(b)
	return err
}

// Close closes the connection and unblocks a pending Read.
func (c *Conn) Close() error {
	return c.c.Close()
}

// RemoteAddr is the peer's tailnet address as "ip:port".
func (c *Conn) RemoteAddr() string {
	return c.c.RemoteAddr().String()
}

// LocalAddr is this node's tailnet address as "ip:port".
func (c *Conn) LocalAddr() string {
	return c.c.LocalAddr().String()
}

func current() *tsnet.Server {
	mu.Lock()
	defer mu.Unlock()
	return srv
}

func status(s *tsnet.Server) (*ipnstate.Status, error) {
	lc, err := s.LocalClient()
	if err != nil {
		return nil, err
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	return lc.Status(ctx)
}

// resolvePeer maps a peer's short or MagicDNS name to its first IPv4
// address, so dialing does not depend on the resolver of the host network.
func resolvePeer(s *tsnet.Server, host string) string {
	host = strings.TrimSuffix(strings.Trim(host, "[]"), ".")
	if _, err := netip.ParseAddr(host); err == nil {
		return host
	}
	st, err := status(s)
	if err != nil {
		return host
	}
	for _, ps := range st.Peer {
		if !matchesPeer(host, ps) {
			continue
		}
		for _, ip := range ps.TailscaleIPs {
			if ip.Is4() {
				return ip.String()
			}
		}
		if len(ps.TailscaleIPs) > 0 {
			return ps.TailscaleIPs[0].String()
		}
	}
	return host
}

func matchesPeer(host string, ps *ipnstate.PeerStatus) bool {
	h := strings.ToLower(host)
	dns := strings.ToLower(strings.TrimSuffix(ps.DNSName, "."))
	if dns != "" && (h == dns || h == strings.SplitN(dns, ".", 2)[0]) {
		return true
	}
	return ps.HostName != "" && h == strings.ToLower(ps.HostName)
}

func toPeer(ps *ipnstate.PeerStatus) peerJSON {
	p := peerJSON{
		Name:    ps.HostName,
		DNSName: strings.TrimSuffix(ps.DNSName, "."),
		OS:      ps.OS,
		Online:  ps.Online,
		IPs:     []string{},
	}
	if dns := p.DNSName; dns != "" {
		p.Name = strings.SplitN(dns, ".", 2)[0]
	}
	for _, ip := range ps.TailscaleIPs {
		p.IPs = append(p.IPs, ip.String())
	}
	return p
}

func encode(v any) string {
	b, err := json.Marshal(v)
	if err != nil {
		return `{"state":"Stopped","error":` + strconv.Quote(err.Error()) + `,"peers":[]}`
	}
	return string(b)
}

func emit(line string) {
	if p := platform.Load(); p != nil && *p != nil {
		(*p).Log(line)
	}
}

type logWriter struct{}

func (logWriter) Write(b []byte) (int, error) {
	emit(strings.TrimRight(string(b), "\n"))
	return len(b), nil
}
