package wsshim

import (
	"fmt"
	"io"
	"time"
)

type rxRange struct{ start, end uint64 }

// ready includes the prefix borrowed by the TCP writer. Only a later
// accepted range proves a hole; neither rxAck nor a pong's seq does.
func (q *rxQueue) firstGap() rxRange {
	if len(q.future) == 0 || q.future[0].start <= q.ready {
		return rxRange{}
	}
	return rxRange{q.ready, q.future[0].start}
}

type rxChunk struct {
	seq  uint64
	data []byte
}

// The owner stores both the contiguous queue and reordered data in a single
// bounded byte ring. The local writer borrows a slice of the contiguous prefix;
// admission never overwrites that prefix until the writer reports completion.
// Gaps are described by sorted, disjoint ranges beyond ready, with no payload
// copies for duplicates. One receive message can wait outside the ring.
type rxQueue struct {
	ring    []byte
	ready   uint64
	future  []rxRange
	waiting rxChunk
	// End offsets of repaired holes, in delivery order. Several can close
	// while one local write is blocked. Bound metadata independently of RX.
	gapACKs       []uint64
	urgentThrough uint64
	inFlight      bool
}

func (q *rxQueue) markGap(end uint64) {
	if len(q.gapACKs) == DefaultMaxRxReorderChunks || q.urgentThrough != 0 {
		// For an unusually dense backlog, ACK each completed write after
		// the exact markers run out, only until the last repair is delivered.
		q.urgentThrough = end
		return
	}
	q.gapACKs = append(q.gapACKs, end)
}

func (q *rxQueue) crossedGap(ack uint64) bool {
	n := 0
	for n < len(q.gapACKs) && q.gapACKs[n] <= ack {
		n++
	}
	if n > 0 {
		remaining := copy(q.gapACKs, q.gapACKs[n:])
		q.gapACKs = q.gapACKs[:remaining]
	}
	if q.urgentThrough != 0 && len(q.gapACKs) == 0 {
		if ack >= q.urgentThrough {
			q.urgentThrough = 0
		}
		return true
	}
	return n > 0
}

func (q *rxQueue) pendingBytes(ack uint64) int {
	n := int(q.ready-ack) + len(q.waiting.data)
	for _, r := range q.future {
		n += int(r.end - r.start)
	}
	return n
}

func (s *wsSession) nextLocal() []byte {
	if s.rx.inFlight || s.rxAck == s.rx.ready {
		return nil
	}
	start := int(s.rxAck % uint64(len(s.rx.ring)))
	size := min(int(s.rx.ready-s.rxAck), len(s.rx.ring)-start, MaxRawChunkSize)
	return s.rx.ring[start : start+size]
}

func (s *wsSession) receiveLegacyData(seq uint64, raw []byte) error {
	if err := s.admit(seq, raw); err != nil {
		return err
	}
	for s.rxAck < s.rx.ready {
		if err := s.delivered(s.writeTCP(s.nextLocal())); err != nil {
			return err
		}
	}
	return nil
}

func (q *rxQueue) highest() uint64 {
	end := q.ready
	if n := len(q.future); n > 0 {
		end = q.future[n-1].end
	}
	return max(end, q.waiting.seq+uint64(len(q.waiting.data)))
}

func (q *rxQueue) copyIn(seq uint64, data []byte) {
	if q.ring == nil {
		q.ring = make([]byte, DefaultMaxRxReorderBytes)
	}
	pos := int(seq % uint64(len(q.ring)))
	n := copy(q.ring[pos:], data)
	copy(q.ring, data[n:])
}

// admit preserves bytes already in the ring. At most one suffix waits for
// space; not granting the next WS read propagates backpressure without
// blocking the owner. The server's 384 KiB byte window fits entirely in the
// ring, so normal YC ping/rotate traffic can still be read when TCP is paused.
func (s *wsSession) admit(seq uint64, raw []byte) error {
	q := &s.rx
	end := seq + uint64(len(raw))
	if end < seq {
		return fmt.Errorf("WS shim RX seq overflow")
	}
	if end <= q.ready {
		s.rxDupCount++
		return nil
	}
	if seq < q.ready {
		raw = raw[q.ready-seq:]
		seq = q.ready
		s.rxDupCount++
	}
	if seq-q.ready > DefaultMaxRxLookahead {
		return fmt.Errorf("WS shim RX gap exceeded lookahead (seq=%d, ready=%d)", seq, q.ready)
	}
	space := uint64(DefaultMaxRxReorderBytes) - min(seq-s.rxAck, uint64(DefaultMaxRxReorderBytes))
	if uint64(len(raw)) > space {
		// A future range outside the ring cannot be parked if it requires
		// frames behind it to make space. Reject that invalid lookahead.
		if seq > q.ready && end-q.ready > DefaultMaxRxReorderBytes {
			return fmt.Errorf("WS shim RX range exceeded lookahead")
		}
		if seq > q.ready {
			q.waiting = rxChunk{seq, raw}
			return nil
		}
		q.waiting = rxChunk{seq + space, raw[space:]}
		raw = raw[:space]
		end = seq + space
	}
	if len(raw) == 0 {
		return nil
	}

	// Find the ranges touching this frame; copy only previously unseen holes.
	first := 0
	for first < len(q.future) && q.future[first].end < seq {
		first++
	}
	last, cursor := first, seq
	for last < len(q.future) && q.future[last].start <= end {
		r := q.future[last]
		if cursor < r.start {
			q.copyIn(cursor, raw[cursor-seq:r.start-seq])
		}
		cursor = max(cursor, r.end)
		last++
	}
	if cursor < end {
		q.copyIn(cursor, raw[cursor-seq:])
	}
	merged := rxRange{seq, max(end, cursor)}
	if first < last {
		merged.start = min(seq, q.future[first].start)
		if last == first+1 && merged == q.future[first] {
			s.rxDupCount++
			return nil
		}
	}
	if merged.start == q.ready {
		// Advancing the contiguous prefix invalidates the previous request,
		// even for a partial repair. Do not extend the reconnect deadline.
		s.sr.next = time.Time{}
		s.sr.attempts = 0
		q.ready = merged.end
		if last > 0 {
			// Each previously buffered range starts exactly where a hole
			// ends. Its own bytes may be delayed by a later TCP write.
			for _, r := range q.future[:last] {
				q.markGap(r.start)
			}
			q.future = q.future[last:]
			if len(q.future) == 0 {
				q.future = nil
			}
			// A replay can span several holes. Do not rearm SR1 or replace
			// the replay deadline when just the first one closes.
			if q.ready >= s.replayTo {
				s.gapAt = time.Time{}
				s.replayTo = 0
			}
		}
	} else {
		if first == last {
			if len(q.future) == DefaultMaxRxReorderChunks {
				return fmt.Errorf("WS shim RX reorder range limit exceeded")
			}
			q.future = append(q.future, rxRange{})
			copy(q.future[first+1:], q.future[first:])
		} else {
			copy(q.future[first+1:], q.future[last:])
			q.future = q.future[:len(q.future)-(last-first-1)]
		}
		q.future[first] = merged
		s.rxOooCount++
	}
	if len(q.future) > 0 && s.conn != nil && s.replayTo == 0 {
		if s.gapAt.IsZero() {
			now := time.Now()
			s.gapAt = now.Add(s.shim.cfg.gapTimeout)
			s.sr.next = now.Add(repairDelay)
		} else if s.sr.attempts == 0 && s.sr.next.IsZero() {
			s.sr.next = time.Now().Add(repairDelay)
		}
	}
	return nil
}

type localWrite struct {
	n   int
	err error
}

func (s *wsSession) writeLocal() {
	defer s.workers.Done()
	for {
		select {
		case <-s.ctx.Done():
			return
		case data := <-s.toLocal:
			result := s.writeTCP(data)
			select {
			case s.delivery <- result:
			case <-s.ctx.Done():
				return
			}
			if result.err != nil {
				return
			}
		}
	}
}

func (s *wsSession) writeTCP(data []byte) (result localWrite) {
	_ = s.tcpConn.SetWriteDeadline(time.Now().Add(15 * time.Second))
	for result.n < len(data) {
		n, err := s.tcpConn.Write(data[result.n:])
		result.n += n
		if err != nil {
			result.err = err
			break
		}
		if n == 0 {
			result.err = io.ErrNoProgress
			break
		}
	}
	return result
}

func (s *wsSession) delivered(w localWrite) error {
	s.rx.inFlight = false
	if w.n > 0 {
		s.rxAck += uint64(w.n)
		now := time.Now()
		immediate := s.rx.crossedGap(s.rxAck)
		if s.shim.cfg.Mode == ModeYcApigw {
			s.scheduleAck(now, immediate)
		}
		if s.dialCancel == nil && len(s.rx.future) == 0 && s.probeUntil.IsZero() {
			s.recoverUntil = time.Time{}
		}
	}
	if w.err != nil {
		return s.fail(fmt.Errorf("WS shim local TCP write error: %w", w.err))
	}
	if len(s.rx.waiting.data) != 0 {
		waiting := s.rx.waiting
		s.rx.waiting = rxChunk{}
		return s.admit(waiting.seq, waiting.data)
	}
	return nil
}
