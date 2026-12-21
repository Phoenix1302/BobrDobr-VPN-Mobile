package wsshim

import (
	"strings"
	"testing"
	"time"
)

func TestGapACKBeforeBlockedSuffix(t *testing.T) {
	g, _, p, _ := pipeSession(t, Config{ackDelay: time.Second})
	p.send(Envelope{Type: "pong", SR: 1})
	const n = MaxRawChunkSize
	prefix := strings.Repeat("a", n)
	suffix := strings.Repeat("b", n)
	p.data(n, suffix)
	p.expectRepair(0, n)
	p.data(0, prefix)
	g.expectLocal(prefix)
	start := time.Now()
	p.SetReadDeadline(start.Add(300 * time.Millisecond))
	if p.read("ack").Ack != n {
		t.Fatal("ACK crossed blocked suffix")
	}
	t.Logf("repaired prefix ACK after %v", time.Since(start))
	g.expectLocal(suffix)
	p.SetReadDeadline(time.Now().Add(2 * time.Second))
	if p.read("ack").Ack != 2*n {
		t.Fatal("suffix ACK lost")
	}
}

func TestQueuedGapACKs(t *testing.T) {
	s := &wsSession{shim: &Shim{cfg: Config{Mode: ModeYcApigw, ackDelay: time.Hour}}, conn: &wsConn{}}
	for _, off := range []uint64{2, 5, 8, 0, 3, 6} {
		chunk := "c"
		if off%3 == 0 {
			chunk = "ab"
		}
		if err := s.admit(off, []byte(chunk)); err != nil {
			t.Fatal(err)
		}
	}
	for _, n := range []int{2, 3, 3} {
		if err := s.delivered(localWrite{n: n}); err != nil {
			t.Fatal(err)
		}
		if !due(time.Now(), s.ackAt) {
			t.Fatalf("deferred gap ACK at %d", s.rxAck)
		}
		if err := s.written(wsWrite{conn: s.conn, kind: "ack", ack: s.rxAck}); err != nil {
			t.Fatal(err)
		}
	}
	if err := s.delivered(localWrite{n: 1}); err != nil {
		t.Fatal(err)
	}
	if s.ackAt.IsZero() || due(time.Now(), s.ackAt) {
		t.Fatal("ordinary tail should use delayed ACK")
	}
}

func TestGapACKBacklog(t *testing.T) {
	var q rxQueue
	const limit = DefaultMaxRxReorderChunks
	for i := 1; i <= limit+3; i++ {
		q.markGap(uint64(2 * i))
	}
	if len(q.gapACKs) > limit || q.crossedGap(1) {
		t.Fatal("unbounded markers or premature ACK")
	}
	if !q.crossedGap(2*limit) || !q.crossedGap(2*limit+4) || !q.crossedGap(2*limit+6) {
		t.Fatal("lost ACK during drain")
	}
	if q.crossedGap(2*limit + 7) {
		t.Fatal("urgent ACK persisted after drain")
	}
}
