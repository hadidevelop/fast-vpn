package xray

import (
	"context"
	"errors"
	"fmt"
	"net"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

type fakeRunner struct {
	names   []string
	stopped *atomic.Int32
}

func (f *fakeRunner) Dial(context.Context, int, string) (net.Conn, error) {
	return nil, errors.New("x")
}
func (f *fakeRunner) Stop() { f.stopped.Add(1) }

// fakes: a config named "bad" makes its Xray refuse; "dead" fails its probe;
// the others answer in their index in ms.
func withFakes(t *testing.T, starts, stops *atomic.Int32, inFlight, peak *atomic.Int32) {
	oldStart, oldProbe := startRunner, probeRunner
	t.Cleanup(func() { startRunner, probeRunner = oldStart, oldProbe })
	startRunner = func(ctx context.Context, dir string, cs []Config) (runner, error) {
		starts.Add(1)
		for _, c := range cs {
			if c.Name == "bad" {
				return nil, fmt.Errorf("Xray: bad: %w", ErrRefused)
			}
		}
		r := &fakeRunner{stopped: stops}
		for _, c := range cs {
			r.names = append(r.names, c.Name)
		}
		return r, nil
	}
	probeRunner = func(ctx context.Context, r runner, i int) (int64, error) {
		n := inFlight.Add(1)
		defer inFlight.Add(-1)
		for {
			p := peak.Load()
			if n <= p || peak.CompareAndSwap(p, n) {
				break
			}
		}
		time.Sleep(2 * time.Millisecond)
		name := r.(*fakeRunner).names[i]
		if name == "dead" {
			return 0, context.DeadlineExceeded
		}
		var ms int64
		fmt.Sscanf(name, "c%d", &ms)
		return ms + 1, nil
	}
}

func TestPingStreamsEveryConfig(t *testing.T) {
	var starts, stops, inFlight, peak atomic.Int32
	withFakes(t, &starts, &stops, &inFlight, &peak)
	var cs []Config
	for i := 0; i < 50; i++ {
		name := fmt.Sprintf("c%d", 50-i)
		switch i {
		case 7:
			name = "bad"
		case 30:
			name = "dead"
		}
		cs = append(cs, Config{Name: name})
	}
	var mu sync.Mutex
	seen := map[int]Result{}
	res := Ping(context.Background(), t.TempDir(), cs, PingOptions{Each: time.Second, Workers: 6, Batch: 16}, func(r Result) {
		mu.Lock()
		defer mu.Unlock()
		if _, dup := seen[r.Index]; dup {
			t.Errorf("index %d reported twice", r.Index)
		}
		seen[r.Index] = r
	})
	if len(seen) != 50 || len(res) != 50 {
		t.Fatalf("got %d streamed, %d returned; want 50", len(seen), len(res))
	}
	if seen[7].MS != -1 || seen[7].Error == "" {
		t.Errorf("refused config: %+v", seen[7])
	}
	if seen[30].MS != -1 || seen[30].Error != "timeout" {
		t.Errorf("dead config: %+v", seen[30])
	}
	if seen[6].MS <= 0 || seen[8].MS <= 0 {
		t.Errorf("neighbours of the refused config must still be measured: %+v %+v", seen[6], seen[8])
	}
	if p := peak.Load(); p > 6 {
		t.Errorf("%d probes at once, want at most 6", p)
	}
	if stops.Load() == 0 {
		t.Errorf("Xrays not stopped")
	}
	// Sorted: fastest first, failed last.
	for i := 1; i < len(res); i++ {
		a, b := res[i-1], res[i]
		if a.MS <= 0 && b.MS > 0 {
			t.Fatalf("failed before working at %d", i)
		}
		if a.MS > 0 && b.MS > 0 && a.MS > b.MS {
			t.Fatalf("not sorted at %d: %d > %d", i, a.MS, b.MS)
		}
	}
}

func TestPingStopsWhenCancelled(t *testing.T) {
	var starts, stops, inFlight, peak atomic.Int32
	withFakes(t, &starts, &stops, &inFlight, &peak)
	cs := make([]Config, 100)
	for i := range cs {
		cs[i].Name = fmt.Sprintf("c%d", i)
	}
	ctx, cancel := context.WithCancel(context.Background())
	var n atomic.Int32
	res := Ping(ctx, t.TempDir(), cs, PingOptions{Each: time.Second, Workers: 2, Batch: 10}, func(Result) {
		if n.Add(1) == 5 {
			cancel()
		}
	})
	if len(res) >= 100 {
		t.Fatalf("cancel did not stop the ping (%d results)", len(res))
	}
	time.Sleep(20 * time.Millisecond)
	if stops.Load() != starts.Load() {
		t.Errorf("started %d Xrays, stopped %d", starts.Load(), stops.Load())
	}
}
