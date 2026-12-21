package wsshim

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math/rand"
	"net"
	"net/http"
	"runtime"
	"sync/atomic"
	"testing"
	"time"
)

// Replace the loopback end with an unbuffered pipe so a paused reader really
// blocks Write, independently of the host's TCP autotuning and kernel buffers.
func pipeSession(t *testing.T, cfg Config) (*gateway, *wsSession, *peer, <-chan struct{}) {
	g := startGateway(t, cfg, nil)
	initial := g.next(nil, "")
	initial.send(Envelope{Type: "close", Code: 1000})
	g.expectClosed(1)
	_ = g.local.Close()
	var local net.Conn
	local, g.local = net.Pipe()
	sid, err := GenerateSID()
	if err != nil {
		t.Fatal(err)
	}
	s := newWsSession(g.shim, local, sid)
	done := make(chan struct{})
	go func() { s.run(); close(done) }()
	t.Cleanup(func() {
		s.cancel()
		g.local.Close()
		select {
		case <-done:
		case <-time.After(time.Second):
			t.Error("writer still live after stop")
		}
	})
	p := g.next(nil, "")
	p.SetDeadline(time.Now().Add(10 * time.Second))
	return g, s, p, done
}

func TestPausedWriter(t *testing.T) {
	for _, pause := range []time.Duration{500 * time.Millisecond, 3 * time.Second} {
		t.Run(pause.String(), func(t *testing.T) {
			g, s, p, _ := pipeSession(t, Config{})
			const n = 16 * MaxRawChunkSize
			data := make([]byte, n)
			rand.New(rand.NewSource(8)).Read(data)
			// The first write is partially consumed but net.Pipe.Write has not
			// returned. CONNECT and Pong must still use zero, even across rotation.
			p.data(0, string(data[:MaxRawChunkSize]))
			g.expectLocal(string(data[:11]))
			start := time.Now()
			for i := 15; i > 0; i-- {
				p.data(uint64(i*MaxRawChunkSize), string(data[i*MaxRawChunkSize:(i+1)*MaxRawChunkSize]))
			}
			p.data(5, string(data[5:1024]))
			p.send(Envelope{Type: "ping"})
			p.SetReadDeadline(time.Now().Add(400 * time.Millisecond))
			if p.read("pong").Ack != 0 {
				t.Fatal("ACK crossed blocked write")
			}
			if pause == 500*time.Millisecond {
				p.send(Envelope{Type: "rotate"})
			} else if !s.tunnel.NetworkChanged() {
				t.Fatal("move not accepted")
			}
			q := g.next(p, "0")
			q.SetDeadline(time.Now().Add(8 * time.Second))
			q.send(Envelope{Type: "pong", Seq: n, SR: 1})
			q.data(0, string(data[:MaxRawChunkSize]))
			q.data(n-15, string(data[n-15:])+"tail")
			q.send(Envelope{Type: "ping"})
			if q.read("pong").Ack != 0 {
				t.Fatal("premature ACK after reconnect")
			}
			time.Sleep(time.Until(start.Add(pause)))
			q.send(Envelope{Type: "ping"})
			if q.read("pong").Ack != 0 {
				t.Fatal("unexpected gap recovery")
			}
			q.send(Envelope{Type: "close", Code: 1000, Seq: n + 4})
			g.expectLocal(string(data[11:]) + "tail")
			g.expectClosed(3)
		})
	}
}

func TestSaturatedQueueAndStop(t *testing.T) {
	for _, stop := range []bool{false, true} {
		t.Run(fmt.Sprint(stop), func(t *testing.T) {
			g, s, p, done := pipeSession(t, Config{})
			source := make([]byte, DefaultMaxRxReorderBytes+2*MaxRawChunkSize)
			rand.New(rand.NewSource(1)).Read(source)
			for off := 0; off < len(source); off += MaxRawChunkSize {
				p.data(uint64(off), string(source[off:min(len(source), off+MaxRawChunkSize)]))
			}
			if stop {
				g.expectLocal(string(source[:1]))
				s.cancel()
				select {
				case <-done:
				case <-time.After(time.Second):
					t.Fatal("Stop blocked")
				}
				return
			}
			p.send(Envelope{Type: "close", Code: 1000, Seq: uint64(len(source))})
			g.expectLocal(string(source))
			g.expectClosed(2)
			if s.tunnel.result.Load().reason != "" {
				t.Fatal("failed to drain")
			}
		})
	}
}

type shortConn struct {
	net.Conn
	written bytes.Buffer
	limit   int
}

func (c *shortConn) Write(data []byte) (int, error) {
	n, _ := c.written.Write(data[:min(3, len(data), c.limit-c.written.Len())])
	if c.written.Len() == c.limit {
		return n, io.ErrClosedPipe
	}
	return n, nil
}
func TestPartialDelivery(t *testing.T) {
	for _, limit := range []int{5, 20} {
		a, b := net.Pipe()
		defer a.Close()
		defer b.Close()
		c := &shortConn{Conn: a, limit: limit}
		s := newWsSession(&Shim{ctx: context.Background(), cfg: Config{Mode: ModeYcApigw}}, c, "test")
		defer s.cancel()
		data := []byte("0123456789")
		if err := s.admit(0, data); err != nil {
			t.Fatal(err)
		}
		err := s.delivered(s.writeTCP(s.nextLocal()))
		n := min(limit, len(data))
		if errors.Is(err, io.ErrClosedPipe) != (limit < len(data)) || s.rxAck != uint64(n) || !bytes.Equal(c.written.Bytes(), data[:n]) || !bytes.Equal(s.nextLocal(), data[n:]) {
			t.Fatal("partial delivery mismatch")
		}
	}
}

func TestAckDeadlinesAndCredit(t *testing.T) {
	s := &wsSession{shim: &Shim{cfg: Config{Mode: ModeYcApigw, ackDelay: 50 * time.Millisecond}}, conn: &wsConn{}, rxAck: 1}
	start := time.Now()
	s.scheduleAck(start, false)
	s.rxAck = ackThreshold - 1
	s.scheduleAck(start.Add(40*time.Millisecond), false)
	if !s.ackAt.Equal(start.Add(50 * time.Millisecond)) {
		t.Fatal("tail extended")
	}
	s.rxAck++
	s.scheduleAck(start.Add(41*time.Millisecond), false)
	if !due(start.Add(41*time.Millisecond), s.ackAt) || s.lastAckSent != 0 {
		t.Fatal("wrong threshold or sent position")
	}
	s.busy = true
	s.stagedAck = s.rxAck
	s.ackAt = time.Time{}
	s.rxAck++
	s.scheduleAck(start, false)
	if err := s.written(wsWrite{conn: s.conn, ack: ackThreshold, kind: "pong"}); err != nil || s.lastAckSent != ackThreshold || !s.ackAt.Equal(start.Add(50*time.Millisecond)) {
		t.Fatal("inflight tail lost")
	}
	s.pingAt = start.Add(35 * time.Second)
	s.ackAt = time.Time{}
	s.writeAt = start.Add(4 * time.Millisecond)
	if s.nextDeadline() != s.pingAt {
		t.Fatal("idle pacing wakeup")
	}
	for _, gap := range []bool{true, false} {
		g := startGateway(t, Config{ackDelay: time.Second}, nil)
		p := g.next(nil, "")
		n := ackThreshold
		if gap {
			p.data(2, "cd")
			p.data(0, "abc")
			g.expectLocal("abcd")
			n = 4
		} else {
			for off := 0; off < n; off += 16384 {
				p.data(uint64(off), string(make([]byte, 16384)))
			}
			g.expectLocal(string(make([]byte, n)))
		}
		p.SetReadDeadline(time.Now().Add(300 * time.Millisecond))
		if p.read("ack").Ack != uint64(n) {
			t.Fatal("missing prompt ACK")
		}
		p.data(0, "ab")
		p.send(Envelope{Type: "ping"})
		if p.read("pong").Ack != uint64(n) {
			t.Fatal("duplicate changed position")
		}
	}
}

func TestBidirectionalWindows(t *testing.T) {
	for _, width := range []int{1, 4, 6, 8} {
		t.Run(fmt.Sprint(width), func(t *testing.T) {
			g := startGateway(t, Config{}, nil)
			p := g.next(nil, "")
			if width > 1 {
				p.send(Envelope{Type: "pong", SR: 1})
			} else {
				p.send(Envelope{Type: "pong"})
			}
			const size = 8192
			const total = 96 * size
			src := make([]byte, total*2)
			rand.New(rand.NewSource(11)).Read(src)
			up, down := src[:total], src[total:]
			got := make([]byte, total)
			done := make(chan error, 2)
			g.local.SetDeadline(time.Now().Add(6 * time.Second))
			p.SetDeadline(time.Now().Add(6 * time.Second))
			go func() { _, err := g.local.Write(up); done <- err }()
			go func() { _, err := io.ReadFull(g.local, got); done <- err }()
			pos := 0
			var ack uint64
			read := func() {
				op, b, err := serverReadMaskedFrame(p.rw)
				var e Envelope
				if err != nil || op != opText || json.Unmarshal(b, &e) != nil || e.Type == "nack" || e.Ack < ack || e.Ack > total {
					t.Fatalf("bad response: %v", err)
				}
				ack = e.Ack
				if e.Type == "data" {
					raw, err := base64.StdEncoding.DecodeString(e.Data)
					if err != nil || e.Seq != uint64(pos) || !bytes.Equal(raw, up[pos:pos+len(raw)]) {
						t.Fatal("wrong upload")
					}
					pos += len(raw)
					p.send(Envelope{Type: "ack", Ack: uint64(pos)})
				}
			}
			for base := 0; base < total; base += width * size {
				for base+width*size-int(ack) > 393216 {
					read()
				}
				for i := width - 1; i >= 0; i-- {
					off := base + i*size
					p.data(uint64(off), string(down[off:off+size]))
				}
				if base == 0 {
					p.data(11, string(down[11:size]))
				}
			}
			for pos < total || ack < total {
				read()
			}
			for range 2 {
				if err := <-done; err != nil {
					t.Fatal(err)
				}
			}
			if !bytes.Equal(got, down) {
				t.Fatal("wrong download")
			}
			p.send(Envelope{Type: "close", Code: 1000, Seq: total, Ack: total})
			g.expectClosed(1)
		})
	}
}

func TestRepeatedHandoffAndStop(t *testing.T) {
	for round := 0; round < 3; round++ {
		t.Run(fmt.Sprint(round), func(t *testing.T) {
			var protected atomic.Int32
			g := startGateway(t, Config{ProtectFn: func(int) bool { protected.Add(1); return true }}, func(n int32, w http.ResponseWriter, r *http.Request) bool {
				if n == 2 {
					w.WriteHeader(503)
					return true
				}
				return false
			})
			p := g.next(nil, "")
			p.data(0, "x")
			g.expectLocal("x")
			p.read("ack")
			tunnel := g.shim.TunnelFor(g.local.LocalAddr())
			before := runtime.NumGoroutine()
			for range 12 {
				if !tunnel.NetworkChanged() {
					t.Fatal("handoff refused")
				}
				q := g.next(p, "1")
				p.Close()
				q.send(Envelope{Type: "ping"})
				if q.read("pong").Ack != 1 {
					t.Fatal("lost position")
				}
				p = q
			}
			if protected.Load() != 14 || runtime.NumGoroutine() > before+5 {
				t.Fatalf("protect=%d workers delta=%d", protected.Load(), runtime.NumGoroutine()-before)
			}
			if err := g.shim.Close(); err != nil || tunnel.NetworkChanged() {
				t.Fatal("Stop failed")
			}
		})
	}
}
