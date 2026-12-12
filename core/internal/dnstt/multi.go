package dnstt

import (
	"errors"
	"net"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"www.bamsoftware.com/git/dnstt.git/turbotunnel"
)

// MaxParallel is how many UDP resolvers one session spreads its queries
// over. A dnstt server matches packets by client ID, not by the resolver
// that brought them, so queries may take different resolvers; each one
// then sees a third of the rate, which keeps them under their limits.
const MaxParallel = 3

// multiUDPConn sends each query to the next resolver in turn over one UDP
// socket and takes answers from any of them. A resolver that answers
// fewer than a quarter of its queries is skipped while others do better;
// the counts halve as they grow, so it gets another chance later.
type multiUDPConn struct {
	pc    *net.UDPConn
	addrs []*net.UDPAddr
	next  atomic.Uint32
	once  sync.Once

	mu   sync.Mutex
	sent []int
	got  []int
}

func (m *multiUDPConn) poor(i int) bool { return m.sent[i] >= 16 && m.got[i]*4 < m.sent[i] }

func (m *multiUDPConn) pick() int {
	m.mu.Lock()
	defer m.mu.Unlock()
	n := len(m.addrs)
	start := int(m.next.Add(1)-1) % n
	i := start
	for k := 0; k < n; k++ {
		j := (start + k) % n
		if !m.poor(j) {
			i = j
			break
		}
	}
	m.sent[i]++
	if m.sent[i] >= 128 {
		m.sent[i] /= 2
		m.got[i] /= 2
	}
	return i
}

func newMultiUDP(resolvers []string) (*multiUDPConn, error) {
	var addrs []*net.UDPAddr
	for _, r := range resolvers {
		n := NormalizeResolver(r)
		if !IsUDP(n) {
			continue
		}
		a, err := net.ResolveUDPAddr("udp", strings.TrimPrefix(n, "udp://"))
		if err != nil {
			continue
		}
		addrs = append(addrs, a)
	}
	if len(addrs) == 0 {
		return nil, errors.New("no UDP resolver")
	}
	pc, err := net.ListenUDP("udp", nil)
	if err != nil {
		return nil, err
	}
	return &multiUDPConn{pc: pc, addrs: addrs, sent: make([]int, len(addrs)), got: make([]int, len(addrs))}, nil
}

func (m *multiUDPConn) known(a *net.UDPAddr) bool {
	for i, x := range m.addrs {
		if x.Port == a.Port && x.IP.Equal(a.IP) {
			m.mu.Lock()
			if m.got[i] < m.sent[i] {
				m.got[i]++
			}
			m.mu.Unlock()
			return true
		}
	}
	return false
}

func (m *multiUDPConn) ReadFrom(p []byte) (int, net.Addr, error) {
	for {
		n, a, err := m.pc.ReadFromUDP(p)
		if err != nil {
			return n, turbotunnel.DummyAddr{}, err
		}
		if m.known(a) {
			return n, turbotunnel.DummyAddr{}, nil
		}
	}
}

func (m *multiUDPConn) WriteTo(p []byte, _ net.Addr) (int, error) {
	return m.pc.WriteToUDP(p, m.addrs[m.pick()])
}

func (m *multiUDPConn) Close() error {
	var err error
	m.once.Do(func() { err = m.pc.Close() })
	return err
}

func (m *multiUDPConn) LocalAddr() net.Addr                { return m.pc.LocalAddr() }
func (m *multiUDPConn) SetDeadline(t time.Time) error      { return m.pc.SetDeadline(t) }
func (m *multiUDPConn) SetReadDeadline(t time.Time) error  { return m.pc.SetReadDeadline(t) }
func (m *multiUDPConn) SetWriteDeadline(t time.Time) error { return m.pc.SetWriteDeadline(t) }

// Plans lists the ways Connect is tried, best first: the resolvers spread
// over (Parallel, plain UDP, no previous hop), then each resolver alone in
// the user's order. Inside a chain only DoH and DoT resolvers are kept.
func (o Options) Plans() []Options {
	var list []string
	seen := map[string]bool{}
	add := func(r string) {
		n := NormalizeResolver(r)
		if n == "" || seen[n] {
			return
		}
		if o.Dial != nil && IsUDP(n) {
			return
		}
		seen[n] = true
		list = append(list, n)
	}
	add(o.Resolver)
	for _, r := range o.Resolvers {
		add(r)
	}
	if len(list) == 0 {
		if o.Dial != nil {
			return nil
		}
		list = []string{DefaultResolver}
	}
	const maxPlans = 6
	var plans []Options
	if o.Parallel && o.Dial == nil {
		var udp []string
		for _, r := range list {
			if IsUDP(r) && len(udp) < MaxParallel {
				udp = append(udp, r)
			}
		}
		if len(udp) >= 2 {
			p := o
			p.Resolver, p.Resolvers, p.multi = udp[0], udp, true
			plans = append(plans, p)
		}
	}
	for _, r := range list {
		if len(plans) >= maxPlans {
			break
		}
		p := o
		p.Resolver, p.Resolvers, p.multi = r, nil, false
		plans = append(plans, p)
	}
	return plans
}
