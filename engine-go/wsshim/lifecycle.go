package wsshim

import (
	"context"
	"errors"
	"fmt"
	"io"
	"time"
)

const (
	repairDelay = 100 * time.Millisecond
	repairRetry = 300 * time.Millisecond
)

// The owner tracks a hole even before negotiation so a late pong does
// not restart the 100 ms wait. Only repairDeadline arms a wakeup.
type selectiveRepair struct {
	offer, enabled bool
	attempts       int
	next           time.Time
}

func (s *wsSession) repairDeadline() time.Time {
	if !s.sr.enabled || s.conn == nil || !s.canSend() || s.replayTo != 0 || s.gapAt.IsZero() || s.rx.firstGap() == (rxRange{}) {
		return time.Time{}
	}
	return s.sr.next
}

type dialResult struct {
	conn *wsConn
	ack  uint64
	err  error
}

func (s *wsSession) dialOnce(ctx context.Context, resume bool, ack uint64) (*wsConn, error) {
	cfg := s.shim.cfg
	token, err := GenerateToken(cfg.AuthSecret, s.sid, time.Now())
	if err != nil {
		return nil, err
	}
	return dialWS(ctx, DialOptions{
		TargetURL:          s.shim.baseURL,
		RawURL:             BuildConnectURL(s.shim.baseURL, s.sid, token, resume, ack),
		ResolvedIP:         s.shim.getResolvedIP(),
		ProtectFn:          cfg.ProtectFn,
		InsecureSkipVerify: cfg.InsecureSkipVerify,
		TLSConfig:          cfg.TLSConfig,
		MinWriteGap:        cfg.MinWriteGap,
	})
}

func (s *wsSession) redial(ctx context.Context, ack uint64) {
	defer s.workers.Done()
	backoff := 500 * time.Millisecond
	var result dialResult
	result.ack = ack
	for attempt := 1; ctx.Err() == nil; attempt++ {
		result.conn, result.err = s.dialOnce(ctx, true, ack)
		var rejected *HandshakeError
		if result.err == nil {
			break
		}
		if errors.As(result.err, &rejected) && (rejected.terminal() || (rejected.StatusCode < 500 && attempt >= 3)) {
			break
		}
		s.shim.log("WARN", fmt.Sprintf("WS shim retrying CONNECT (ack=%d): %v", ack, result.err))
		timer := time.NewTimer(backoff)
		select {
		case <-ctx.Done():
			timer.Stop()
		case <-timer.C:
		}
		backoff = min(backoff*2, 4*time.Second)
	}
	if result.conn == nil && ctx.Err() != nil && !errors.Is(result.err, context.Canceled) {
		result.err = fmt.Errorf("WS shim CONNECT recovery ended: %w", ctx.Err())
	}
	select {
	case s.dials <- result:
	case <-s.ctx.Done():
		if result.conn != nil {
			_ = result.conn.Close()
		}
	}
}

func (s *wsSession) blocked() bool {
	return s.rejected != nil && (s.rejected.StatusCode == 403 || s.rejectedAt == s.rxAck)
}

func (s *wsSession) rotate() {
	if s.dialCancel != nil || s.conn == nil || s.blocked() || !s.probeUntil.IsZero() || s.replayTo != 0 {
		return
	}
	// Keep reading the old socket until CONNECT commits. Pause dispatch so
	// no new data goes to the previous connection ID during the cutover.
	s.startDial()
}

func (s *wsSession) reconnect() error {
	if s.conn != nil {
		_ = s.conn.Close()
		s.conn = nil
		s.sr = selectiveRepair{}
	}
	if s.blocked() {
		return s.rejectionError(s.rejected)
	}
	if s.dialCancel == nil {
		s.startDial()
	}
	return nil
}

func (s *wsSession) rejectionError(err error) error {
	var rejected *HandshakeError
	if errors.As(err, &rejected) && rejected.StatusCode == 403 {
		return err
	}
	return s.fail(err)
}

func (s *wsSession) startDial() {
	if s.recoverUntil.IsZero() {
		s.recoverUntil = time.Now().Add(s.shim.cfg.ReconnectGrace)
	}
	deadline := s.recoverUntil
	if s.conn != nil {
		// A failed soft rotation must not suspend a healthy sender for the
		// entire grace window. Hard recovery can use the remaining budget.
		deadline = minTime(deadline, time.Now().Add(3*time.Second))
	}
	ctx, cancel := context.WithDeadline(s.ctx, deadline)
	s.dialCancel = cancel
	s.workers.Add(1)
	go s.redial(ctx, s.rxAck)
}

func (s *wsSession) finishDial(d dialResult) error {
	s.dialCancel()
	s.dialCancel = nil
	if s.movePending {
		s.movePending = false
		if d.conn != nil {
			_ = d.conn.Close()
		}
		var hs *HandshakeError
		if errors.As(d.err, &hs) && hs.terminal() {
			return s.rejectionError(d.err)
		}
		return s.reconnect()
	}
	if d.err != nil {
		if s.conn == nil {
			if errors.Is(d.err, context.DeadlineExceeded) && time.Now().Before(s.recoverUntil) {
				// The old socket failed during a shorter soft rotation.
				return s.reconnect()
			}
			return s.rejectionError(d.err)
		}
		var hs *HandshakeError
		if errors.As(d.err, &hs) && hs.terminal() {
			s.rejected, s.rejectedAt = hs, d.ack
		}
		s.shim.log("WARN", fmt.Sprintf("WS shim keeping previous socket after rotation failure: %v", d.err))
		s.rotateAt = time.Now().Add(s.shim.cfg.RotateAfter)
		s.recoverUntil = time.Time{}
		return nil
	}
	s.install(d.conn, true, d.ack)
	return nil
}

func (s *wsSession) install(c *wsConn, resume bool, ack uint64) {
	if s.conn != nil {
		_ = s.conn.Close()
	}
	s.conn = c
	s.sr = selectiveRepair{offer: s.shim.cfg.Mode == ModeYcApigw}
	// The same ping doubles as the existing zero-position resume probe.
	s.busy, s.ping, s.pong = false, s.sr.offer, false
	s.rejected = nil
	s.tx.cursor = s.tx.base
	s.lastAckSent = ack
	s.stagedAck = ack
	s.writeAt, s.probeUntil = time.Time{}, time.Time{}
	if ack == s.rxAck {
		s.ackAt = time.Time{}
	}
	s.stallAt, s.stallProbe = time.Time{}, false
	now := time.Now()
	cfg := s.shim.cfg
	s.rotateAt = now.Add(cfg.RotateAfter)
	s.pingAt = now.Add(cfg.PingInterval)
	if resume && cfg.Mode == ModeYcApigw {
		if ack < s.rxAck {
			s.scheduleAck(now, true)
		}
		if n := len(s.rx.future); n > 0 {
			// Freeze the known suffix per connection. Another handoff must
			// not extend the current recovery budget.
			if s.replayTo == 0 {
				s.gapAt = minTime(s.recoverUntil, now.Add(cfg.replayTimeout))
			}
			s.replayTo = s.rx.future[n-1].end
		}
		if ack == 0 && (s.tx.sent != 0 || s.rx.highest() != 0) {
			s.ping = true
			s.probeUntil = minTime(s.recoverUntil, now.Add(cfg.replayTimeout))
		}
	} else if cfg.Mode == ModeRawWS {
		s.recoverUntil = time.Time{}
	}
	s.workers.Add(1)
	go s.readLoop(c)
	s.shim.log("INFO", fmt.Sprintf("WS shim connected (HTTP 101, %s, alpn=%s, mode=%s, resume=%t, ack=%d, tx_pending=%d)",
		c.tlsVersion, c.alpn, cfg.Mode, resume, ack, len(s.tx.pending)))
}

func due(now, deadline time.Time) bool {
	return !deadline.IsZero() && !now.Before(deadline)
}

func minTime(a, b time.Time) time.Time {
	if a.IsZero() || (!b.IsZero() && b.Before(a)) {
		return b
	}
	return a
}

func (s *wsSession) checkProgress(now time.Time) error {
	if due(now, s.gapAt) {
		if s.replayTo != 0 {
			return s.fail(fmt.Errorf("WS shim replay did not close RX gap (ack=%d)", s.rxAck))
		}
		s.gapAt = time.Time{}
		s.shim.log("WARN", fmt.Sprintf("WS shim recovering RX gap (ack=%d)", s.rxAck))
		return s.reconnect()
	}
	if s.conn == nil {
		return nil // redial has its own context deadline
	}
	if due(now, s.probeUntil) {
		return s.fail(errors.New("WS shim resume position unconfirmed"))
	}
	if due(now, s.stallAt) {
		if s.stallProbe {
			return s.fail(fmt.Errorf("WS shim TX ACK stalled (base=%d sent=%d)", s.tx.base, s.tx.sent))
		}
		s.stallProbe = true
		s.ping = true
		s.stallAt = now.Add(s.shim.cfg.replayTimeout)
	}
	if s.dialCancel == nil && due(now, s.rotateAt) {
		s.rotateAt = now.Add(s.shim.cfg.RotateAfter)
		s.rotate()
	}
	return nil
}

// Deadlines live in the owner loop. A timer wakeup never carries an action:
// only deadlines still current on the next iteration can change state.
func (s *wsSession) nextDeadline() time.Time {
	next := s.gapAt
	include := func(t time.Time) { next = minTime(next, t) }
	if s.conn != nil {
		include(s.stallAt)
		include(s.probeUntil)
		if !s.busy {
			write := s.pingAt
			if s.probeUntil.IsZero() {
				write = minTime(write, s.ackAt)
				write = minTime(write, s.repairDeadline())
			}
			if s.ping || s.pong || s.canSend() && (s.tx.cursor < s.tx.end() || s.canClose()) {
				write = s.writeAt
			} else if write.Before(s.writeAt) {
				write = s.writeAt
			}
			include(write)
		}
		if s.dialCancel == nil {
			include(s.rotateAt)
		}
	}
	return next
}

// Once either side has closed the bridge, only the local writer can make
// progress. Finish its outstanding write and any contiguous bytes admitted
// while the close frame was in flight. Never dispatch another WS frame here.
func (s *wsSession) drainRX() error {
	for s.rxAck < s.rx.ready {
		if payload := s.nextLocal(); payload != nil {
			select {
			case <-s.ctx.Done():
				return s.ctx.Err()
			case s.toLocal <- payload:
				s.rx.inFlight = true
			}
		}
		select {
		case <-s.ctx.Done():
			return s.ctx.Err()
		case w := <-s.delivery:
			if err := s.delivered(w); err != nil {
				return err
			}
		}
	}
	if len(s.rx.future) != 0 || len(s.rx.waiting.data) != 0 {
		return s.fail(fmt.Errorf("WS shim close with RX gap (ack=%d)", s.rxAck))
	}
	return nil
}

func (s *wsSession) lifecycleLoop() error {
	initial, err := s.dialOnce(s.ctx, false, 0)
	if err != nil {
		return fmt.Errorf("WS shim initial connect failed: %w", err)
	}
	s.install(initial, false, 0)
	s.workers.Add(1)
	go s.readLocal()
	if s.shim.cfg.Mode == ModeYcApigw {
		s.workers.Add(1)
		go s.writeLocal()
	}
	timer := time.NewTimer(time.Hour)
	defer timer.Stop()
	cfg := s.shim.cfg
	for s.ctx.Err() == nil {
		var writer chan<- []byte
		payload := s.nextLocal()
		if payload != nil {
			writer = s.toLocal
		}
		// Prefer a completed local write when taking an ACK snapshot.
		select {
		case w := <-s.delivery:
			if err := s.delivered(w); err != nil {
				return err
			}
			continue
		default:
		}
		now := time.Now()
		if err := s.checkProgress(now); err != nil {
			return err
		}
		s.dispatch(now)
		var local <-chan localRead
		if s.conn != nil && s.dialCancel == nil && s.probeUntil.IsZero() && s.tx.cursor == s.tx.end() && !s.localEOF {
			if len(s.tx.pending)+cfg.MaxRawChunkBytes <= cfg.txLimit {
				local = s.local
			} else if !s.stallProbe {
				s.ping = true
				s.stallProbe = true
				s.stallAt = now.Add(cfg.replayTimeout)
				continue
			}
		}
		if cfg.Mode == ModeYcApigw && s.conn != nil && s.tx.base < s.tx.sent && s.stallAt.IsZero() {
			s.stallAt = now.Add(cfg.replayTimeout)
		}
		var wake <-chan time.Time
		if next := s.nextDeadline(); !next.IsZero() {
			timer.Reset(time.Until(next))
			wake = timer.C
		}
		reads := s.reads
		if len(s.rx.waiting.data) > 0 {
			reads = nil
		}
		select {
		case writer <- payload:
			s.rx.inFlight = true
		case w := <-s.delivery:
			err = s.delivered(w)
		case <-s.ctx.Done():
			return nil
		case <-wake:
			continue
		case <-s.tunnel.move:
			if s.dialCancel != nil {
				s.movePending = true
				s.dialCancel() // await this generation's result before starting another dial
			}
			err = s.reconnect()
		case r := <-reads:
			err = s.receive(r)
		case w := <-s.writes:
			err = s.written(w)
		case d := <-s.dials:
			err = s.finishDial(d)
		case r := <-local:
			if r.err != nil && !errors.Is(r.err, io.EOF) {
				return fmt.Errorf("WS shim local TCP read failed: %w", r.err)
			}
			s.localEOF = r.err != nil
			err = s.tx.append(r.data)
			if !s.localEOF {
				s.localTaken <- struct{}{}
			}
		}
		if err == io.EOF {
			return nil
		}
		if err != nil {
			return err
		}
	}
	return nil
}
