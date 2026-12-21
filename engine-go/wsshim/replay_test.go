package wsshim

import (
	"strings"
	"testing"
	"time"
)

func TestResumeBudgetUntilConfirmed(t *testing.T) {
	for _, frame := range []string{`{"t":"pong"}`, `{"t":"ack","ack":1}`} {
		t.Run(frame, func(t *testing.T) {
			deadline := time.Now().Add(time.Second)
			s := &wsSession{
				shim: &Shim{cfg: Config{Mode: ModeYcApigw}}, conn: &wsConn{},
				tx:         txWindow{sent: 1, base: 1, cursor: 1},
				probeUntil: deadline, recoverUntil: deadline,
			}
			if strings.Contains(frame, `"ack"`) {
				s.tx = txWindow{sent: 1, pending: []byte("x")}
			}
			if err := s.receive(wsRead{conn: s.conn, opcode: opText, data: []byte(frame)}); err != nil {
				t.Fatal(err)
			}
			if s.recoverUntil != deadline || s.canSend() || s.tx.base != 1 {
				t.Fatal("unconfirmed resume reset grace, allowed sending or lost TX credit")
			}
			if err := s.receive(wsRead{conn: s.conn, opcode: opText, data: []byte(`{"t":"pong","ack":1}`)}); err != nil {
				t.Fatal(err)
			}
			if !s.canSend() || !s.recoverUntil.IsZero() {
				t.Fatal("valid pong did not finish recovery")
			}
		})
	}
}

func TestReplayMultipleHoles(t *testing.T) {
	g := startGateway(t, Config{}, nil)
	p := g.next(nil, "")
	p.data(0, "a")
	g.expectLocal("a")
	p.read("ack")
	p.data(2, "c")
	p.data(4, "e")
	p.data(6, "g")
	p.send(Envelope{Type: "rotate"})
	q := g.next(p, "1")
	q.send(Envelope{Type: "pong", SR: 1, Seq: 7})
	q.data(1, "b")
	g.expectLocal("bc")
	if q.read("ack").Ack != 3 {
		t.Fatal("wrong replay prefix")
	}
	q.data(2, "c")
	// The next, independent gap must not move the old replay boundary.
	q.data(9, "j")
	time.Sleep(160 * time.Millisecond)
	q.send(Envelope{Type: "ping"})
	if q.read("pong").Ack != 3 {
		t.Fatal("unexpected progress during replay")
	}
	q.data(3, "d")
	g.expectLocal("de")
	if q.read("ack").Ack != 5 {
		t.Fatal("wrong second prefix")
	}
	q.data(5, "f")
	g.expectLocal("fg")
	if q.read("ack").Ack != 7 {
		t.Fatal("wrong replay ACK")
	}
	q.expectRepair(7, 9)
	q.data(7, "hi")
	g.expectLocal("hij")
	if q.read("ack").Ack != 10 {
		t.Fatal("fresh gap not recovered")
	}
	q.send(Envelope{Type: "close", Code: 1000, Seq: 10})
	g.expectClosed(2)
}

func TestReplayKeepsDeadline(t *testing.T) {
	g := startGateway(t, Config{gapTimeout: 220 * time.Millisecond, replayTimeout: 1200 * time.Millisecond}, nil)
	p := g.next(nil, "")
	p.data(0, "a")
	g.expectLocal("a")
	p.read("ack")
	p.data(2, "c")
	p.data(4, "e")
	p.send(Envelope{Type: "rotate"})
	q := g.next(p, "1")
	q.data(1, "b")
	g.expectLocal("bc")
	q.read("ack")
	time.Sleep(330 * time.Millisecond)
	q.data(3, "d")
	g.expectLocal("de")
	if q.read("ack").Ack != 5 || g.count.Load() != 2 {
		t.Fatal("replay replaced by a fresh reconnect")
	}
}

func TestReplayHandoffPreservesDeadline(t *testing.T) {
	g := startGateway(t, Config{replayTimeout: 800 * time.Millisecond}, nil)
	p := g.next(nil, "")
	tunnel := g.shim.TunnelFor(g.local.LocalAddr())
	p.data(0, "a")
	g.expectLocal("a")
	p.read("ack")
	p.data(2, "c")
	p.data(4, "e")
	p.send(Envelope{Type: "rotate"})
	q := g.next(p, "1")
	start := time.Now()
	q.send(Envelope{Type: "pong", SR: 1, Seq: 5})
	q.data(1, "b")
	g.expectLocal("bc")
	if q.read("ack").Ack != 3 {
		t.Fatal("unexpected replay position")
	}
	time.Sleep(400 * time.Millisecond)
	if !tunnel.NetworkChanged() {
		t.Fatal("handoff refused")
	}
	r := g.next(q, "3")
	r.send(Envelope{Type: "pong", SR: 1, Seq: 5})
	if _, _, err := serverReadMaskedFrame(r.rw); err == nil {
		t.Fatal("unexpected control during replay")
	}
	g.expectClosed(3)
	if elapsed := time.Since(start); elapsed < 700*time.Millisecond || elapsed > 1050*time.Millisecond {
		t.Fatalf("handoff changed replay budget: %v", elapsed)
	}
	reason, _, retry := tunnel.DisconnectResult(false)
	if !retry || !strings.Contains(reason, "replay did not close RX gap") {
		t.Fatal("missing replay error")
	}
}
