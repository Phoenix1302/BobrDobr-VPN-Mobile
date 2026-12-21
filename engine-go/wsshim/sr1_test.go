package wsshim

import (
	"bytes"
	"encoding/json"
	"fmt"
	"io"
	"testing"
	"time"
)

// Inspect the wire object, including explicit zero and absence of seq/ack/d.
func (p *peer) expectRepair(from, to uint64) {
	p.t.Helper()
	op, data, err := serverReadMaskedFrame(p.rw)
	var fields map[string]json.RawMessage
	var req repairRequest
	if err != nil || op != opText || json.Unmarshal(data, &fields) != nil || len(fields) != 4 ||
		string(fields["gap_from"]) != fmt.Sprint(from) || string(fields["gap_to"]) != fmt.Sprint(to) ||
		json.Unmarshal(data, &req) != nil || req.Type != "nack" || req.SID != p.sid {
		p.t.Fatalf("expected only NACK [%d,%d): %v", from, to, err)
	}
}

func TestSR1Recovery(t *testing.T) {
	for _, tc := range []struct {
		name string
		sr   int
		lost int
	}{{"legacy", 0, 0}, {"first", 1, 0}, {"retry", 1, 1}, {"fallback", 1, 2}} {
		t.Run(tc.name, func(t *testing.T) {
			g := startGateway(t, Config{}, nil)
			p := g.next(nil, "")
			p.send(Envelope{Type: "pong", SR: tc.sr})
			p.send(Envelope{Type: "pong", Seq: 999999})
			const n = MaxRawChunkSize
			data := string(bytes.Repeat([]byte("0123456789abcdefg"), 3*n/17+1))[:3*n]
			p.data(0, data[:n])
			g.expectLocal(data[:n])
			if p.read("ack").Ack != n {
				t.Fatal("initial ACK")
			}
			// Start at the frame exposing the gap, end after TCP delivery.
			start := time.Now()
			p.data(2*n, data[2*n:])
			var first time.Time
			count := 0
			if tc.sr == 1 {
				for count < 2 {
					p.expectRepair(n, 2*n)
					count++
					if count == 1 {
						first = time.Now()
						if first.Sub(start) < repairDelay {
							t.Fatal("early NACK")
						}
					} else if time.Since(first) < repairRetry-5*time.Millisecond {
						t.Fatal("early retry")
					}
					if tc.lost < count {
						break
					}
					// Neither an unrelated ACK nor a duplicate resolves a gap.
					p.send(Envelope{Type: "ack"})
					p.data(2*n, data[2*n:])
				}
			}
			connects := int32(1)
			if tc.sr == 0 || tc.lost == 2 {
				// No additional frames on the original generation before EOF.
				if _, _, err := serverReadMaskedFrame(p.rw); err == nil {
					t.Fatal("unexpected extra control")
				}
				if elapsed := time.Since(start); elapsed < 1500*time.Millisecond || elapsed > 1750*time.Millisecond {
					t.Fatalf("fallback deadline: %v", elapsed)
				}
				p = g.next(p, fmt.Sprint(n))
				connects++
				p.send(Envelope{Type: "pong", SR: tc.sr, Seq: 3 * n})
			}
			p.data(n, data[n:2*n])
			g.expectLocal(data[n:])
			elapsed := time.Since(start)
			// The repaired chunk may be acknowledged before the next TCP
			// write finishes. Otherwise both writes share the final ACK.
			ack := p.read("ack").Ack
			if ack == 2*n {
				t.Logf("intermediate repair ACK=%d", ack)
				ack = p.read("ack").Ack
			}
			if ack != 3*n {
				t.Fatalf("expected cumulative ACK %d, got %d", 3*n, ack)
			}
			p.data(n, data[n:2*n])
			p.data(3*n, "!")
			g.expectLocal("!")
			p.send(Envelope{Type: "close", Code: 1000, Seq: 3*n + 1})
			g.expectClosed(connects)
			t.Logf("gap_to_tcp=%v nacks=%d reconnects=%d verified_bytes=%d", elapsed, count, connects-1, len(data)+1)
		})
	}
}

func TestSR1BlockedPrefix(t *testing.T) {
	g, _, p, _ := pipeSession(t, Config{ackDelay: time.Second})
	p.send(Envelope{Type: "pong", SR: 1})
	p.data(0, "abc")
	g.expectLocal("a") // net.Pipe is still writing bc; rxAck is zero.
	p.data(8, "ij")
	p.data(6, "gh")
	p.expectRepair(3, 6)
	p.data(3, "def")
	time.Sleep(repairRetry + 30*time.Millisecond)
	p.send(Envelope{Type: "ping"})
	if p.read("pong").Ack != 0 {
		t.Fatal("repair acknowledged before TCP")
	}
	g.expectLocal("bcdefghij")
	p.SetReadDeadline(time.Now().Add(250 * time.Millisecond))
	if p.read("ack").Ack != 10 {
		t.Fatal("gap closure ACK delayed")
	}
}

func TestSR1ZeroAndPendingAck(t *testing.T) {
	g := startGateway(t, Config{ackDelay: 180 * time.Millisecond}, nil)
	p := g.next(nil, "")
	p.send(Envelope{Type: "pong", SR: 1})
	p.data(2, "cd")
	p.expectRepair(0, 2)
	p.data(0, "abc")
	g.expectLocal("abcd")
	if p.read("ack").Ack != 4 {
		t.Fatal("overlap ACK")
	}
	p.data(4, "e")
	g.expectLocal("e")
	p.data(7, "h")
	p.expectRepair(5, 7)
	if p.read("ack").Ack != 5 {
		t.Fatal("NACK lost pending ACK")
	}
	p.data(6, "g")
	p.expectRepair(5, 6)
	p.data(5, "f")
	g.expectLocal("fgh")
	if p.read("ack").Ack != 8 {
		t.Fatal("retry ACK")
	}
}

func TestSR1Cancel(t *testing.T) {
	for _, kind := range []string{"reorder", "paced", "rotate", "move", "stop"} {
		t.Run(kind, func(t *testing.T) {
			cfg := Config{}
			if kind == "paced" {
				cfg.MinWriteGap = 250 * time.Millisecond
			}
			g := startGateway(t, cfg, nil)
			p := g.next(nil, "")
			p.send(Envelope{Type: "pong", SR: 1})
			p.data(2, "c")
			switch kind {
			case "paced":
				time.Sleep(150 * time.Millisecond) // due but still behind the offer
			case "reorder":
				time.Sleep(25 * time.Millisecond)
			default:
				p.expectRepair(0, 2)
				if kind == "stop" {
					if err := g.shim.Close(); err != nil {
						t.Fatal(err)
					}
					g.expectClosed(1)
					return
				}
				if kind == "rotate" {
					p.send(Envelope{Type: "rotate"})
				} else if !g.shim.TunnelFor(g.local.LocalAddr()).NetworkChanged() {
					t.Fatal("move")
				}
				p = g.next(p, "0")
				p.send(Envelope{Type: "pong", SR: 1, Seq: 3})
				time.Sleep(350 * time.Millisecond) // replay must not request a repair
			}
			p.data(0, "ab")
			g.expectLocal("abc")
			if p.read("ack").Ack != 3 {
				t.Fatal("stale request")
			}
			p.send(Envelope{Type: "ping"})
			if p.read("pong").Ack != 3 {
				t.Fatal("bad final ACK")
			}
		})
	}
}

func TestSR1GenerationAndIdle(t *testing.T) {
	s := &wsSession{shim: &Shim{cfg: Config{Mode: ModeYcApigw, gapTimeout: 1500 * time.Millisecond}}, sid: "unit", conn: &wsConn{}, pingAt: time.Now().Add(35 * time.Second)}
	old := &wsConn{}
	pong := func(c *wsConn, msg string) {
		t.Helper()
		if err := s.receive(wsRead{conn: c, opcode: opText, data: []byte(msg)}); err != nil {
			t.Fatal(err)
		}
	}
	const valid = `{"t":"pong","sid":"unit","sr":1,"seq":900}`
	pong(old, valid)
	pong(s.conn, `{"t":"pong","sr":1}`)
	pong(s.conn, `{"t":"pong","sid":"unit","sr":"1"}`)
	if s.sr.enabled || s.nextDeadline() != s.pingAt {
		t.Fatal("invalid negotiation")
	}
	if err := s.admit(8, []byte("i")); err != nil {
		t.Fatal(err)
	}
	end := s.gapAt
	if s.nextDeadline() != end {
		t.Fatal("legacy repair wakeup")
	}
	pong(s.conn, valid)
	first := s.nextDeadline()
	if delta := first.Sub(end.Add(repairDelay - s.shim.cfg.gapTimeout)); delta < 0 || delta > time.Millisecond {
		t.Fatal("late negotiation reset timer")
	}
	if err := s.admit(6, []byte("g")); err != nil {
		t.Fatal(err)
	}
	if s.nextDeadline() != first {
		t.Fatal("later range reset timer")
	}
	if err := s.written(wsWrite{conn: old, kind: "nack", err: io.ErrClosedPipe}); err != nil || s.nextDeadline() != first {
		t.Fatal("stale completion")
	}
	if err := s.admit(0, []byte("abc")); err != nil {
		t.Fatal(err)
	}
	if s.gapAt != end || s.rx.firstGap() != (rxRange{3, 6}) {
		t.Fatal("partial repair extended recovery")
	}
	if err := s.admit(3, []byte("defgh")); err != nil {
		t.Fatal(err)
	}
	if s.nextDeadline() != s.pingAt || s.rxAck != 0 || s.rx.ready != 9 {
		t.Fatal("idle or queued TCP data caused a wakeup")
	}
}
