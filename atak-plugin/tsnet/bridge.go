// Package tailnet is the Go half of the ATAK "TAK Onboard" plugin.
//
// It embeds a userspace Tailscale node (tsnet) that registers against our
// Headscale server. Nothing here touches Android's VpnService: the node lives
// entirely inside the plugin process, and ATAK reaches tailnet services through
// plain TCP port forwards on 127.0.0.1 that this package opens.
//
// The package is compiled with `gomobile bind`, which turns the exported
// functions and the Callback interface below into a Java/Kotlin API. gomobile
// only supports simple types (string, int, bool, error, []byte) and interfaces
// across the boundary, which is why the API is deliberately small and stringly.
package tailnet

import (
	"context"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/netip"
	"os"
	"sync"
	"time"

	"tailscale.com/envknob"
	"tailscale.com/ipn"
	"tailscale.com/logtail"
	"tailscale.com/net/netmon"
	"tailscale.com/tsnet"
	"tailscale.com/types/nettype"
	"tailscale.com/wgengine/netstack"
)

// Android denies normal apps the netlink socket that Go's net.Interfaces
// needs ("route ip+net: netlinkrib: permission denied"), so tsnet's network
// monitor cannot start on its own. The official Android app registers an
// interface getter from Java; we do the equivalent here.
//
// (tailscale.com's feature/androidbin does the same, but in the v1.104 line
// we are pinned to it only activates for non-cgo builds, and gomobile always
// builds with cgo.)
func init() {
	netmon.RegisterInterfaceGetter(androidInterfaces)
}

// androidInterfaces returns the real interface list when Android allows it,
// otherwise a single synthetic interface carrying the device's outbound
// addresses. Those are found by "connecting" a UDP socket (sends no packets,
// permitted for apps) and reading its local address. That is all magicsock
// needs to advertise local endpoints.
func androidInterfaces() ([]netmon.Interface, error) {
	if ifs, err := net.Interfaces(); err == nil {
		ret := make([]netmon.Interface, len(ifs))
		for i := range ifs {
			ret[i].Interface = &ifs[i]
		}
		return ret, nil
	}

	var addrs []net.Addr
	for _, probe := range []struct{ network, target string }{
		{"udp4", "8.8.8.8:53"},
		{"udp6", "[2001:4860:4860::8888]:53"},
	} {
		c, err := net.Dial(probe.network, probe.target)
		if err != nil {
			continue // no route for this family
		}
		ip := c.LocalAddr().(*net.UDPAddr).IP
		c.Close()
		bits := 32
		if ip.To4() == nil {
			bits = 128
		}
		addrs = append(addrs, &net.IPNet{IP: ip, Mask: net.CIDRMask(bits, bits)})
	}
	if len(addrs) == 0 {
		return nil, errors.New("no network")
	}
	return []netmon.Interface{{
		Interface: &net.Interface{
			Index: 1, MTU: 1500, Name: "android",
			Flags: net.FlagUp | net.FlagMulticast,
		},
		AltAddrs: addrs,
	}}, nil
}

// Callback is implemented on the Kotlin side so Go can push state changes to
// the plugin UI without the UI having to poll.
type Callback interface {
	// OnLoginURL is called when Headscale needs an interactive (OIDC) login.
	// The Kotlin side drives the Keycloak form over plain HTTP with this URL.
	OnLoginURL(url string)
	// OnState reports the ipn backend state: NeedsLogin, Starting, Running, ...
	OnState(state string)
	// OnLog forwards tsnet log lines so they end up in logcat.
	OnLog(line string)
}

var (
	// mu guards every package-level variable below; gomobile may call us
	// from different Java threads.
	mu       sync.Mutex
	srv      *tsnet.Server
	cancel   context.CancelFunc
	forwards = map[int]net.Listener{}
	// UDP forwards by local port (see ForwardUDP).
	udpForwards = map[int]*udpRelay{}
	// Tailnet peers we opened a connection to (TCP or UDP) since Start:
	// the TAK/media servers. Only they may send UDP to the device
	// unprompted (see acceptIncomingUDP). Own lock: netstack goroutines
	// read it, and Stop() holds mu while netstack shuts down.
	peersMu sync.Mutex
	peers   = map[netip.Addr]bool{}
)

// Start brings up the tailnet node.
//
//   controlURL: Headscale URL, e.g. https://headscale.example.com
//   stateDir:   a private directory of the plugin (node keys are stored there,
//               so the device stays registered across restarts)
//   hostname:   name the node gets in Headscale
//
// Start returns quickly; progress arrives through cb (login URL, state).
func Start(controlURL, stateDir, hostname string, cb Callback) error {
	mu.Lock()
	defer mu.Unlock()
	if srv != nil {
		return errors.New("already started")
	}

	// Logging guards. In the tailscale.com v1.104 line, tsnet always starts
	// its log uploader (the ts_omit_logtail tag is not honoured there):
	//  - TS_LOGS_DIR gives it a writable directory. Without it, it searches
	//    for one, finds nothing inside an Android app and panics ("no safe
	//    place found to store log state"), taking ATAK down with it.
	//  - logtail.Disable and no-logs-no-support keep anything from being
	//    uploaded to Tailscale's log servers. Logs only go to logcat.
	os.Setenv("TS_LOGS_DIR", stateDir)
	envknob.SetNoLogsNoSupport()
	logtail.Disable()

	s := &tsnet.Server{
		Dir:        stateDir,
		Hostname:   hostname,
		ControlURL: controlURL,
		// Route tsnet's verbose logging to the plugin instead of stderr,
		// which is invisible on Android.
		Logf: func(format string, args ...any) {
			if cb != nil {
				cb.OnLog(fmt.Sprintf(format, args...))
			}
		},
	}
	if err := s.Start(); err != nil {
		return fmt.Errorf("tsnet start: %w", err)
	}

	ctx, c := context.WithCancel(context.Background())
	srv, cancel = s, c
	peersMu.Lock()
	peers = map[netip.Addr]bool{}
	peersMu.Unlock()
	acceptIncomingUDP(s, cb)

	// Watch the local backend for state changes and login URLs, and relay
	// them to Kotlin. This runs until Stop() cancels the context.
	go watch(ctx, s, cb)
	return nil
}

// watch relays the ipn notification bus to the Kotlin callback.
func watch(ctx context.Context, s *tsnet.Server, cb Callback) {
	lc, err := s.LocalClient()
	if err != nil {
		cb.OnLog("local client: " + err.Error())
		return
	}
	w, err := lc.WatchIPNBus(ctx, ipn.NotifyInitialState)
	if err != nil {
		cb.OnLog("watch ipn bus: " + err.Error())
		return
	}
	defer w.Close()

	// Only kick off one interactive login per Start(): the backend can
	// report NeedsLogin several times while a login is in flight, and each
	// StartLoginInteractive would invalidate the previous login URL.
	loginStarted := false

	for {
		n, err := w.Next()
		if err != nil {
			// Context cancelled on Stop(), or the backend went away.
			return
		}
		if n.State != nil {
			cb.OnState(n.State.String())
			// A fresh node starts in NeedsLogin without a URL; asking the
			// backend to start an interactive login makes it fetch one from
			// Headscale, which then shows up as BrowseToURL below.
			if *n.State == ipn.NeedsLogin && !loginStarted {
				loginStarted = true
				if err := lc.StartLoginInteractive(ctx); err != nil {
					cb.OnLog("start login: " + err.Error())
				}
			}
		}
		if n.BrowseToURL != nil && *n.BrowseToURL != "" {
			cb.OnLoginURL(*n.BrowseToURL)
		}
	}
}

// Forward listens on 127.0.0.1:localPort and pipes every connection to
// remoteAddr (host:port) over the tailnet. Used for the TAK server's
// streaming and enrollment ports, plus any extra forwards pushed later.
//
// remoteAddr may be a name: tsnet resolves tailnet (MagicDNS) names from the
// netmap first and falls back to normal DNS, and either way the connection
// itself goes over the tailnet. The name is resolved per connection, so a
// server moving to a new address needs no change here.
func Forward(localPort int, remoteAddr string) error {
	mu.Lock()
	defer mu.Unlock()
	if srv == nil {
		return errors.New("not started")
	}
	if _, ok := forwards[localPort]; ok {
		return fmt.Errorf("port %d already forwarded", localPort)
	}
	// Loopback only: nothing else on the device network should reach the
	// tailnet through us.
	ln, err := net.Listen("tcp", fmt.Sprintf("127.0.0.1:%d", localPort))
	if err != nil {
		return err
	}
	forwards[localPort] = ln
	s := srv
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return // listener closed by Stop()/Unforward()
			}
			go pipe(s, c, remoteAddr)
		}
	}()
	return nil
}

// pipe connects one accepted local connection to remoteAddr via the tailnet.
func pipe(s *tsnet.Server, local net.Conn, remoteAddr string) {
	defer local.Close()
	ctx, c := context.WithTimeout(context.Background(), 15*time.Second)
	remote, err := s.Dial(ctx, "tcp", remoteAddr)
	c()
	if err != nil {
		log.Printf("dial %s: %v", remoteAddr, err)
		return
	}
	defer remote.Close()
	rememberPeer(remote.RemoteAddr())
	// Copy both directions; when either side finishes, closing both ends
	// unblocks the other copy.
	done := make(chan struct{}, 2)
	go func() { io.Copy(remote, local); done <- struct{}{} }()
	go func() { io.Copy(local, remote); done <- struct{}{} }()
	<-done
}

// Unforward closes a single port forward.
func Unforward(localPort int) {
	mu.Lock()
	defer mu.Unlock()
	if ln, ok := forwards[localPort]; ok {
		ln.Close()
		delete(forwards, localPort)
	}
	if r, ok := udpForwards[localPort]; ok {
		r.close()
		delete(udpForwards, localPort)
	}
}

// Stop closes all forwards and shuts the node down. Node keys stay in
// stateDir, so the next Start() reconnects without a new login.
func Stop() {
	mu.Lock()
	defer mu.Unlock()
	for p, ln := range forwards {
		ln.Close()
		delete(forwards, p)
	}
	for p, r := range udpForwards {
		r.close()
		delete(udpForwards, p)
	}
	if cancel != nil {
		cancel()
		cancel = nil
	}
	if srv != nil {
		srv.Close()
		srv = nil
	}
	peersMu.Lock()
	peers = map[netip.Addr]bool{}
	peersMu.Unlock()
}

// Probe checks that remoteAddr ("host:port") accepts a TCP connection
// through the tailnet, retrying until timeoutMs has passed. Right after
// tsnet reports Running, or after a network change, the WireGuard path to
// a peer can need several seconds before data flows. Callers use this to
// wait for that instead of letting the first real connection time out.
func Probe(remoteAddr string, timeoutMs int) error {
	mu.Lock()
	s := srv
	mu.Unlock()
	if s == nil {
		return errors.New("not started")
	}

	deadline := time.Now().Add(time.Duration(timeoutMs) * time.Millisecond)
	var lastErr error
	for time.Now().Before(deadline) {
		ctx, c := context.WithTimeout(context.Background(), 10*time.Second)
		conn, err := s.Dial(ctx, "tcp", remoteAddr)
		c()
		if err == nil {
			conn.Close()
			return nil
		}
		lastErr = err
		time.Sleep(time.Second)
	}
	return fmt.Errorf("%s not reachable over the tailnet: %v", remoteAddr, lastErr)
}

// ---------------------------------------------------------------- UDP ----

// udpIdle is how long a UDP session (one local sender) may stay silent in
// both directions before its tailnet socket is closed.
const udpIdle = 2 * time.Minute

// ForwardUDP relays UDP datagrams sent to 127.0.0.1:localPort on the device
// to remoteAddr ("host:port") over the tailnet, and replies back to the
// sender. Direction is device -> server only: each local sender (e.g. an
// SRT caller, or an app pushing MPEG-TS) gets its own tailnet socket, so the
// server sees a normal client and answers on the same path. Nothing on the
// tailnet can send to the device unprompted.
func ForwardUDP(localPort int, remoteAddr string) error {
	mu.Lock()
	defer mu.Unlock()
	if srv == nil {
		return errors.New("not started")
	}
	if _, ok := udpForwards[localPort]; ok {
		return fmt.Errorf("udp port %d already forwarded", localPort)
	}
	pc, err := net.ListenPacket("udp", fmt.Sprintf("127.0.0.1:%d", localPort))
	if err != nil {
		return err
	}
	r := &udpRelay{
		s:        srv,
		local:    pc,
		remote:   remoteAddr,
		sessions: map[string]net.Conn{},
	}
	udpForwards[localPort] = r
	go r.run()
	return nil
}

type udpRelay struct {
	s      *tsnet.Server
	local  net.PacketConn
	remote string

	mu       sync.Mutex
	sessions map[string]net.Conn // local sender address -> tailnet socket
}

func (r *udpRelay) close() {
	r.local.Close() // ends run(), which closes the sessions
}

// run reads datagrams from local senders and forwards each to that
// sender's tailnet session, opening it on first use.
func (r *udpRelay) run() {
	defer func() {
		r.mu.Lock()
		for k, c := range r.sessions {
			c.Close()
			delete(r.sessions, k)
		}
		r.mu.Unlock()
	}()
	buf := make([]byte, 65535)
	for {
		n, src, err := r.local.ReadFrom(buf)
		if err != nil {
			return // closed by Unforward()/Stop()
		}
		c, err := r.session(src)
		if err != nil {
			log.Printf("udp %s: %v", r.remote, err)
			continue // drop; UDP senders cope with loss
		}
		c.SetDeadline(time.Now().Add(udpIdle))
		c.Write(buf[:n])
	}
}

// session returns the tailnet socket for a local sender, creating it and
// its reply goroutine if needed.
//
// The tailnet socket uses the same port number as the local sender where
// possible. Protocols that announce their own port to the server (RTSP
// over UDP: "client_port=41234-41235") only work if packets arrive from
// that port; for all others it makes no difference.
func (r *udpRelay) session(src net.Addr) (net.Conn, error) {
	key := src.String()
	r.mu.Lock()
	defer r.mu.Unlock()
	if c, ok := r.sessions[key]; ok {
		return c, nil
	}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	// Dial resolves the name and picks the route; if the sender's port is
	// free on our tailnet address, swap to a socket bound to it.
	c, err := r.s.Dial(ctx, "udp", r.remote)
	if err != nil {
		return nil, err
	}
	rememberPeer(c.RemoteAddr())
	if same, err := samePortConn(r.s, src, c.RemoteAddr()); err == nil {
		c.Close()
		c = same
	}
	r.sessions[key] = c
	go r.replies(key, src, c)
	return c, nil
}

// samePortConn opens a tailnet UDP socket on the local sender's port,
// talking only to remote.
func samePortConn(s *tsnet.Server, src, remote net.Addr) (net.Conn, error) {
	sp, err := netip.ParseAddrPort(src.String())
	if err != nil {
		return nil, err
	}
	rp, err := netip.ParseAddrPort(remote.String())
	if err != nil {
		return nil, err
	}
	ip4, ip6 := s.TailscaleIPs()
	ip := ip4
	if rp.Addr().Unmap().Is6() {
		ip = ip6
	}
	if !ip.IsValid() {
		return nil, errors.New("no tailnet address")
	}
	pc, err := s.ListenPacket("udp",
		netip.AddrPortFrom(ip, sp.Port()).String())
	if err != nil {
		return nil, err // port taken: caller keeps the dialed socket
	}
	return &peerConn{PacketConn: pc, remote: net.UDPAddrFromAddrPort(
		netip.AddrPortFrom(rp.Addr().Unmap(), rp.Port()))}, nil
}

// peerConn turns a PacketConn into a net.Conn with one fixed peer
// (datagrams from anyone else are dropped).
type peerConn struct {
	net.PacketConn
	remote *net.UDPAddr
}

func (p *peerConn) Write(b []byte) (int, error) {
	return p.PacketConn.WriteTo(b, p.remote)
}

func (p *peerConn) Read(b []byte) (int, error) {
	for {
		n, from, err := p.PacketConn.ReadFrom(b)
		if err != nil {
			return n, err
		}
		if ap, err := netip.ParseAddrPort(from.String()); err == nil &&
			ap.Addr().Unmap() == p.remote.AddrPort().Addr() {
			return n, nil
		}
	}
}

func (p *peerConn) RemoteAddr() net.Addr { return p.remote }

// replies copies datagrams from the server back to the local sender until
// the session idles out or the relay is closed.
func (r *udpRelay) replies(key string, src net.Addr, c net.Conn) {
	defer func() {
		c.Close()
		r.mu.Lock()
		if r.sessions[key] == c {
			delete(r.sessions, key)
		}
		r.mu.Unlock()
	}()
	buf := make([]byte, 65535)
	for {
		c.SetDeadline(time.Now().Add(udpIdle))
		n, err := c.Read(buf)
		if err != nil {
			return // idle timeout or closed
		}
		if _, err := r.local.WriteTo(buf[:n], src); err != nil {
			return
		}
	}
}

// ------------------------------------------------------- incoming UDP ----

// rememberPeer records a tailnet peer we connected to (see peers).
func rememberPeer(a net.Addr) {
	ap, err := netip.ParseAddrPort(a.String())
	if err != nil {
		return
	}
	peersMu.Lock()
	peers[ap.Addr().Unmap()] = true
	peersMu.Unlock()
}

func isPeer(a netip.Addr) bool {
	peersMu.Lock()
	defer peersMu.Unlock()
	return peers[a.Unmap()]
}

// acceptIncomingUDP lets UDP that a known peer (a server we connected to)
// sends to the device's tailnet address, on any port, through to the same
// port on 127.0.0.1, and the answers back. That is what the Tailscale app
// gives every app for free, and what protocols need whose server sends to
// ports the client names (RTSP over UDP: the player asks for the video on
// its ports 41234-41235 and the server sends it there).
//
// Nothing else on the tailnet can reach the device this way. tsnet has no
// public hook for UDP on arbitrary ports: we wrap the flow callback of its
// netstack, keeping tsnet's own handling (its listeners) first. Re-test
// after tailscale.com upgrades.
func acceptIncomingUDP(s *tsnet.Server, cb Callback) {
	sys := s.Sys()
	if sys == nil {
		return
	}
	impl, ok := sys.Netstack.GetOK()
	if !ok {
		return
	}
	ns, ok := impl.(*netstack.Impl)
	if !ok {
		return
	}
	prev := ns.GetUDPHandlerForFlow
	ns.GetUDPHandlerForFlow = func(src, dst netip.AddrPort) (
		func(nettype.ConnPacketConn), bool) {
		if prev != nil {
			if h, intercept := prev(src, dst); h != nil || !intercept {
				return h, intercept // a tsnet listener of ours
			}
		}
		if !isPeer(src.Addr()) {
			return nil, true // not from our servers: drop
		}
		return func(c nettype.ConnPacketConn) { toLoopback(c, dst.Port()) },
			true
	}
	if cb != nil {
		cb.OnLog("incoming UDP from servers: enabled")
	}
}

// toLoopback relays one incoming UDP flow (one server address and port to
// one device port) to 127.0.0.1:port and the answers back, until idle.
func toLoopback(c nettype.ConnPacketConn, port uint16) {
	defer c.Close()
	local, err := net.DialUDP("udp4", nil, &net.UDPAddr{
		IP: net.IPv4(127, 0, 0, 1), Port: int(port)})
	if err != nil {
		return
	}
	defer local.Close()
	done := make(chan struct{}, 2)
	copyIdle := func(dst, src net.Conn) {
		buf := make([]byte, 65535)
		for {
			src.SetReadDeadline(time.Now().Add(udpIdle))
			n, err := src.Read(buf)
			if err != nil {
				break
			}
			dst.Write(buf[:n]) // UDP: a lost datagram is fine
		}
		done <- struct{}{}
	}
	go copyIdle(local, c)
	go copyIdle(c, local)
	<-done
}
