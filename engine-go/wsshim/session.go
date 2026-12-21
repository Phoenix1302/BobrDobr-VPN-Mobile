package wsshim

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"sync"
	"time"
)

// lifecycleLoop is the sole owner of stream state. Socket workers only return
// results tagged with the socket itself (a unique generation, never reused).
type wsSession struct {
	shim       *Shim
	tcpConn    net.Conn
	sid        string
	tunnel     Tunnel
	ctx        context.Context
	cancel     context.CancelFunc
	workers    sync.WaitGroup
	local      chan localRead
	localTaken chan struct{}
	reads      chan wsRead
	writes     chan wsWrite
	dials      chan dialResult

	conn                    *wsConn
	dialCancel              context.CancelFunc
	movePending             bool
	busy                    bool
	localEOF                bool
	closedLocally           bool
	ping, pong              bool
	rotateAt, pingAt, ackAt time.Time
	lastAckSent             uint64
	stagedAck               uint64
	writeAt                 time.Time
	rejected                *HandshakeError
	rejectedAt              uint64

	rxAck, rxOooCount, rxDupCount uint64
	rx                            rxQueue
	toLocal                       chan []byte
	delivery                      chan localWrite
	draining                      bool
	gapAt                         time.Time
	replayTo                      uint64 // exclusive end of known out-of-order data at resume; zero outside replay
	sr                            selectiveRepair

	tx                  txWindow
	probeUntil, stallAt time.Time
	stallProbe          bool
	recoverUntil        time.Time
	recoverable         bool
}

type localRead struct {
	data []byte
	err  error
}

type wsRead struct {
	conn   *wsConn
	opcode byte
	data   []byte
	err    error
}

type wsWrite struct {
	conn     *wsConn
	kind     string
	ack, end uint64
	offer    bool
	gap      rxRange
	err      error
}

func newWsSession(shim *Shim, tcpConn net.Conn, sid string) *wsSession {
	ctx, cancel := context.WithCancel(shim.ctx)
	s := &wsSession{
		shim:       shim,
		tcpConn:    tcpConn,
		sid:        sid,
		ctx:        ctx,
		cancel:     cancel,
		toLocal:    make(chan []byte),
		delivery:   make(chan localWrite),
		local:      make(chan localRead),
		localTaken: make(chan struct{}, 1),
		reads:      make(chan wsRead),
		writes:     make(chan wsWrite),
		dials:      make(chan dialResult),
	}
	if shim.cfg.Mode == ModeYcApigw {
		s.tunnel.move = make(chan struct{}, 1)
	}
	return s
}

func (s *wsSession) run() {
	stop := context.AfterFunc(s.ctx, func() { _ = s.tcpConn.Close() })
	defer stop()
	err := s.lifecycleLoop()
	stats := fmt.Sprintf("tx_bytes=%d, rx_bytes=%d, seq=%d, ack=%d, tx_acked=%d, ooo=%d, dup=%d, pending_chunks=%d, pending_bytes=%d",
		s.tx.end(), s.rxAck, s.tx.end(), s.rxAck, s.tx.base, s.rxOooCount, s.rxDupCount, len(s.rx.future), s.rx.pendingBytes(s.rxAck))
	result := &streamResult{stats: stats, closedLocally: s.closedLocally}
	if err != nil && s.ctx.Err() == nil {
		result.reason = err.Error()
		result.recoverable = s.recoverable
		s.shim.setLastError(result.reason)
	}
	s.tunnel.result.Store(result)
	s.shim.setLastStats(stats)
	s.cancel()
	_ = s.tcpConn.Close()
	if s.conn != nil {
		_ = s.conn.Close()
	}
	s.workers.Wait()
	if result.reason != "" {
		s.shim.log("ERROR", result.reason)
	}
	s.shim.log("INFO", "WS shim session ended ("+stats+")")
}

func (s *wsSession) readLoop(c *wsConn) {
	defer s.workers.Done()
	timeout := max(90*time.Second, 3*s.shim.cfg.PingInterval)
	for {
		op, data, err := c.ReadMessage(timeout)
		select {
		case s.reads <- wsRead{c, op, data, err}:
		case <-c.closed:
			return
		case <-s.ctx.Done():
			return
		}
		if err != nil {
			return
		}
	}
}

// One bounded read-ahead chunk. A fixed deadline from the first byte coalesces
// tiny writes without extending the window on every subsequent read.
func (s *wsSession) readLocal() {
	defer s.workers.Done()
	cfg := s.shim.cfg
	var previous time.Time
	buf := make([]byte, cfg.MaxRawChunkBytes)
	for s.ctx.Err() == nil {
		n, err := s.tcpConn.Read(buf)
		now := time.Now()
		// An isolated write should not wait for bytes that may only arrive
		// after the remote reply. Batch a burst, using one fixed deadline.
		if cfg.Mode == ModeYcApigw && err == nil && n < len(buf) && now.Sub(previous) < cfg.MinWriteGap+cfg.CoalesceWindow {
			_ = s.tcpConn.SetReadDeadline(now.Add(cfg.CoalesceWindow))
			var extra int
			extra, err = io.ReadFull(s.tcpConn, buf[n:])
			n += extra
			_ = s.tcpConn.SetReadDeadline(time.Time{})
			if timeout, ok := err.(net.Error); ok && timeout.Timeout() {
				err = nil
			} else if errors.Is(err, io.ErrUnexpectedEOF) {
				err = io.EOF
			}
		}
		previous = time.Now()
		select {
		case s.local <- localRead{buf[:n], err}:
		case <-s.ctx.Done():
			return
		}
		if err != nil {
			return
		}
		// tx.append owns a copy before the read buffer can be reused.
		select {
		case <-s.localTaken:
		case <-s.ctx.Done():
			return
		}
	}
}

func (s *wsSession) fail(err error) error {
	s.recoverable = s.shim.cfg.Mode == ModeYcApigw
	return err
}

// Pointer fields distinguish a missing offset from a legitimate zero.
type incoming struct {
	SR    json.RawMessage `json:"sr"`
	Type  string          `json:"t"`
	SID   string          `json:"sid"`
	Seq   *uint64         `json:"seq"`
	Ack   *uint64         `json:"ack"`
	Code  int             `json:"code"`
	Data  string          `json:"d"`
	Error string          `json:"error"`
}

func (s *wsSession) receive(r wsRead) error {
	if r.conn != s.conn {
		return nil
	}
	if r.err != nil {
		// RFC 6455 Close (including 1012) does not imply upstream teardown.
		s.shim.log("WARN", fmt.Sprintf("WS shim transport read failed: %v", r.err))
		return s.reconnect()
	}
	if s.shim.cfg.Mode == ModeRawWS && r.opcode == opBinary {
		return s.writeTCP(r.data).err
	}
	if r.opcode != opText {
		return s.fail(errors.New("WS shim unexpected frame type"))
	}
	var env incoming
	if json.Unmarshal(r.data, &env) != nil {
		return s.fail(errors.New("WS shim invalid JSON envelope"))
	}
	if env.SID != "" && env.SID != s.sid {
		return s.fail(errors.New("WS shim unexpected session identifier"))
	}
	if env.Error == "seq_gap" || env.Error == "unknown_session" {
		return s.fail(fmt.Errorf("WS shim MESSAGE rejected: %s", env.Error))
	}
	var raw []byte
	if env.Type == "data" {
		var err error
		raw, err = base64.StdEncoding.Strict().DecodeString(env.Data)
		if err != nil || env.Seq == nil || len(raw) == 0 {
			return s.fail(errors.New("WS shim invalid data envelope"))
		}
	}
	if s.shim.cfg.Mode == ModeYcApigw {
		if err := s.acceptAck(env); err != nil {
			return err
		}
	}
	switch env.Type {
	case "data":
		if s.shim.cfg.Mode != ModeYcApigw {
			// Binary mode normally uses only binary messages. Preserve the
			// previous handling of in-order text data from legacy peers.
			return s.receiveLegacyData(*env.Seq, raw)
		}
		if err := s.admit(*env.Seq, raw); err != nil {
			return s.fail(err)
		}
	case "ping":
		s.pong = true
	case "pong":
		// An ordinary pong (including W=1) never revokes an earlier offer.
		if s.shim.cfg.Mode == ModeYcApigw && !s.sr.offer && env.SID == s.sid && string(env.SR) == "1" {
			s.sr.enabled = true
		}
		if s.dialCancel == nil && len(s.rx.future) == 0 && s.tx.base == s.tx.sent {
			s.recoverUntil = time.Time{}
		}
	case "rotate":
		s.rotate()
	case "close":
		if env.Code == 1002 || env.Code == 1009 {
			return fmt.Errorf("WS shim protocol close (code=%d pending_chunks=%d)", env.Code, len(s.rx.future))
		}
		if len(s.rx.future) > 0 || (env.Seq != nil && *env.Seq > s.rx.ready) {
			return s.fail(fmt.Errorf("WS shim close with RX gap (code=%d ack=%d)", env.Code, s.rxAck))
		}
		switch env.Code {
		case 1000:
			if s.tx.base < s.tx.end() && s.shim.cfg.Mode == ModeYcApigw {
				return s.fail(errors.New("WS shim close with unconfirmed TX bytes"))
			}
			s.draining = s.rxAck < s.rx.ready
			if !s.draining {
				return io.EOF
			}
		case 1011, 1012:
			return s.fail(fmt.Errorf("WS shim upstream session ended (code=%d)", env.Code))
		default:
			return fmt.Errorf("WS shim protocol close (code=%d)", env.Code)
		}
	}
	return nil
}
