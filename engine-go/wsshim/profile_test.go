package wsshim

import (
	"bytes"
	"encoding/base64"
	"encoding/json"

	"io"
	"math/rand"
	"net"
	"os"
	"runtime"
	"slices"
	"testing"
	"time"
)

// Opt in with WS_PROFILE=baseline|A|B. The same test file also runs on
// 4511d11 (baseline), without production hooks. Each build supplies its
// own ACK delay; for B set the private default to 25ms in the test copy.
func TestLocalProfile(t *testing.T) {
	name := os.Getenv("WS_PROFILE")
	if name == "" {
		t.Skip("local timing experiment")
	}
	ms := map[string]int{"baseline": 5, "A": 2, "B": 1}[name]
	gap := map[string]int{"baseline": 8, "A": 4, "B": 2}[name]
	if ms == 0 {
		t.Fatal("unknown profile")
	}
	cfg := Config{CoalesceWindow: time.Duration(ms) * time.Millisecond, MinWriteGap: time.Duration(gap) * time.Millisecond}
	const frames = 120
	const total = frames * MaxRawChunkSize
	data := make([]byte, total)
	rand.New(rand.NewSource(120)).Read(data)
	for _, mode := range []string{"idle", "loaded", "down", "up", "resume"} {
		t.Run(mode, func(t *testing.T) {
			g := startGateway(t, cfg, nil)
			p := g.next(nil, "")
			deadline := time.Now().Add(20 * time.Second)
			p.SetDeadline(deadline)
			g.local.SetDeadline(deadline)
			counts := map[string]int{}
			read := func() Envelope {
				op, b, err := serverReadMaskedFrame(p.rw)
				var e Envelope
				if err != nil || op != opText || json.Unmarshal(b, &e) != nil || e.SID != p.sid {
					t.Fatalf("bad frame: %v", err)
				}
				counts[e.Type]++
				return e
			}
			runtime.GC()
			var startMem, endMem runtime.MemStats
			runtime.ReadMemStats(&startMem)
			goroutines := runtime.NumGoroutine()
			start := time.Now()
			switch mode {
			case "idle", "loaded":
				const samples = 120
				times := make([]float64, 0, samples)
				var offset uint64
				buf := make([]byte, MaxRawChunkSize)
				for i := 0; i < samples; i++ {
					if mode == "idle" {
						time.Sleep(15 * time.Millisecond)
					} else {
						// A full download frame and server probe compete with a short upload.
						p.data(uint64(i*MaxRawChunkSize), string(data[i*MaxRawChunkSize:(i+1)*MaxRawChunkSize]))
						if _, err := io.ReadFull(g.local, buf); err != nil || !bytes.Equal(buf, data[i*MaxRawChunkSize:(i+1)*MaxRawChunkSize]) {
							t.Fatal("RX mismatch")
						}
						if i%3 == 0 {
							p.send(Envelope{Type: "ping", Ack: offset})
						}
					}
					then := time.Now()
					if _, err := g.local.Write(data[i : i+48]); err != nil {
						t.Fatal(err)
					}
					e := read()
					for e.Type != "data" {
						e = read()
					}
					times = append(times, float64(time.Since(then))/float64(time.Millisecond))
					if e.Seq != offset || e.Data != base64.StdEncoding.EncodeToString(data[i:i+48]) {
						t.Fatal("TX mismatch")
					}
					offset += 48
					p.send(Envelope{Type: "ack", Ack: offset})
				}
				slices.Sort(times)
				t.Logf("%s %s p50/95/99/max_ms %.3f %.3f %.3f %.3f counts=%v", name, mode, times[59], times[113], times[118], times[119], counts)
				if mode == "idle" {
					p.SetReadDeadline(time.Now().Add(300 * time.Millisecond))
					_, _, err := serverReadMaskedFrame(p.rw)
					if e, ok := err.(net.Error); !ok || !e.Timeout() {
						t.Fatal("idle traffic")
					}
				}
				return
			case "resume":
				p.data(0, "x")
				g.expectLocal("x")
				p.read("ack")
				then := time.Now()
				for i := 0; i < 12; i++ {
					p.Close()
					p = g.next(p, "1")
					p.send(Envelope{Type: "ping"})
					if p.read("pong").Ack != 1 {
						t.Fatal("bad resume")
					}
				}
				t.Logf("%s reconnects=12 mean_ms=%.3f", name, float64(time.Since(then))/12e6)
				return
			case "down":
				// 36ms per batch of six; wait for cumulative credit before exceeding
				// the server budget. A probe per 12 frames requests a current ACK.
				got := make([]byte, total)
				done := make(chan error, 1)
				go func() { _, err := io.ReadFull(g.local, got); done <- err }()
				var ack, step uint64
				getAck := func() {
					e := read()
					if e.Ack < ack || e.Ack > total {
						t.Fatal("bad ACK")
					}
					step = max(step, e.Ack-ack)
					ack = e.Ack
				}
				for i := 0; i < frames; i++ {
					if i%6 == 0 {
						time.Sleep(time.Until(start.Add(time.Duration(i/6+1) * 36 * time.Millisecond)))
					}
					for uint64((i+1)*MaxRawChunkSize)-ack > 393216 {
						getAck()
					}
					off := i * MaxRawChunkSize
					p.data(uint64(off), string(data[off:off+MaxRawChunkSize]))
					if i%12 == 11 {
						p.send(Envelope{Type: "ping"})
					}
				}
				if err := <-done; err != nil || !bytes.Equal(got, data) {
					t.Fatalf("download mismatch %v", err)
				}
				for ack < total || counts["pong"] < frames/12 {
					getAck()
				}
				t.Logf("%s max_step_B=%d", name, step)
			case "up":
				done := make(chan error, 1)
				go func() { _, err := g.local.Write(data); done <- err }()
				for pos := 0; pos < total; {
					e := read()
					if e.Type != "data" {
						continue
					}
					chunk, err := base64.StdEncoding.DecodeString(e.Data)
					if err != nil || e.Seq != uint64(pos) || !bytes.Equal(chunk, data[pos:pos+len(chunk)]) {
						t.Fatal("upload mismatch")
					}
					pos += len(chunk)
					p.send(Envelope{Type: "ack", Ack: uint64(pos)})
				}
				if err := <-done; err != nil {
					t.Fatal(err)
				}
			}
			elapsed := time.Since(start)
			runtime.ReadMemStats(&endMem)
			runtime.GC()
			var live runtime.MemStats
			runtime.ReadMemStats(&live)
			t.Logf("%s %s Mbps=%.2f counts=%v MiB=%.3f mallocs=%d allocMiB=%.2f liveDeltaKiB=%d goroutines=%d/%d connects=%d", name, mode, total*8/elapsed.Seconds()/1e6, counts, float64(total)/(1<<20), endMem.Mallocs-startMem.Mallocs, float64(endMem.TotalAlloc-startMem.TotalAlloc)/(1<<20), (int64(live.HeapAlloc)-int64(startMem.HeapAlloc))/1024, goroutines, runtime.NumGoroutine(), g.count.Load())
		})
	}
}
