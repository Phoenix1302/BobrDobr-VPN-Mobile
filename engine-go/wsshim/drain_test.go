package wsshim

import (
	"context"
	"io"
	"net"
	"strings"
	"testing"
	"time"
)

// Freeze the order of owner events: local FIN, dispatch close, receive
// late data, then complete the WS write. Use the real session TCP writer.
func TestLateRXDuringClose(t *testing.T) {
	for _, scenario := range []string{"tail", "inflight", "gap", "stop", "write-error"} {
		t.Run(scenario, func(t *testing.T) {
			local, reader := net.Pipe()
			shim := &Shim{ctx: context.Background(), cfg: Config{Mode: ModeYcApigw}}
			s := newWsSession(shim, local, "test")
			s.conn = &wsConn{}
			s.localEOF = true
			if !s.canClose() {
				t.Fatal("expected idle stream to allow close")
			}
			s.busy = true
			s.workers.Add(1)
			go s.writeLocal()
			defer func() {
				s.cancel()
				local.Close()
				reader.Close()
				s.workers.Wait()
			}()
			if err := s.admit(0, []byte("abc")); err != nil {
				t.Fatal(err)
			}
			want := "abc"
			if scenario == "inflight" {
				s.toLocal <- s.nextLocal()
				s.rx.inFlight = true
				if err := s.admit(3, []byte("def")); err != nil {
					t.Fatal(err)
				}
				want = "abcdef"
			}
			if scenario == "gap" {
				if err := s.admit(5, []byte("f")); err != nil {
					t.Fatal(err)
				}
			}
			done := make(chan error, 1)
			go func() { done <- s.written(wsWrite{conn: s.conn, kind: "close"}) }()
			if scenario == "write-error" {
				reader.Close()
			} else {
				if scenario == "stop" {
					want = "a" // keep the writer blocked on the remaining bytes
				}
				reader.SetReadDeadline(time.Now().Add(time.Second))
				buf := make([]byte, len(want))
				if _, err := io.ReadFull(reader, buf); err != nil || string(buf) != want {
					t.Fatalf("late RX %q, want %q: %v", buf, want, err)
				}
				if scenario == "stop" {
					s.cancel()
				}
			}
			select {
			case err := <-done:
				switch scenario {
				case "stop":
					if err != context.Canceled || s.closedLocally {
						t.Fatalf("Stop during drain: %v", err)
					}
				case "gap", "write-error":
					if err == nil || err == io.EOF || !s.recoverable || s.closedLocally {
						t.Fatalf("lost drain error: %v", err)
					}
					if scenario == "gap" && (s.rxAck != 3 || !strings.Contains(err.Error(), "RX gap")) {
						t.Fatalf("gap after prefix: ack=%d err=%v", s.rxAck, err)
					}
				default:
					if err != io.EOF || !s.closedLocally || s.rxAck != uint64(len(want)) {
						t.Fatalf("close before delivery: ack=%d err=%v", s.rxAck, err)
					}
				}
			case <-time.After(time.Second):
				t.Fatal("close blocked")
			}
		})
	}
}

func TestHalfClosePendingRX(t *testing.T) {
	for _, scenario := range []string{"sr1", "legacy", "timeout", "stop"} {
		t.Run(scenario, func(t *testing.T) {
			g := startGateway(t, Config{gapTimeout: 450 * time.Millisecond, replayTimeout: 400 * time.Millisecond}, nil)
			p := g.next(nil, "")
			tunnel := g.shim.TunnelFor(g.local.LocalAddr())
			if scenario == "sr1" || scenario == "stop" {
				p.send(Envelope{Type: "pong", SR: 1})
				p.data(2, "c")
			} else {
				p.send(Envelope{Type: "pong"})
				p.data(0, "abc")
				g.expectLocal("abc")
				if p.read("ack").Ack != 3 {
					t.Fatal("wrong prefix ACK")
				}
				p.data(5, "f")
			}
			// Ensure the future range was admitted before the local FIN.
			p.send(Envelope{Type: "ping"})
			p.read("pong")
			if err := g.local.(*net.TCPConn).CloseWrite(); err != nil {
				t.Fatal(err)
			}
			var final uint64
			connects := int32(1)
			if scenario == "sr1" || scenario == "stop" {
				p.expectRepair(0, 2)
				if scenario == "stop" {
					done := make(chan error, 1)
					go func() { done <- g.shim.Close() }()
					select {
					case err := <-done:
						if err != nil {
							t.Fatal(err)
						}
					case <-time.After(time.Second):
						t.Fatal("Stop waited for recovery")
					}
					g.expectClosed(1)
					return
				}
				p.data(0, "ab")
				g.expectLocal("abc")
				final = 3
			} else {
				p = g.next(p, "3")
				connects++
				if scenario == "timeout" {
					g.expectClosed(connects)
					reason, _, retry := tunnel.DisconnectResult(false)
					if !retry || !strings.Contains(reason, "RX gap") {
						t.Fatal("lost recovery error after half-close")
					}
					return
				}
				p.data(3, "de")
				g.expectLocal("def")
				final = 6
			}
			if p.read("ack").Ack != final || p.read("close").Ack != final {
				t.Fatal("close before final delivery")
			}
			g.expectClosed(connects)
		})
	}
}
