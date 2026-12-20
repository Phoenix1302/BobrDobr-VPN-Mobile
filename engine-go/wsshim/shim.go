package wsshim

import (
	"context"
	"crypto/tls"
	"errors"
	"fmt"
	"net"
	"net/url"
	"sync"
	"sync/atomic"
	"syscall"
	"time"
)

const (
	// ModeYcApigw wraps raw TCP chunks in JSON text frames sized to fit YC API Gateway's 32 KiB frame limit.
	ModeYcApigw = "yc-apigw"
	// ModeRawWS transmits raw TCP bytes directly in RFC 6455 binary frames (opcode 0x2).
	ModeRawWS = "ws-rfc6455"

	// MaxRawChunkSize leaves headroom under YC API Gateway's 32,768-byte frame limit
	// after base64 expansion (ceil(22528/3)*4 == 30,040 B), JSON envelope (~107 B max), and WS header (8 B).
	MaxRawChunkSize = 22528
	// MaxRawWSChunkSize is the maximum raw binary frame chunk size in ws-rfc6455 mode.
	MaxRawWSChunkSize = 32768
	// MinAuthSecretBytes is the minimum length of auth_secret in raw UTF-8 bytes.
	MinAuthSecretBytes = 16

	// DefaultPingInterval keeps Yandex Cloud API Gateway idle connections alive (< 10 min limit).
	DefaultPingInterval = 35 * time.Second
	// DefaultReconnectGrace matches the server-side upstream TCP grace window (60 s).
	DefaultReconnectGrace = 60 * time.Second
	// DefaultClientRotateAfter proactively rotates before YC's 60-minute max connection TTL.
	DefaultClientRotateAfter = 52 * time.Minute

	// DefaultCoalesceWindow batches small outbound TCP writes in yc-apigw mode (~5 ms).
	DefaultCoalesceWindow = 5 * time.Millisecond
	// DefaultMinWriteGap enforces >= 8 ms spacing between consecutive WS frames in yc-apigw mode.
	DefaultMinWriteGap = 8 * time.Millisecond

	// Bounded RX reorder buffer limits (sized generously for YC API GW download bursts).
	DefaultMaxRxReorderChunks = 128
	DefaultMaxRxReorderBytes  = 512 * 1024
	DefaultMaxRxLookahead     = 512 * 1024
	maxTxPendingBytes         = 512 * 1024
)

// Envelope represents the JSON message format used in yc-apigw mode.
type Envelope struct {
	Type string `json:"t"`
	SID  string `json:"sid"`
	Seq  uint64 `json:"seq"`
	Ack  uint64 `json:"ack"`
	Data string `json:"d,omitempty"`
	Code int    `json:"code,omitempty"`
}

// Config configures the local TCP <-> WSS proxy shim.
type Config struct {
	WSURL              string
	AuthSecret         string
	Mode               string
	PingInterval       time.Duration
	ReconnectGrace     time.Duration
	RotateAfter        time.Duration
	MaxRawChunkBytes   int
	CoalesceWindow     time.Duration
	MinWriteGap        time.Duration
	ResolvedIP         string
	ProtectFn          func(socketFd int) bool
	InsecureSkipVerify bool
	TLSConfig          *tls.Config
	LogFn              func(level string, msg string)

	gapTimeout    time.Duration
	replayTimeout time.Duration
	txLimit       int
}

// Shim hosts a loopback TCP listener that transparently bridges OpenConnect TCP traffic over WSS.
type Shim struct {
	cfg        Config
	baseURL    *url.URL
	listener   net.Listener
	ctx        context.Context
	cancel     context.CancelFunc
	resolvedIP atomic.Value // string

	mu        sync.Mutex
	closed    bool
	sessions  map[*wsSession]struct{}
	wg        sync.WaitGroup
	lastErr   atomic.Value // string
	lastStats atomic.Value // string
}

// Start validates configuration, opens a local loopback listener on 127.0.0.1:<free_port>,
// and begins accepting OpenConnect TCP connections.
func Start(parentCtx context.Context, cfg Config) (*Shim, error) {
	baseURL, err := NormalizeWSURL(cfg.WSURL)
	if err != nil {
		return nil, err
	}
	if cfg.AuthSecret == "" {
		return nil, errors.New("ws auth_secret is empty")
	}
	if len([]byte(cfg.AuthSecret)) < MinAuthSecretBytes {
		return nil, fmt.Errorf("ws auth_secret is too short (minimum %d UTF-8 bytes)", MinAuthSecretBytes)
	}
	if cfg.Mode == "" {
		cfg.Mode = ModeYcApigw
	}
	if cfg.Mode != ModeYcApigw && cfg.Mode != ModeRawWS {
		return nil, fmt.Errorf("unsupported ws shim mode: %q", cfg.Mode)
	}
	if cfg.MaxRawChunkBytes < 0 {
		return nil, errors.New("ws max_raw_chunk_bytes must be positive")
	}
	if cfg.Mode == ModeYcApigw {
		if cfg.MaxRawChunkBytes == 0 {
			cfg.MaxRawChunkBytes = MaxRawChunkSize
		} else if cfg.MaxRawChunkBytes > MaxRawChunkSize {
			return nil, fmt.Errorf("ws max_raw_chunk_bytes exceeds %s limit (%d > %d)", ModeYcApigw, cfg.MaxRawChunkBytes, MaxRawChunkSize)
		}
		if cfg.CoalesceWindow < 0 {
			return nil, errors.New("ws coalesce_ms must be non-negative")
		}
		if cfg.CoalesceWindow == 0 {
			cfg.CoalesceWindow = DefaultCoalesceWindow
		}
		if cfg.MinWriteGap < 0 {
			return nil, errors.New("ws min_frame_gap_ms must be non-negative")
		}
		if cfg.MinWriteGap == 0 {
			cfg.MinWriteGap = DefaultMinWriteGap
		}
	} else {
		if cfg.MaxRawChunkBytes == 0 {
			cfg.MaxRawChunkBytes = MaxRawWSChunkSize
		} else if cfg.MaxRawChunkBytes > MaxRawWSChunkSize {
			return nil, fmt.Errorf("ws max_raw_chunk_bytes exceeds %s limit (%d > %d)", ModeRawWS, cfg.MaxRawChunkBytes, MaxRawWSChunkSize)
		}
		if cfg.CoalesceWindow < 0 {
			return nil, errors.New("ws coalesce_ms must be non-negative")
		}
		if cfg.MinWriteGap < 0 {
			return nil, errors.New("ws min_frame_gap_ms must be non-negative")
		}
	}
	if cfg.PingInterval <= 0 {
		cfg.PingInterval = DefaultPingInterval
	}
	if cfg.ReconnectGrace <= 0 {
		cfg.ReconnectGrace = DefaultReconnectGrace
	}
	if cfg.RotateAfter <= 0 {
		cfg.RotateAfter = DefaultClientRotateAfter
	}
	if cfg.gapTimeout <= 0 {
		cfg.gapTimeout = 1500 * time.Millisecond
	}
	if cfg.replayTimeout <= 0 {
		cfg.replayTimeout = min(5*time.Second, cfg.ReconnectGrace)
	}
	if cfg.txLimit == 0 {
		cfg.txLimit = maxTxPendingBytes
	}

	lc := net.ListenConfig{
		Control: func(network, address string, c syscall.RawConn) error {
			return c.Control(func(fd uintptr) {
				_ = syscall.SetsockoptInt(int(fd), syscall.SOL_SOCKET, syscall.SO_REUSEADDR, 1)
			})
		},
	}
	ln, err := lc.Listen(parentCtx, "tcp4", "127.0.0.1:0")
	if err != nil {
		return nil, fmt.Errorf("failed to bind local ws shim listener: %w", err)
	}

	ctx, cancel := context.WithCancel(parentCtx)
	s := &Shim{
		cfg:      cfg,
		baseURL:  baseURL,
		listener: ln,
		ctx:      ctx,
		cancel:   cancel,
		sessions: make(map[*wsSession]struct{}),
	}
	s.resolvedIP.Store(cfg.ResolvedIP)

	s.log("INFO", fmt.Sprintf("WS shim listening on %s (target=%s, mode=%s, ping=%ds)",
		ln.Addr().String(), RedactURL(baseURL), cfg.Mode, int(cfg.PingInterval.Seconds())))

	s.wg.Add(1)
	go s.acceptLoop()

	return s, nil
}

// Addr returns the local host:port string (e.g. "127.0.0.1:43211").
func (s *Shim) Addr() string {
	return s.listener.Addr().String()
}

// Port returns the ephemeral loopback TCP port bound by the shim.
func (s *Shim) Port() int {
	if addr, ok := s.listener.Addr().(*net.TCPAddr); ok {
		return addr.Port
	}
	return 0
}

// UpdateResolvedIP refreshes the pre-resolved IPv4 address for the API Gateway domain.
func (s *Shim) UpdateResolvedIP(ip string) {
	s.resolvedIP.Store(ip)
}

func (s *Shim) getResolvedIP() string {
	v, _ := s.resolvedIP.Load().(string)
	return v
}

// LastError returns the most recent error reported by any WS shim session (redacted, no secrets).
func (s *Shim) LastError() string {
	v, _ := s.lastErr.Load().(string)
	return v
}

func (s *Shim) setLastError(msg string) {
	if msg != "" {
		s.lastErr.Store(msg)
	}
}

// LastStats returns the most recent tx/rx/seq/ack snapshot from the shim session.
func (s *Shim) LastStats() string {
	v, _ := s.lastStats.Load().(string)
	return v
}

func (s *Shim) setLastStats(msg string) {
	if msg != "" {
		s.lastStats.Store(msg)
	}
}

// Close shuts down the listener and terminates all active WebSocket bridge sessions cleanly.
func (s *Shim) Close() error {
	s.mu.Lock()
	if s.closed {
		s.mu.Unlock()
		return nil
	}
	s.closed = true
	s.cancel()
	_ = s.listener.Close()

	s.mu.Unlock()
	s.wg.Wait()
	s.log("INFO", "WS shim stopped cleanly")
	return nil
}

// Tunnel identifies the loopback peer used for CSTP, excluding any earlier
// authentication sockets. Its result is published before closing local TCP.
type Tunnel struct {
	move   chan struct{}
	result atomic.Pointer[streamResult]
}

type streamResult struct {
	reason        string
	stats         string
	recoverable   bool
	closedLocally bool
}

func (s *Shim) TunnelFor(peer net.Addr) *Tunnel {
	s.mu.Lock()
	defer s.mu.Unlock()
	for sess := range s.sessions {
		if sess.tcpConn.RemoteAddr().String() == peer.String() {
			return &sess.tunnel
		}
	}
	return nil
}

// A local CSTP deadline can expire before WS recovery ends. Explicit bridge
// results (including clean EOF and policy refusal) take precedence.
func (t *Tunnel) DisconnectResult(cstpTimeout bool) (reason, stats string, recoverable bool) {
	if t == nil {
		return "", "", false
	}
	r := t.result.Load()
	if r != nil {
		reason, stats, recoverable = r.reason, r.stats, r.recoverable
	}
	if t.move != nil && cstpTimeout && (r == nil || r.closedLocally) {
		return "WS stream interrupted by CSTP deadline", stats, true
	}
	return reason, stats, recoverable
}

func (t *Tunnel) NetworkChanged() bool {
	if t == nil || t.move == nil || t.result.Load() != nil {
		return false
	}
	select {
	case t.move <- struct{}{}:
	default: // the queued request will use the latest physical network
	}
	return true
}

func (s *Shim) log(level, msg string) {
	if s.cfg.LogFn != nil {
		s.cfg.LogFn(level, msg)
	}
}

func (s *Shim) acceptLoop() {
	defer s.wg.Done()
	for {
		tcpConn, err := s.listener.Accept()
		if err != nil {
			if s.ctx.Err() != nil || errors.Is(err, net.ErrClosed) {
				return
			}
			s.log("WARN", fmt.Sprintf("WS shim accept error: %v", err))
			continue
		}
		if tc, ok := tcpConn.(*net.TCPConn); ok {
			_ = tc.SetNoDelay(true)
		}

		sid, err := GenerateSID()
		if err != nil {
			s.log("ERROR", "WS shim failed to generate session id")
			_ = tcpConn.Close()
			continue
		}

		sess := newWsSession(s, tcpConn, sid)
		s.mu.Lock()
		if s.closed {
			s.mu.Unlock()
			sess.cancel()
			_ = tcpConn.Close()
			return
		}
		s.sessions[sess] = struct{}{}
		s.mu.Unlock()

		s.wg.Add(1)
		go func() {
			defer s.wg.Done()
			defer func() {
				s.mu.Lock()
				delete(s.sessions, sess)
				s.mu.Unlock()
			}()
			sess.run()
		}()
	}
}

func (sess *wsSession) handleRxData(seq uint64, raw []byte) error {
	expected := sess.rxAck
	n := uint64(len(raw))
	end := seq + n
	if end < seq {
		return fmt.Errorf("WS shim RX seq overflow: seq=%d len=%d", seq, len(raw))
	}

	// Duplicate chunk completely behind expected offset.
	if end <= expected {
		sess.rxDupCount++
		dups := sess.rxDupCount
		if dups <= 5 || dups%50 == 0 {
			sess.shim.log("WARN", fmt.Sprintf("WS shim RX duplicate dropped (seq=%d, end=%d, expected=%d, dups=%d)", seq, end, expected, dups))
		}
		return nil
	}

	// Partial overlap with already delivered bytes: trim prefix.
	if seq < expected {
		trim := expected - seq
		raw = raw[trim:]
		seq = expected
		sess.rxDupCount++
		dups := sess.rxDupCount
		if dups <= 5 || dups%50 == 0 {
			sess.shim.log("WARN", fmt.Sprintf("WS shim RX partial overlap trimmed (trimmed=%d, expected=%d, dups=%d)", trim, expected, dups))
		}
	}

	// Out-of-order future chunk: store in bounded reorder buffer until gap closes.
	if seq > expected {
		gap := seq - expected
		if gap > DefaultMaxRxLookahead {
			return fmt.Errorf("WS shim RX gap exceeded lookahead (seq=%d, expected=%d, gap=%d, max=%d)",
				seq, expected, gap, DefaultMaxRxLookahead)
		}
		if existing, exists := sess.rxPending[seq]; exists {
			if len(existing) >= len(raw) {
				sess.rxDupCount++
				return nil
			}
			// Replace shorter chunk at the same offset with the longer one.
			delta := len(raw) - len(existing)
			if sess.rxPendingBytes+delta > DefaultMaxRxReorderBytes {
				return fmt.Errorf("WS shim RX reorder buffer overflow (bytes=%d, add=%d, max=%d, seq=%d, expected=%d)",
					sess.rxPendingBytes, delta, DefaultMaxRxReorderBytes, seq, expected)
			}
			cp := make([]byte, len(raw))
			copy(cp, raw)
			sess.rxPending[seq] = cp
			sess.rxPendingBytes += delta
		} else {
			if len(sess.rxPending) >= DefaultMaxRxReorderChunks {
				return fmt.Errorf("WS shim RX reorder buffer chunk limit exceeded (chunks=%d, max=%d, seq=%d, expected=%d)",
					len(sess.rxPending), DefaultMaxRxReorderChunks, seq, expected)
			}
			if sess.rxPendingBytes+len(raw) > DefaultMaxRxReorderBytes {
				return fmt.Errorf("WS shim RX reorder buffer byte limit exceeded (bytes=%d, add=%d, max=%d, seq=%d, expected=%d)",
					sess.rxPendingBytes, len(raw), DefaultMaxRxReorderBytes, seq, expected)
			}
			cp := make([]byte, len(raw))
			copy(cp, raw)
			sess.rxPending[seq] = cp
			sess.rxPendingBytes += len(raw)
		}
		sess.rxOooCount++
		ooos := sess.rxOooCount
		if ooos <= 5 || ooos%50 == 0 {
			sess.shim.log("WARN", fmt.Sprintf("WS shim RX out-of-order buffered (seq=%d, expected=%d, len=%d, pending_chunks=%d, pending_bytes=%d)",
				seq, expected, len(raw), len(sess.rxPending), sess.rxPendingBytes))
		}
		return nil
	}

	// Contiguous chunk (seq == expected): write to local TCP, advance ack strictly after write.
	if err := sess.writeAllTCP(raw); err != nil {
		return fmt.Errorf("WS shim local TCP write error: %w", err)
	}
	expected += uint64(len(raw))
	sess.rxAck = expected

	// Drain any contiguous (or overlapping) chunks now ready in the reorder buffer.
	for len(sess.rxPending) > 0 {
		found := false
		var minSeq uint64
		for k := range sess.rxPending {
			if k <= expected && (!found || k < minSeq) {
				minSeq = k
				found = true
			}
		}
		if !found {
			break
		}
		chunk := sess.rxPending[minSeq]
		delete(sess.rxPending, minSeq)
		sess.rxPendingBytes -= len(chunk)

		cEnd := minSeq + uint64(len(chunk))
		if cEnd <= expected {
			sess.rxDupCount++
			continue
		}
		if minSeq < expected {
			chunk = chunk[expected-minSeq:]
			sess.rxDupCount++
		}
		if err := sess.writeAllTCP(chunk); err != nil {
			return fmt.Errorf("WS shim local TCP write error: %w", err)
		}
		expected += uint64(len(chunk))
		sess.rxAck = expected
	}
	return nil
}

func (sess *wsSession) writeAllTCP(data []byte) error {
	if len(data) == 0 {
		return nil
	}
	_ = sess.tcpConn.SetWriteDeadline(time.Now().Add(15 * time.Second))
	written := 0
	for written < len(data) {
		n, err := sess.tcpConn.Write(data[written:])
		written += n
		if err != nil {
			return err
		}
	}
	return nil
}
