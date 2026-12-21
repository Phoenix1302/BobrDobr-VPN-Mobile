package wsshim

import (
	"net"
	"strings"
	"testing"
	"time"
)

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
