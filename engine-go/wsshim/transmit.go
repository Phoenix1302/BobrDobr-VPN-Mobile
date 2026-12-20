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
		if env.Seq != nil && *env.Seq < s.rxAck {
			return s.fail(errors.New("WS shim resumed upstream lost delivered RX history"))
		}
		for seq, data := range s.rxPending {
			if env.Seq != nil && *env.Seq < seq+uint64(len(data)) {
				return s.fail(errors.New("WS shim resumed upstream lost RX history"))
			}
		}
		s.probeUntil = time.Time{}
	}
	if s.tx.confirm(ack) {
		s.stallAt = time.Time{}
		s.stallProbe = false
		if s.dialCancel == nil && len(s.rxPending) == 0 {
			s.recoverUntil = time.Time{}
		}
	}
	return nil
}

// Dispatch at most one write per socket. Keep reading bridge events during
// pacing, a slow network write, a full TX window, and the entire replay.
func (s *wsSession) dispatch(now time.Time) {
	if s.conn == nil || s.busy {
		return
	}
	w := wsWrite{conn: s.conn, ack: s.rxAck}
	seq := s.tx.cursor
	var data []byte
	switch {
	case s.pong:
		w.kind = "pong"
		s.pong = false
	case s.ping || !now.Before(s.pingAt):
		w.kind = "ping"
		s.ping = false
		s.pingAt = now.Add(s.shim.cfg.PingInterval)
	case due(now, s.ackAt) && s.lastAckSent < s.rxAck:
		w.kind = "ack"
	case !s.probeUntil.IsZero() || s.dialCancel != nil:
		return
	case seq < s.tx.end():
		w.kind = "data"
		data = s.tx.pending[seq-s.tx.base:]
		data = data[:min(len(data), s.shim.cfg.MaxRawChunkBytes)]
		w.end = seq + uint64(len(data))
		s.tx.sent = max(s.tx.sent, w.end)
	case s.localEOF && s.tx.base == s.tx.end():
		w.kind = "close"
	default:
		return
	}
	s.busy = true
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
	env := Envelope{Type: w.kind, SID: s.sid, Seq: seq, Ack: w.ack}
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
	if w.kind == "close" {
		s.closedLocally = true
		return io.EOF
	}
	if w.err != nil {
		return s.reconnect()
	}
	if w.kind == "data" {
		s.tx.cursor = max(s.tx.cursor, w.end)
		if s.shim.cfg.Mode == ModeRawWS {
			s.tx.confirm(w.end)
			s.recoverUntil = time.Time{}
		}
	}
	s.lastAckSent = w.ack
	if w.ack == s.rxAck {
		s.ackAt = time.Time{}
	}
	return nil
}
