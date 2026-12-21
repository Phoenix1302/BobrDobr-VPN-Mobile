package wsshim

import (
	"bufio"
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

type gateway struct {
	t           *testing.T
	shim        *Shim
	local       net.Conn
	connections chan *peer
	count       atomic.Int32
}

type peer struct {
	t *testing.T
	net.Conn
	rw              *bufio.ReadWriter
	sid, ack, token string
}

func startGateway(t *testing.T, cfg Config, reject func(int32, http.ResponseWriter, *http.Request) bool) *gateway {
	t.Helper()
	g := &gateway{t: t, connections: make(chan *peer, 8)}
	srv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		n := g.count.Add(1)
		if reject != nil && reject(n, w, r) {
			return
		}
		conn, rw, err := serverUpgrade(w, r)
		if err != nil {
			return
		}
		q := r.URL.Query()
		select {
		case g.connections <- &peer{t, conn, rw, q.Get("sid"), q.Get("ack"), q.Get("token")}:
		default:
			_ = conn.Close()
		}
	}))
	t.Cleanup(srv.Close)
	cfg.WSURL = "wss" + strings.TrimPrefix(srv.URL, "https") + "/ws"
	cfg.TLSConfig = srv.Client().Transport.(*http.Transport).TLSClientConfig
	cfg.AuthSecret = testSecret
	var err error
	g.shim, err = Start(context.Background(), cfg)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = g.shim.Close() })
	g.local, err = net.Dial("tcp", g.shim.Addr())
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = g.local.Close() })
	return g
}

func (g *gateway) next(previous *peer, ack string) *peer {
	g.t.Helper()
	select {
	case p := <-g.connections:
		g.t.Cleanup(func() { _ = p.Close() })
		if !verifyHMACToken(testSecret, p.sid, p.token) || p.ack != ack ||
			previous != nil && (p.sid != previous.sid || p.token == previous.token) {
			g.t.Fatalf("invalid CONNECT identity or offset, expected ack=%s", ack)
		}
		_ = p.SetDeadline(time.Now().Add(3 * time.Second))
		if g.shim.cfg.Mode == ModeYcApigw {
			offer := p.read("ping")
			if ack == "" {
				ack = "0"
			}
			if offer.SR != 1 || fmt.Sprint(offer.Ack) != ack {
				g.t.Fatal("missing SR1 offer or incorrect resume position")
			}
		}
		return p
	case <-time.After(3 * time.Second):
		g.t.Fatalf("missing CONNECT: %s", g.shim.LastError())
		return nil
	}
}

func (p *peer) frame(op byte, data []byte) {
	p.t.Helper()
	if err := serverWriteFrame(p.rw, true, op, data); err != nil {
		p.t.Fatal(err)
	}
	if err := p.rw.Flush(); err != nil {
		p.t.Fatal(err)
	}
}

func (p *peer) send(env Envelope) {
	p.t.Helper()
	env.SID = p.sid
	b, _ := json.Marshal(env)
	p.frame(opText, b)
}

func (p *peer) data(seq uint64, data string) {
	p.send(Envelope{Type: "data", Seq: seq, Data: base64.StdEncoding.EncodeToString([]byte(data))})
}

func (p *peer) read(kind string) Envelope {
	p.t.Helper()
	op, data, err := serverReadMaskedFrame(p.rw)
	var env Envelope
	if err != nil || op != opText || json.Unmarshal(data, &env) != nil || env.Type != kind || env.SID != p.sid {
		p.t.Fatalf("expected %s, got opcode=%d type=%s err=%v", kind, op, env.Type, err)
	}
	return env
}

func (p *peer) expectData(seq uint64, want string) Envelope {
	p.t.Helper()
	env := p.read("data")
	if env.Seq != seq || env.Data != base64.StdEncoding.EncodeToString([]byte(want)) {
		p.t.Fatalf("TX stream mismatch at offset %d (received seq=%d)", seq, env.Seq)
	}
	return env
}

func (g *gateway) expectLocal(want string) {
	g.t.Helper()
	_ = g.local.SetReadDeadline(time.Now().Add(2 * time.Second))
	buf := make([]byte, len(want))
	if _, err := io.ReadFull(g.local, buf); err != nil || string(buf) != want {
		g.t.Fatalf("RX stream mismatch: %v; %s", err, g.shim.LastError())
	}
}

func (g *gateway) expectClosed(connects int32) {
	g.t.Helper()
	_ = g.local.SetReadDeadline(time.Now().Add(time.Second))
	n, err := g.local.Read(make([]byte, 1))
	if n != 0 || !errors.Is(err, io.EOF) || g.count.Load() != connects {
		g.t.Fatalf("expected local EOF after %d CONNECTs, n=%d err=%v connects=%d", connects, n, err, g.count.Load())
	}
}

func TestGapRecovery(t *testing.T) {
	for _, scenario := range []string{"reorder", "overlap", "no-progress"} {
		t.Run(scenario, func(t *testing.T) {
			g := startGateway(t, Config{gapTimeout: 80 * time.Millisecond, replayTimeout: 200 * time.Millisecond}, nil)
			p := g.next(nil, "")
			tunnel := g.shim.TunnelFor(g.local.LocalAddr())
			p.data(0, "abc")
			p.data(6, "ghi")
			g.expectLocal("abc")
			if scenario == "reorder" {
				p.data(3, "def")
				g.expectLocal("defghi")
				if p.read("ack").Ack != 9 || g.count.Load() != 1 {
					t.Fatal("stale gap timer or ACK")
				}
				return
			}
			for i := 0; i < 3; i++ {
				p.data(6, "ghi")
				p.send(Envelope{Type: "pong"})
			}
			q := g.next(p, "3")
			if scenario == "no-progress" {
				g.expectClosed(2)
				reason, _, retry := tunnel.DisconnectResult(false)
				if !retry || !strings.Contains(reason, "RX gap") {
					t.Fatal("missing recovery signal")
				}
				return
			}
			q.data(0, "abc")
			q.data(1, "bcdefg")
			q.data(6, "ghi")
			q.data(9, "j")
			g.expectLocal("defghij")
			ack := q.read("ack").Ack
			if ack == 9 { // immediate gap ACK can precede the final byte
				ack = q.read("ack").Ack
			}
			if ack != 10 {
				t.Fatal("bad cumulative ACK")
			}
			q.send(Envelope{Type: "close", Code: 1000, Seq: 10})
			g.expectClosed(2)
		})
	}
}

func TestReplayAfterLostWriteOrAck(t *testing.T) {
	for _, delivered := range []int{0, 3, 8} {
		t.Run(fmt.Sprint(delivered), func(t *testing.T) {
			g := startGateway(t, Config{MaxRawChunkBytes: 4}, nil)
			p := g.next(nil, "")
			p.data(0, "x")
			g.expectLocal("x")
			const original = "abcdefgh"
			_, _ = io.WriteString(g.local, original)
			var upstream []byte
			// Simulate bridge ingestion from the actual wire frames. Limit the
			// initial delivery to model a lost suffix; trim duplicates by seq.
			ingest := func(env Envelope, limit int) {
				raw, err := base64.StdEncoding.DecodeString(env.Data)
				if err != nil {
					t.Fatal("invalid TX encoding")
				}
				seq := int(env.Seq)
				end := min(seq+len(raw), limit)
				if end <= seq {
					return
				}
				if seq > len(upstream) {
					t.Fatal("unexpected upstream gap")
				}
				dup := min(end, len(upstream)) - seq
				if !bytes.Equal(upstream[seq:seq+dup], raw[:dup]) {
					t.Fatal("conflicting replay")
				}
				upstream = append(upstream, raw[dup:end-seq]...)
			}
			ingest(p.expectData(0, "abcd"), delivered)
			ingest(p.expectData(4, "efgh"), delivered)
			if delivered == 3 {
				p.send(Envelope{Type: "ack", Ack: 3})
				p.send(Envelope{Type: "pong", Ack: 2})
				p.send(Envelope{Type: "ack", Ack: 9})
				p.frame(opText, []byte(`{"t":"ack"}`))
			}
			p.frame(opClose, []byte{3, 244}) // RFC 6455 close 1012
			q := g.next(p, "1")
			_, _ = io.WriteString(g.local, "ijkl")
			start := 0
			if delivered == 3 {
				start = 3
			}
			ingest(q.expectData(uint64(start), original[start:start+4]), 12)
			q.send(Envelope{Type: "ack", Ack: uint64(start + 4)})
			_ = q.Close() // second break during replay, with a new local write waiting
			r := g.next(q, "1")
			ingest(r.expectData(uint64(start+4), original[start+4:]), 12)
			ingest(r.expectData(8, "ijkl"), 12)
			if string(upstream) != original+"ijkl" {
				t.Fatal("upstream stream mismatch")
			}
			r.send(Envelope{Type: "data", Seq: 1, Ack: 12, Data: "eQ=="})
			g.expectLocal("y")
			r.send(Envelope{Type: "close", Code: 1000, Seq: 2, Ack: 12})
			g.expectClosed(3)
			if g.shim.LastError() != "" {
				t.Fatal(g.shim.LastError())
			}
		})
	}
}

func TestZeroResumeRequiresConsistentPosition(t *testing.T) {
	for _, ack := range []uint64{0, 2, 4} {
		t.Run(fmt.Sprint(ack), func(t *testing.T) {
			g := startGateway(t, Config{}, nil)
			p := g.next(nil, "")
			_, _ = io.WriteString(g.local, "abcd")
			p.expectData(0, "abcd")
			p.send(Envelope{Type: "rotate", Code: 1012, Ack: 2})
			q := g.next(p, "0")
			q.send(Envelope{Type: "pong", Ack: ack})
			if ack == 0 {
				g.expectClosed(2)
				if !strings.Contains(g.shim.LastError(), "inconsistent") {
					t.Fatal("accepted counter reset")
				}
				return
			}
			if ack == 2 {
				q.expectData(2, "cd")
			}
			_, _ = io.WriteString(g.local, "e")
			q.expectData(4, "e")
			q.send(Envelope{Type: "close", Code: 1012, Ack: 5})
			g.expectClosed(2)
		})
	}
}

func TestAmbiguousZeroResume(t *testing.T) {
	g := startGateway(t, Config{}, nil)
	p := g.next(nil, "")
	_, _ = io.WriteString(g.local, "abcd")
	p.expectData(0, "abcd")
	_ = p.Close()
	q := g.next(p, "0")
	q.send(Envelope{Type: "pong"})
	g.expectClosed(2)
	if !strings.Contains(g.shim.LastError(), "offset zero") {
		t.Fatal("ambiguous upstream accepted")
	}
}

func TestDeadlineDisposition(t *testing.T) {
	yc := &Tunnel{move: make(chan struct{}, 1)}
	if _, _, ok := yc.DisconnectResult(true); !ok {
		t.Fatal("lost CSTP timeout")
	}
	yc.result.Store(&streamResult{closedLocally: true})
	if _, _, ok := yc.DisconnectResult(true); !ok {
		t.Fatal("lost timeout after local EOF")
	}
	yc.result.Store(&streamResult{})
	if _, _, ok := yc.DisconnectResult(true); ok {
		t.Fatal("restarted after remote EOF")
	}
	yc.result.Store(&streamResult{reason: "HTTP 403"})
	for _, handle := range []*Tunnel{nil, {}, yc} {
		if _, _, ok := handle.DisconnectResult(true); ok {
			t.Fatal("unexpected restart")
		}
	}
}

func TestNetworkChangeDuringRotation(t *testing.T) {
	started := make(chan struct{})
	g := startGateway(t, Config{MaxRawChunkBytes: 4}, func(n int32, w http.ResponseWriter, r *http.Request) bool {
		if n != 2 {
			return false
		}
		close(started)
		<-r.Context().Done()
		return true
	})
	p := g.next(nil, "")
	active := g.shim.TunnelFor(g.local.LocalAddr())
	p.data(0, "ab")
	g.expectLocal("ab")
	_, _ = io.WriteString(g.local, "abcd")
	p.expectData(0, "abcd")
	p.send(Envelope{Type: "rotate", Code: 1012, Ack: 2})
	select {
	case <-started:
	case <-time.After(time.Second):
		t.Fatal("missing rotation")
	}
	if !active.NetworkChanged() {
		t.Fatal("handoff rejected")
	}
	q := g.next(p, "2")
	q.expectData(2, "cd")
	q.send(Envelope{Type: "data", Seq: 1, Ack: 4, Data: "YmM="})
	g.expectLocal("c")
	_, _ = io.WriteString(g.local, "efgh")
	if q.expectData(4, "efgh").Ack != 3 {
		t.Fatal("missing RX progress after handoff")
	}
	q.send(Envelope{Type: "close", Code: 1000, Seq: 3, Ack: 8})
	g.expectClosed(3)
	if reason, _, retry := active.DisconnectResult(false); retry || reason != "" {
		t.Fatal("unexpected recovery after clean EOF")
	}
}

func TestBridgeTermination(t *testing.T) {
	for _, tc := range []struct {
		code       int
		gap, retry bool
	}{{1000, false, false}, {1000, true, true}, {1002, false, false}, {1009, false, false}, {1011, false, true}, {1012, false, true}} {
		t.Run(fmt.Sprintf("%d-gap=%v", tc.code, tc.gap), func(t *testing.T) {
			g := startGateway(t, Config{}, nil)
			p := g.next(nil, "")
			active := g.shim.TunnelFor(g.local.LocalAddr())
			if tc.gap {
				p.data(1, "x")
			}
			p.send(Envelope{Type: "close", Code: tc.code})
			g.expectClosed(1)
			reason, _, retry := active.DisconnectResult(false)
			if retry != tc.retry || (reason == "") != (tc.code == 1000 && !tc.gap) {
				t.Fatal("incorrect close disposition")
			}
		})
	}
}

func TestInvalidStreamOffsets(t *testing.T) {
	for name, frame := range map[string]string{
		"overflow": `{"t":"data","seq":18446744073709551615,"d":"YQ=="}`,
		"missing":  `{"t":"data","d":"YQ=="}`,
		"invalid":  `{"t":"data","seq":0,"d":"!"}`,
		"seq_gap":  `{"error":"seq_gap"}`,
	} {
		t.Run(name, func(t *testing.T) {
			g := startGateway(t, Config{}, nil)
			p := g.next(nil, "")
			active := g.shim.TunnelFor(g.local.LocalAddr())
			p.frame(opText, []byte(frame))
			g.expectClosed(1)
			if reason, _, retry := active.DisconnectResult(false); !retry || reason == "" {
				t.Fatal("invalid stream ignored")
			}
		})
	}
}

func TestStaleGenerationCannotMutateStream(t *testing.T) {
	current, old := &wsConn{}, &wsConn{}
	s := &wsSession{conn: current, rxAck: 17, tx: txWindow{pending: []byte("ab"), sent: 2}, busy: true}
	for _, kind := range []string{"close", "data", "ack", "rotate"} {
		b, _ := json.Marshal(Envelope{Type: kind, Seq: 17, Ack: 2, Data: "YQ==", Code: 1012})
		if err := s.receive(wsRead{conn: old, opcode: opText, data: b}); err != nil {
			t.Fatal(err)
		}
	}
	if err := s.receive(wsRead{conn: old, err: io.EOF}); err != nil {
		t.Fatal(err)
	}
	if err := s.written(wsWrite{conn: old, err: io.ErrUnexpectedEOF}); err != nil {
		t.Fatal(err)
	}
	if s.rxAck != 17 || s.tx.base != 0 || s.conn != current || !s.busy || s.dialCancel != nil {
		t.Fatal("stale event changed current generation")
	}
}

func TestFullWindow(t *testing.T) {
	for _, release := range []bool{true, false} {
		t.Run(fmt.Sprint(release), func(t *testing.T) {
			g := startGateway(t, Config{MaxRawChunkBytes: 4, txLimit: 8, replayTimeout: 250 * time.Millisecond}, nil)
			p := g.next(nil, "")
			_, _ = io.WriteString(g.local, "abcdefghijkl")
			p.expectData(0, "abcd")
			p.expectData(4, "efgh")
			p.read("ping")
			p.send(Envelope{Type: "ping"})
			p.read("pong")
			if !release {
				g.expectClosed(1)
				if !strings.Contains(g.shim.LastError(), "TX ACK stalled") {
					t.Fatal("missing TX timeout")
				}
				return
			}
			p.send(Envelope{Type: "pong", Ack: 8})
			p.expectData(8, "ijkl")
		})
	}
}

func TestReconnectClassification(t *testing.T) {
	for _, tc := range []struct {
		status   int
		body     string
		terminal bool
	}{
		{400, `{"error":"invalid_ack"}`, true}, {409, `{"error":"replay_unavailable"}`, true},
		{403, "", true}, {503, "", false}, {409, "", false}, {400, `{"error":"other"}`, false},
	} {
		t.Run(fmt.Sprintf("%d-terminal=%v", tc.status, tc.terminal), func(t *testing.T) {
			g := startGateway(t, Config{ReconnectGrace: 4 * time.Second}, func(n int32, w http.ResponseWriter, r *http.Request) bool {
				if n != 2 {
					return false
				}
				w.WriteHeader(tc.status)
				_, _ = io.WriteString(w, tc.body)
				return true
			})
			p := g.next(nil, "")
			tunnel := g.shim.TunnelFor(g.local.LocalAddr())
			p.data(0, "a")
			g.expectLocal("a")
			_ = p.Close()
			if tc.terminal {
				g.expectClosed(2)
				reason, _, retry := tunnel.DisconnectResult(false)
				if !strings.Contains(reason, fmt.Sprint(tc.status)) || retry != (tc.status != 403) {
					t.Fatal("wrong terminal disposition")
				}
				return
			}
			q := g.next(p, "1")
			q.data(1, "b")
			g.expectLocal("b")
			if g.count.Load() != 3 {
				t.Fatal("unexpected CONNECT count")
			}
		})
	}
}

func TestRejectedRotationKeepsHealthySocket(t *testing.T) {
	rejected := make(chan struct{})
	g := startGateway(t, Config{}, func(n int32, w http.ResponseWriter, r *http.Request) bool {
		if n != 2 {
			return false
		}
		w.WriteHeader(409)
		_, _ = io.WriteString(w, `{"error":"replay_unavailable"}`)
		close(rejected)
		return true
	})
	p := g.next(nil, "")
	p.send(Envelope{Type: "rotate", Code: 1012})
	select {
	case <-rejected:
	case <-time.After(time.Second):
		t.Fatal("no rotation")
	}
	_, _ = io.WriteString(g.local, "old")
	p.expectData(0, "old")
	p.send(Envelope{Type: "rotate", Code: 1012, Ack: 3})
	p.data(0, "alive")
	g.expectLocal("alive")
	if p.read("ack").Ack != 5 || g.count.Load() != 2 {
		t.Fatal("retried unchanged rejected rotation")
	}
}

func TestDelayedAckAndPiggyback(t *testing.T) {
	for _, kind := range []string{"ack", "data", "pong"} {
		t.Run(kind, func(t *testing.T) {
			g := startGateway(t, Config{}, nil)
			p := g.next(nil, "")
			start := time.Now()
			p.data(0, "ab")
			p.data(2, "cd")
			g.expectLocal("abcd")
			switch kind {
			case "data":
				_, _ = io.WriteString(g.local, "x")
			case "pong":
				p.send(Envelope{Type: "ping"})
			}
			if p.read(kind).Ack != 4 {
				t.Fatal("wrong cumulative ACK")
			}
			if elapsed := time.Since(start); kind == "ack" && (elapsed < 40*time.Millisecond || elapsed > 180*time.Millisecond) {
				t.Fatalf("ACK delay %v", elapsed)
			}
			p.frame(opText, []byte(`{"t":"ok"}`))
			p.send(Envelope{Type: "ack"})
			_ = p.SetReadDeadline(time.Now().Add(220 * time.Millisecond))
			_, _, err := serverReadMaskedFrame(p.rw)
			if e, ok := err.(net.Error); !ok || !e.Timeout() {
				t.Fatalf("unexpected extra frame or close: %v", err)
			}
		})
	}
}

func TestStopDuringUpgradeAndPeerIsolation(t *testing.T) {
	started := make(chan struct{})
	g := startGateway(t, Config{}, func(n int32, w http.ResponseWriter, r *http.Request) bool {
		if n != 3 {
			return false
		}
		close(started)
		<-r.Context().Done()
		return true
	})
	p := g.next(nil, "")
	active := g.shim.TunnelFor(g.local.LocalAddr())
	aux, err := net.Dial("tcp", g.shim.Addr())
	if err != nil {
		t.Fatal(err)
	}
	defer aux.Close()
	q := g.next(nil, "")
	q.send(Envelope{Type: "close", Code: 1011})
	_ = aux.SetReadDeadline(time.Now().Add(time.Second))
	if _, err := aux.Read(make([]byte, 1)); err != io.EOF {
		t.Fatal("auxiliary stream not closed")
	}
	p.data(0, "hi")
	g.expectLocal("hi")
	if !active.NetworkChanged() {
		t.Fatal("missing active tunnel")
	}
	select {
	case <-started:
	case <-time.After(time.Second):
		t.Fatal("no handoff")
	}
	done := make(chan struct{})
	go func() { _ = g.shim.Close(); close(done) }()
	select {
	case <-done:
	case <-time.After(time.Second):
		t.Fatal("Stop blocked on HTTP upgrade")
	}
	g.expectClosed(3)
	if reason, _, retry := active.DisconnectResult(false); retry || reason != "" || active.NetworkChanged() {
		t.Fatal("Stop or auxiliary triggered recovery")
	}
}

func TestRawWSBinaryAndPing(t *testing.T) {
	g := startGateway(t, Config{Mode: ModeRawWS, PingInterval: 150 * time.Millisecond}, nil)
	p := g.next(nil, "")
	_, _ = io.WriteString(g.local, "raw")
	op, data, err := serverReadMaskedFrame(p.rw)
	if err != nil || op != opBinary || !bytes.Equal(data, []byte("raw")) {
		t.Fatal("raw binary mismatch")
	}
	p.frame(opBinary, data)
	g.expectLocal("raw")
	op, _, err = serverReadMaskedFrame(p.rw)
	if err != nil || op != opPing || g.count.Load() != 1 {
		t.Fatal("raw ping missing")
	}
}
