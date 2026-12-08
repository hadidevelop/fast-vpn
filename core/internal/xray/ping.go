package xray

import (
	"context"
	"errors"
	"net"
	"sort"
	"sync"
	"time"
)

// PingOptions bound a ping of many configs, so a phone with little memory
// and a slow CPU (a Galaxy A04s) keeps up: at most Batch configs share one
// Xray, at most Workers are measured at once, each within Each.
type PingOptions struct {
	Each    time.Duration
	Workers int
	Batch   int
}

// DefaultPing suits a low-end phone.
var DefaultPing = PingOptions{Each: 5 * time.Second, Workers: 6, Batch: 24}

// runner is a running Xray as Ping uses it; tests replace startRunner.
type runner interface {
	Dial(ctx context.Context, i int, target string) (net.Conn, error)
	Stop()
}

var startRunner = func(ctx context.Context, dir string, cs []Config) (runner, error) {
	return Start(ctx, dir, cs)
}

// probeRunner measures config i of r; tests replace it.
var probeRunner = func(ctx context.Context, r runner, i int) (int64, error) {
	return Probe(ctx, func(ctx context.Context, t string) (net.Conn, error) { return r.Dial(ctx, i, t) })
}

// group is a running Xray and which of the configs (indexes into cs) it holds.
type group struct {
	r   runner
	idx []int
}

// Ping measures the real delay of every config: a small page fetched
// through each. onResult gets each result as it comes (from several
// goroutines, one call at a time); the results are returned fastest first,
// failed ones last. The configs go through Xrays of at most opt.Batch
// configs, the next one started while the one before is measured. A batch
// Xray refuses (one config in it is wrong) is split in halves until the
// wrong config is alone, so it fails by itself. Cancelling ctx stops it;
// the configs not measured then are left out.
func Ping(ctx context.Context, dir string, cs []Config, opt PingOptions, onResult func(Result)) []Result {
	if opt.Each <= 0 {
		opt.Each = DefaultPing.Each
	}
	if opt.Workers <= 0 {
		opt.Workers = DefaultPing.Workers
	}
	if opt.Batch <= 0 {
		opt.Batch = DefaultPing.Batch
	}
	var (
		mu  sync.Mutex
		out []Result
	)
	report := func(r Result) {
		mu.Lock()
		defer mu.Unlock()
		out = append(out, r)
		if onResult != nil {
			onResult(r)
		}
	}
	fail := func(i int, err error) {
		report(Result{Index: i, Name: cs[i].Name, MS: -1, Error: shortErr(err)})
	}

	// Batches of indexes, in order.
	var batches [][]int
	for start := 0; start < len(cs); start += opt.Batch {
		end := min(start+opt.Batch, len(cs))
		b := make([]int, 0, end-start)
		for i := start; i < end; i++ {
			b = append(b, i)
		}
		batches = append(batches, b)
	}

	// Starts the Xrays of one batch; started ones come out of the channel.
	startBatch := func(idx []int) <-chan group {
		ch := make(chan group, len(idx))
		go func() {
			defer close(ch)
			startSplit(ctx, dir, cs, idx, ch, fail)
		}()
		return ch
	}

	sem := make(chan struct{}, opt.Workers)
	var next <-chan group
	if len(batches) > 0 {
		next = startBatch(batches[0])
	}
	for b := range batches {
		cur := next
		if b+1 < len(batches) {
			// Started while this one is measured.
			next = startBatch(batches[b+1])
		}
		var wg sync.WaitGroup
		var running []runner
		for g := range cur {
			running = append(running, g.r)
			for k, i := range g.idx {
				if ctx.Err() != nil {
					break
				}
				select {
				case sem <- struct{}{}:
				case <-ctx.Done():
				}
				if ctx.Err() != nil {
					break
				}
				wg.Add(1)
				go func(g group, k, i int) {
					defer wg.Done()
					defer func() { <-sem }()
					tctx, cancel := context.WithTimeout(ctx, opt.Each)
					defer cancel()
					ms, err := probeRunner(tctx, g.r, k)
					if ctx.Err() != nil {
						return
					}
					if err != nil {
						fail(i, err)
						return
					}
					report(Result{Index: i, Name: cs[i].Name, MS: ms})
				}(g, k, i)
			}
		}
		wg.Wait()
		for _, r := range running {
			r.Stop()
		}
		if ctx.Err() != nil {
			// Stop the Xray started ahead as it comes.
			if next != nil && b+1 < len(batches) {
				for g := range next {
					g.r.Stop()
				}
			}
			break
		}
	}
	mu.Lock()
	res := append([]Result(nil), out...)
	mu.Unlock()
	sortResults(res)
	return res
}

// startSplit starts one Xray for idx, or, when Xray refuses them, one for
// each half, down to a config alone, which then fails.
func startSplit(ctx context.Context, dir string, cs []Config, idx []int, ch chan<- group, fail func(int, error)) {
	if ctx.Err() != nil || len(idx) == 0 {
		return
	}
	sub := make([]Config, len(idx))
	for k, i := range idx {
		sub[k] = cs[i]
	}
	r, err := startRunner(ctx, dir, sub)
	if err == nil {
		if ctx.Err() != nil {
			r.Stop()
			return
		}
		ch <- group{r, idx}
		return
	}
	if ctx.Err() != nil {
		return
	}
	if len(idx) == 1 || !errors.Is(err, ErrRefused) {
		for _, i := range idx {
			fail(i, err)
		}
		return
	}
	half := len(idx) / 2
	startSplit(ctx, dir, cs, idx[:half], ch, fail)
	startSplit(ctx, dir, cs, idx[half:], ch, fail)
}

// sortResults puts the working configs first, fastest on top; failed ones
// keep their order.
func sortResults(res []Result) {
	sort.SliceStable(res, func(a, b int) bool {
		if (res[a].MS > 0) != (res[b].MS > 0) {
			return res[a].MS > 0
		}
		if res[a].MS > 0 {
			return res[a].MS < res[b].MS
		}
		return res[a].Index < res[b].Index
	})
}
