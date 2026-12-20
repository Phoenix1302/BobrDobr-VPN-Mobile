package wsshim

import (
	"context"
	"crypto/tls"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/url"
	"sync"
	"sync/atomic"
	"syscall"
	"time"
)

const (
	// ModeYcApigw wraps raw TCP chunks in JSON text frames with Base64 payload <= 24,576 raw bytes.
	ModeYcApigw = "yc-apigw"
	// ModeRawWS transmits raw TCP bytes directly in RFC 6455 binary frames (opcode 0x2).
	ModeRawWS = "ws-rfc6455"

	// MaxRawChunkSize guarantees base64(chunk) <= 32,768 bytes (24576 * 4 / 3 == 32768).
	MaxRawChunkSize = 24576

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
	ResolvedIP         string
	ProtectFn          func(socketFd int) bool
	InsecureSkipVerify bool
	TLSConfig          *tls.Config
	LogFn              func(level string, msg string)
}

// Shim hosts a loopback TCP listener that transparently bridges OpenConnect TCP traffic over WSS.
type Shim struct {
	cfg        Config
	baseURL    *url.URL
	listener   net.Listener
	ctx        context.Context
	cancel     context.CancelFunc
	resolvedIP atomic.Value // string

	mu       sync.Mutex
	closed   bool
	sessions map[*wsSession]struct{}
	wg       sync.WaitGroup
	lastErr  atomic.Value // string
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
	if cfg.Mode == "" {
		cfg.Mode = ModeYcApigw
	}
	if cfg.Mode != ModeYcApigw && cfg.Mode != ModeRawWS {
		return nil, fmt.Errorf("unsupported ws shim mode: %q", cfg.Mode)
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

	active := make([]*wsSession, 0, len(s.sessions))
	for sess := range s.sessions {
		active = append(active, sess)
	}
	s.mu.Unlock()

	for _, sess := range active {
		sess.close()
	}
	s.wg.Wait()
	s.log("INFO", "WS shim stopped cleanly")
	return nil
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
			sess.close()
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

type wsSession struct {
	shim    *Shim
	tcpConn net.Conn
	sid     string

	ctx    context.Context
	cancel context.CancelFunc

	txSeq atomic.Uint64
	rxAck atomic.Uint64

	connMu      sync.Mutex
	conn        *wsConn
	connGen     uint64
	connReadyCh chan struct{}

	sendMu       sync.Mutex // serializes envelope/data writes across txLoop, pingLoop, and readLoop replies
	rotateCh     chan struct{}
	reconnCh     chan uint64 // carries generation that failed
	closeOnce    sync.Once
	reconnecting atomic.Bool
	shuttingDown atomic.Bool
}

func newWsSession(shim *Shim, tcpConn net.Conn, sid string) *wsSession {
	ctx, cancel := context.WithCancel(shim.ctx)
	return &wsSession{
		shim:        shim,
		tcpConn:     tcpConn,
		sid:         sid,
		ctx:         ctx,
		cancel:      cancel,
		connReadyCh: make(chan struct{}),
		rotateCh:    make(chan struct{}, 1),
		reconnCh:    make(chan uint64, 1),
	}
}

func (sess *wsSession) close() {
	sess.closeOnce.Do(func() {
		sess.shuttingDown.Store(true)
		sess.cancel()
		_ = sess.tcpConn.Close()
		sess.connMu.Lock()
		c := sess.conn
		sess.conn = nil
		sess.connMu.Unlock()
		if c != nil {
			_ = c.WriteClose(1000)
			_ = c.Close()
		}
	})
}

func (sess *wsSession) dialOnce(includeAck bool) (*wsConn, error) {
	ack := sess.rxAck.Load()
	token, err := GenerateToken(sess.shim.cfg.AuthSecret, sess.sid, time.Now())
	if err != nil {
		return nil, err
	}
	rawURL := BuildConnectURL(sess.shim.baseURL, sess.sid, token, includeAck, ack)
	var minGap time.Duration
	if sess.shim.cfg.Mode == ModeYcApigw {
		minGap = DefaultMinWriteGap
	}
	return dialWS(sess.ctx, DialOptions{
		TargetURL:          sess.shim.baseURL,
		RawURL:             rawURL,
		ResolvedIP:         sess.shim.getResolvedIP(),
		ProtectFn:          sess.shim.cfg.ProtectFn,
		InsecureSkipVerify: sess.shim.cfg.InsecureSkipVerify,
		TLSConfig:          sess.shim.cfg.TLSConfig,
		MinWriteGap:        minGap,
	})
}

func (sess *wsSession) installConn(c *wsConn) (old *wsConn, gen uint64) {
	sess.connMu.Lock()
	old = sess.conn
	sess.conn = c
	sess.connGen++
	gen = sess.connGen
	// Wake any writers waiting for a reconnected WS socket.
	close(sess.connReadyCh)
	sess.connReadyCh = make(chan struct{})
	sess.connMu.Unlock()
	return old, gen
}

func (sess *wsSession) getConn() (*wsConn, uint64, <-chan struct{}) {
	sess.connMu.Lock()
	defer sess.connMu.Unlock()
	return sess.conn, sess.connGen, sess.connReadyCh
}

func (sess *wsSession) clearConnIfGen(gen uint64) *wsConn {
	sess.connMu.Lock()
	defer sess.connMu.Unlock()
	if sess.connGen != gen {
		return nil
	}
	c := sess.conn
	sess.conn = nil
	return c
}

func (sess *wsSession) run() {
	defer sess.close()

	initial, err := sess.dialOnce(false)
	if err != nil {
		errMsg := fmt.Sprintf("WS shim initial connect failed: %v", err)
		sess.shim.setLastError(errMsg)
		sess.shim.log("ERROR", errMsg)
		return
	}
	_, gen := sess.installConn(initial)
	sess.shim.log("INFO", fmt.Sprintf("WS shim session established (HTTP 101, %s, alpn=%s, mode=%s)",
		initial.tlsVersion, initial.alpn, sess.shim.cfg.Mode))

	var wg sync.WaitGroup
	wg.Add(3)
	go func() {
		defer wg.Done()
		sess.txLoop()
	}()
	go func() {
		defer wg.Done()
		sess.pingLoop()
	}()
	go func() {
		defer wg.Done()
		sess.lifecycleLoop()
	}()

	go sess.readLoop(initial, gen)

	<-sess.ctx.Done()
	wg.Wait()
	sess.shim.log("INFO", fmt.Sprintf("WS shim session ended (tx_bytes=%d, rx_bytes=%d, seq=%d, ack=%d)",
		sess.txSeq.Load(), sess.rxAck.Load(), sess.txSeq.Load(), sess.rxAck.Load()))
}

func (sess *wsSession) lifecycleLoop() {
	rotateTimer := time.NewTimer(sess.shim.cfg.RotateAfter)
	defer rotateTimer.Stop()

	for {
		select {
		case <-sess.ctx.Done():
			return

		case <-rotateTimer.C:
			sess.shim.log("INFO", "WS shim starting proactive TTL rotation")
			if err := sess.performRotate(); err != nil {
				errMsg := fmt.Sprintf("WS shim proactive rotation failed: %v", err)
				sess.shim.setLastError(errMsg)
				sess.shim.log("WARN", errMsg)
				_, gen, _ := sess.getConn()
				sess.triggerReconnect(gen)
			}
			rotateTimer.Reset(sess.shim.cfg.RotateAfter)

		case <-sess.rotateCh:
			sess.shim.log("INFO", "WS shim performing server-requested soft rotation")
			if err := sess.performRotate(); err != nil {
				errMsg := fmt.Sprintf("WS shim soft rotation failed: %v", err)
				sess.shim.setLastError(errMsg)
				sess.shim.log("WARN", errMsg)
				_, gen, _ := sess.getConn()
				sess.triggerReconnect(gen)
			}
			if !rotateTimer.Stop() {
				select {
				case <-rotateTimer.C:
				default:
				}
			}
			rotateTimer.Reset(sess.shim.cfg.RotateAfter)

		case failedGen := <-sess.reconnCh:
			_, curGen, _ := sess.getConn()
			if curGen != failedGen {
				continue
			}
			if !sess.performReconnect() {
				sess.close()
				return
			}
			if !rotateTimer.Stop() {
				select {
				case <-rotateTimer.C:
				default:
				}
			}
			rotateTimer.Reset(sess.shim.cfg.RotateAfter)
		}
	}
}

func (sess *wsSession) performRotate() error {
	if sess.ctx.Err() != nil {
		return sess.ctx.Err()
	}
	newConn, err := sess.dialOnce(true)
	if err != nil {
		return err
	}
	oldConn, newGen := sess.installConn(newConn)
	go sess.readLoop(newConn, newGen)
	if oldConn != nil {
		_ = oldConn.WriteClose(1000)
		_ = oldConn.Close()
	}
	sess.shim.log("INFO", "WS shim rotation completed seamlessly")
	return nil
}

func (sess *wsSession) triggerReconnect(gen uint64) {
	select {
	case sess.reconnCh <- gen:
	default:
	}
}

func (sess *wsSession) performReconnect() bool {
	if sess.reconnecting.Swap(true) {
		return true
	}
	defer sess.reconnecting.Store(false)

	grace := sess.shim.cfg.ReconnectGrace
	deadline := time.Now().Add(grace)
	backoff := 500 * time.Millisecond

	for sess.ctx.Err() == nil && time.Now().Before(deadline) {
		sess.shim.log("INFO", fmt.Sprintf("WS shim reconnecting (ack=%d, backoff=%v)...", sess.rxAck.Load(), backoff))
		newConn, err := sess.dialOnce(true)
		if err == nil {
			oldConn, newGen := sess.installConn(newConn)
			if oldConn != nil {
				_ = oldConn.Close()
			}
			go sess.readLoop(newConn, newGen)
			sess.shim.log("INFO", "WS shim reconnected successfully")
			return true
		}

		var hsErr *HandshakeError
		if errors.As(err, &hsErr) && hsErr.StatusCode == 403 {
			errMsg := fmt.Sprintf("WS shim reconnect rejected with HTTP 403: %v", err)
			sess.shim.setLastError(errMsg)
			sess.shim.log("ERROR", errMsg)
			return false
		}
		errMsg := fmt.Sprintf("WS shim reconnect attempt failed: %v", err)
		sess.shim.setLastError(errMsg)
		sess.shim.log("WARN", errMsg)

		remaining := time.Until(deadline)
		if remaining <= 0 {
			break
		}
		wait := backoff
		if wait > remaining {
			wait = remaining
		}
		timer := time.NewTimer(wait)
		select {
		case <-sess.ctx.Done():
			timer.Stop()
			return false
		case <-timer.C:
		}
		backoff *= 2
		if backoff > 4*time.Second {
			backoff = 4 * time.Second
		}
	}

	sess.shim.log("ERROR", "WS shim reconnect grace window expired; closing local TCP socket")
	return false
}

func (sess *wsSession) readLoop(c *wsConn, gen uint64) {
	readTimeout := sess.shim.cfg.PingInterval * 3
	if readTimeout < 90*time.Second {
		readTimeout = 90 * time.Second
	}

	for sess.ctx.Err() == nil {
		opcode, payload, err := c.ReadMessage(readTimeout)
		if err != nil {
			_, curGen, _ := sess.getConn()
			if curGen != gen || sess.shuttingDown.Load() || sess.ctx.Err() != nil {
				return
			}
			errMsg := fmt.Sprintf("WS shim read error: %v", err)
			sess.shim.setLastError(errMsg)
			sess.shim.log("WARN", errMsg)
			if old := sess.clearConnIfGen(gen); old != nil {
				_ = old.Close()
			}
			sess.triggerReconnect(gen)
			return
		}

		if sess.shim.cfg.Mode == ModeRawWS && opcode == opBinary {
			if err := sess.writeAllTCP(payload); err != nil {
				sess.close()
				return
			}
			continue
		}

		if opcode != opText {
			continue
		}

		var env Envelope
		if err := json.Unmarshal(payload, &env); err != nil {
			sess.shim.log("WARN", "WS shim received invalid JSON envelope")
			continue
		}

		switch env.Type {
		case "data":
			if env.Data == "" {
				continue
			}
			raw, err := base64.StdEncoding.DecodeString(env.Data)
			if err != nil {
				sess.shim.log("WARN", "WS shim failed to decode base64 payload")
				continue
			}
			if err := sess.writeAllTCP(raw); err != nil {
				sess.close()
				return
			}
			// Update ack strictly after bytes are written to local TCP socket.
			nextAck := sess.rxAck.Load() + uint64(len(raw))
			if env.Seq+uint64(len(raw)) > nextAck {
				nextAck = env.Seq + uint64(len(raw))
			}
			sess.rxAck.Store(nextAck)

		case "ping":
			_ = sess.sendControlEnvelope("pong", 0)

		case "pong", "ack":
			// Keepalive / ack confirmed.

		case "rotate":
			select {
			case sess.rotateCh <- struct{}{}:
			default:
			}

		case "close":
			sess.shim.log("INFO", fmt.Sprintf("WS shim received close envelope (code=%d)", env.Code))
			sess.close()
			return
		}
	}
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

func (sess *wsSession) txLoop() {
	if sess.shim.cfg.Mode != ModeYcApigw {
		buf := make([]byte, 32768)
		for sess.ctx.Err() == nil {
			n, err := sess.tcpConn.Read(buf)
			if n > 0 {
				seq := sess.txSeq.Load()
				sess.txSeq.Store(seq + uint64(n))
				if !sess.sendDataWithRetry(seq, buf[:n]) {
					sess.close()
					return
				}
			}
			if err != nil {
				if errors.Is(err, io.EOF) || sess.shuttingDown.Load() || sess.ctx.Err() != nil {
					_ = sess.sendControlEnvelope("close", 1000)
				}
				sess.close()
				return
			}
		}
		return
	}

	// yc-apigw mode: coalesce small outbound TCP chunks in a ~5 ms window up to MaxRawChunkSize (24,576 B).
	type readResult struct {
		data []byte
		err  error
	}
	readCh := make(chan readResult, 8)
	go func() {
		defer close(readCh)
		for sess.ctx.Err() == nil {
			buf := make([]byte, MaxRawChunkSize)
			n, err := sess.tcpConn.Read(buf)
			var data []byte
			if n > 0 {
				data = buf[:n]
			}
			select {
			case readCh <- readResult{data: data, err: err}:
			case <-sess.ctx.Done():
				return
			}
			if err != nil {
				return
			}
		}
	}()

	pending := make([]byte, 0, MaxRawChunkSize)
	timer := time.NewTimer(DefaultCoalesceWindow)
	if !timer.Stop() {
		select {
		case <-timer.C:
		default:
		}
	}
	defer timer.Stop()
	timerArmed := false

	flush := func() bool {
		if len(pending) == 0 {
			return true
		}
		chunk := make([]byte, len(pending))
		copy(chunk, pending)
		pending = pending[:0]
		seq := sess.txSeq.Load()
		sess.txSeq.Store(seq + uint64(len(chunk)))
		return sess.sendDataWithRetry(seq, chunk)
	}

	for sess.ctx.Err() == nil {
		var timerCh <-chan time.Time
		if timerArmed {
			timerCh = timer.C
		}

		select {
		case <-sess.ctx.Done():
			return

		case <-timerCh:
			timerArmed = false
			if !flush() {
				sess.close()
				return
			}

		case res, ok := <-readCh:
			if !ok {
				_ = flush()
				sess.close()
				return
			}
			rem := res.data
			for len(rem) > 0 {
				space := MaxRawChunkSize - len(pending)
				if space <= 0 {
					if timerArmed {
						if !timer.Stop() {
							select {
							case <-timer.C:
							default:
							}
						}
						timerArmed = false
					}
					if !flush() {
						sess.close()
						return
					}
					space = MaxRawChunkSize
				}
				take := len(rem)
				if take > space {
					take = space
				}
				pending = append(pending, rem[:take]...)
				rem = rem[take:]

				if len(pending) == MaxRawChunkSize {
					if timerArmed {
						if !timer.Stop() {
							select {
							case <-timer.C:
							default:
							}
						}
						timerArmed = false
					}
					if !flush() {
						sess.close()
						return
					}
				} else if !timerArmed {
					timer.Reset(DefaultCoalesceWindow)
					timerArmed = true
				}
			}

			if res.err != nil {
				if timerArmed {
					if !timer.Stop() {
						select {
						case <-timer.C:
						default:
						}
					}
					timerArmed = false
				}
				_ = flush()
				if errors.Is(res.err, io.EOF) || sess.shuttingDown.Load() || sess.ctx.Err() != nil {
					_ = sess.sendControlEnvelope("close", 1000)
				}
				sess.close()
				return
			}
		}
	}
}

func (sess *wsSession) sendDataWithRetry(seq uint64, chunk []byte) bool {
	var b64Data string
	if sess.shim.cfg.Mode == ModeYcApigw {
		b64Data = base64.StdEncoding.EncodeToString(chunk)
	}

	deadline := time.Now().Add(sess.shim.cfg.ReconnectGrace)
	for sess.ctx.Err() == nil {
		c, gen, readyCh := sess.getConn()
		if c == nil {
			remaining := time.Until(deadline)
			if remaining <= 0 {
				return false
			}
			timer := time.NewTimer(remaining)
			select {
			case <-sess.ctx.Done():
				timer.Stop()
				return false
			case <-readyCh:
				timer.Stop()
				continue
			case <-timer.C:
				return false
			}
		}

		sess.sendMu.Lock()
		var err error
		if sess.shim.cfg.Mode == ModeYcApigw {
			env := Envelope{
				Type: "data",
				SID:  sess.sid,
				Seq:  seq,
				Ack:  sess.rxAck.Load(),
				Data: b64Data,
			}
			var textFrame []byte
			textFrame, err = json.Marshal(env)
			if err == nil {
				err = c.WriteText(textFrame)
			}
		} else {
			err = c.WriteBinary(chunk)
		}
		sess.sendMu.Unlock()

		if err == nil {
			return true
		}

		_, curGen, _ := sess.getConn()
		if curGen == gen {
			if old := sess.clearConnIfGen(gen); old != nil {
				_ = old.Close()
			}
			sess.triggerReconnect(gen)
		}
		if time.Now().After(deadline) {
			return false
		}
	}
	return false
}

func (sess *wsSession) sendControlEnvelope(typ string, code int) error {
	if sess.shim.cfg.Mode != ModeYcApigw {
		if typ == "ping" {
			c, _, _ := sess.getConn()
			if c == nil {
				return net.ErrClosed
			}
			sess.sendMu.Lock()
			defer sess.sendMu.Unlock()
			return c.WritePing(nil)
		}
		return nil
	}

	env := Envelope{
		Type: typ,
		SID:  sess.sid,
		Seq:  sess.txSeq.Load(),
		Ack:  sess.rxAck.Load(),
		Code: code,
	}
	payload, err := json.Marshal(env)
	if err != nil {
		return err
	}
	c, _, _ := sess.getConn()
	if c == nil {
		return net.ErrClosed
	}
	sess.sendMu.Lock()
	defer sess.sendMu.Unlock()
	return c.WriteText(payload)
}

func (sess *wsSession) pingLoop() {
	ticker := time.NewTicker(sess.shim.cfg.PingInterval)
	defer ticker.Stop()

	for {
		select {
		case <-sess.ctx.Done():
			return
		case <-ticker.C:
			if err := sess.sendControlEnvelope("ping", 0); err != nil {
				// Read loop / lifecycle loop handles reconnects.
				if !errors.Is(err, net.ErrClosed) {
					sess.shim.log("DEBUG", fmt.Sprintf("WS shim ping write skipped: %v", err))
				}
			}
		}
	}
}
