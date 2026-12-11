package service

import (
	"strings"

	"github.com/armanlife/arman-vpn-client/core/internal/config"
	"github.com/armanlife/arman-vpn-client/core/internal/logx"
)

// ChainUserPrefix marks an upstream login made for a mode chain, so a
// leftover one (the core ended while a chain ran) is recognised and undone.
const ChainUserPrefix = "fvchain-"

// SetChainUpstream sends the Firefox engine through a loopback SOCKS5 proxy
// (the hop before it in a chain). The user's own upstream proxy settings
// are kept aside and come back with ClearChainUpstream.
func (d *Daemon) SetChainUpstream(addr, user, pass string) error {
	cfg := d.config()
	d.mu.Lock()
	if d.chainPrev == nil && !strings.HasPrefix(cfg.Network.UpstreamProxyUsername, ChainUserPrefix) {
		prev := cfg.Network
		d.chainPrev = &prev
	}
	d.mu.Unlock()
	cfg.Network.UpstreamProxyEnabled = true
	cfg.Network.UpstreamProxyType = config.UpstreamSOCKS5
	cfg.Network.UpstreamProxy = addr
	cfg.Network.UpstreamProxyUsername = user
	cfg.Network.UpstreamProxyPassword = pass
	_, err := d.updateSettings(cfg, nil)
	return err
}

// ClearChainUpstream puts the user's own upstream proxy settings back.
func (d *Daemon) ClearChainUpstream() {
	cfg := d.config()
	d.mu.Lock()
	prev := d.chainPrev
	d.chainPrev = nil
	d.mu.Unlock()
	if prev == nil && !strings.HasPrefix(cfg.Network.UpstreamProxyUsername, ChainUserPrefix) {
		return
	}
	if prev != nil {
		cfg.Network.UpstreamProxyEnabled = prev.UpstreamProxyEnabled
		cfg.Network.UpstreamProxyType = prev.UpstreamProxyType
		cfg.Network.UpstreamProxy = prev.UpstreamProxy
		cfg.Network.UpstreamProxyUsername = prev.UpstreamProxyUsername
		cfg.Network.UpstreamProxyPassword = prev.UpstreamProxyPassword
	} else {
		cfg.Network.UpstreamProxyEnabled = false
		cfg.Network.UpstreamProxyType = ""
		cfg.Network.UpstreamProxy = ""
		cfg.Network.UpstreamProxyUsername = ""
		cfg.Network.UpstreamProxyPassword = ""
	}
	if _, err := d.updateSettings(cfg, nil); err != nil {
		logx.Warn("chain: could not restore the upstream proxy err=%s", logx.Err(err))
	}
}

// ClearStaleChainUpstream undoes a chain's upstream proxy left in the saved
// settings (the core ended while a chain ran). Call it before Run.
func (d *Daemon) ClearStaleChainUpstream() {
	d.mu.Lock()
	n := &d.cfg.Network
	stale := strings.HasPrefix(n.UpstreamProxyUsername, ChainUserPrefix)
	if stale {
		n.UpstreamProxyEnabled = false
		n.UpstreamProxyType = ""
		n.UpstreamProxy = ""
		n.UpstreamProxyUsername = ""
		n.UpstreamProxyPassword = ""
	}
	d.mu.Unlock()
	if stale {
		if err := d.saveConfig(); err != nil {
			logx.Warn("chain: could not save the cleared upstream proxy err=%s", logx.Err(err))
		}
		logx.Info("chain: a leftover upstream proxy of a chain was removed")
	}
}
