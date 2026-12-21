package wsshim

import (
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"time"
)

// pending covers [base, end). sent includes the in-flight write: the bridge
// can ACK it before WriteText returns. cursor is per socket, sent is not.
type txWindow struct {
	pending            []byte
	base, sent, cursor uint64
}

func (w *txWindow) end() uint64 { return w.base + uint64(len(w.pending)) }

func (w *txWindow) append(data []byte) error {
	if w.end()+uint64(len(data)) < w.end() {
		return errors.New("WS shim TX seq overflow")
	}
	w.pending = append(w.pending, data...)
	return nil
}

func (w *txWindow) confirm(ack uint64) bool {
	if ack <= w.base || ack > w.sent {
		return false
	}
	w.pending = w.pending[ack-w.base:]
	w.base = ack
	w.cursor = max(w.cursor, ack)
	return true
}

func (s *wsSession) acceptAck(env incoming) error {
	if env.Ack == nil {
		return nil
	}
	ack := *env.Ack
	if !s.probeUntil.IsZero() && env.Type == "pong" {
		// With CONNECT ack=0, a new upstream may have replaced the old one.
		// Never send a suffix to a bridge that needs a discarded prefix.
		if ack < s.tx.base || ack > s.tx.sent {
			return s.fail(fmt.Errorf("WS shim inconsistent resume ACK (ack=%d base=%d sent=%d)", ack, s.tx.base, s.tx.sent))
		}
		if ack == 0 && (env.Seq == nil || *env.Seq == 0) {
			return s.fail(errors.New("WS shim cannot distinguish a new upstream from the previous stream at offset zero"))
		}
		if env.Seq != nil && *env.Seq < s.rx.highest() {
			return s.fail(errors.New("WS shim resumed upstream lost RX history"))
		}
		s.probeUntil = time.Time{}
	}
	if s.tx.confirm(ack) {
		s.stallAt = time.Time{}
		s.stallProbe = false
		// TX credit may arrive before the pong confirming a zero-offset resume.
		if s.canSend() && len(s.rx.future) == 0 {
			s.recoverUntil = time.Time{}
		}
	}
	return nil
}

// A repair request carries no ACK or upload cursor. In particular, a
// gap starting at zero must not disappear through omitempty.
type repairRequest struct {
	Type string `json:"t"`
	SID  string `json:"sid"`
	From uint64 `json:"gap_from"`
	To   uint64 `json:"gap_to"`
}

const ackThreshold = 64 * 1024

func (s *wsSession) scheduleAck(now time.Time, immediate bool) {
	// An in-flight snapshot can cover the preceding tail. Its failure
	// triggers CONNECT using the actual delivered position, never stagedAck.
	base := s.lastAckSent
	if s.busy {
		base = s.stagedAck
	}
	if s.rxAck <= base {
		return
	}
	if immediate || s.rxAck-base >= ackThreshold {
		s.ackAt = minTime(s.ackAt, now)
	} else if s.ackAt.IsZero() {
		s.ackAt = now.Add(s.shim.cfg.ackDelay)
	}
}

func (s *wsSession) canSend() bool { return s.probeUntil.IsZero() && s.dialCancel == nil }

func (s *wsSession) canClose() bool {
	// A local FIN ends uploads only. Bytes beyond a hole still belong to
	// the reader: allow SR1 or replay to finish before closing the bridge.
	return s.localEOF && s.tx.base == s.tx.end() && s.rxAck == s.rx.ready &&
		!s.rx.inFlight && len(s.rx.future) == 0 && len(s.rx.waiting.data) == 0
}

// Dispatch at most one write per socket. Keep reading bridge events during
// pacing, a slow network write, a full TX window, and the entire replay.
func (s *wsSession) dispatch(now time.Time) {
	if s.conn == nil || s.busy {
		return
	}
	// Defer choosing the frame until pacing permits it, so a pong can
	// overtake unsent data and we piggyback the latest delivered position.
	if !s.writeAt.IsZero() {
		if now.Before(s.writeAt) {
			return
		}
		s.writeAt = time.Time{}
	}
	w := wsWrite{conn: s.conn, ack: s.rxAck}
	if !s.probeUntil.IsZero() {
		w.ack = s.lastAckSent
	}
	seq := s.tx.cursor
	var data []byte
	switch {
	case s.pong:
		w.kind = "pong"
		s.pong = false
	case s.ping || !now.Before(s.pingAt):
		w.kind = "ping"
		w.offer, s.sr.offer = s.sr.offer, false
		s.ping = false
		s.pingAt = now.Add(s.shim.cfg.PingInterval)
	case due(now, s.repairDeadline()):
		// Choose the live range only after pacing, never queue a stale
		// request behind a busy writer. ACK scheduling stays independent.
		w.kind = "nack"
		w.gap = s.rx.firstGap()
		w.ack = s.lastAckSent
	case seq < s.tx.end() && s.canSend():
		w.kind = "data"
		data = s.tx.pending[seq-s.tx.base:]
		data = data[:min(len(data), s.shim.cfg.MaxRawChunkBytes)]
		w.end = seq + uint64(len(data))
		s.tx.sent = max(s.tx.sent, w.end)
	case due(now, s.ackAt) && s.lastAckSent < s.rxAck && s.probeUntil.IsZero():
		w.kind = "ack"
	case s.canSend() && s.canClose():
		w.kind = "close"
	default:
		return
	}
	s.busy = true
	s.stagedAck = w.ack
	if w.kind != "nack" && w.ack == s.rxAck {
		s.ackAt = time.Time{}
	}
	s.workers.Add(1)
	go func() {
		defer s.workers.Done()
		w.err = s.writeFrame(w, seq, data)
		select {
		case s.writes <- w:
		case <-w.conn.closed:
		case <-s.ctx.Done():
		}
	}()
}

func (s *wsSession) writeFrame(w wsWrite, seq uint64, data []byte) error {
	if s.shim.cfg.Mode == ModeRawWS {
		switch w.kind {
		case "data":
			return w.conn.WriteBinary(data)
		case "ping":
			return w.conn.WritePing(nil)
		case "close":
			return w.conn.WriteClose(1000)
		}
		return nil
	}
	if w.kind == "nack" {
		frame, err := json.Marshal(repairRequest{Type: w.kind, SID: s.sid, From: w.gap.start, To: w.gap.end})
		if err != nil {
			return err
		}
		return w.conn.WriteText(frame)
	}
	env := Envelope{Type: w.kind, SID: s.sid, Seq: seq, Ack: w.ack}
	if w.offer {
		env.SR = 1
	}
	if w.kind == "data" {
		env.Data = base64.StdEncoding.EncodeToString(data)
	} else if w.kind == "close" {
		env.Code = 1000
	}
	frame, err := json.Marshal(env)
	if err != nil {
		return err
	}
	return w.conn.WriteText(frame)
}

func (s *wsSession) written(w wsWrite) error {
	if w.conn != s.conn {
		return nil
	}
	s.busy = false
	if w.err != nil {
		return s.reconnect()
	}
	if w.kind == "close" {
		if err := s.drainRX(); err != nil {
			return err
		}
		s.closedLocally = true
		return io.EOF
	}
	if w.kind == "data" {
		s.tx.cursor = max(s.tx.cursor, w.end)
		if s.shim.cfg.Mode == ModeRawWS {
			s.tx.confirm(w.end)
			s.recoverUntil = time.Time{}
		}
	}
	now := time.Now()
	if s.shim.cfg.Mode == ModeYcApigw {
		s.writeAt = now.Add(s.shim.cfg.MinWriteGap)
	}
	if w.kind == "nack" {
		// A repair or the original may arrive before WriteText returns.
		if gap := s.rx.firstGap(); gap.end > gap.start && gap.start == w.gap.start {
			s.sr.attempts++
			s.sr.next = time.Time{}
			if s.sr.attempts == 1 {
				s.sr.next = now.Add(repairRetry)
			}
		}
		return nil
	}
	s.lastAckSent = w.ack
	if w.ack == s.rxAck {
		s.ackAt = time.Time{}
	}
	return nil
}
