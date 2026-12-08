package tor

import (
	"strings"

	pt "gitlab.torproject.org/tpo/anti-censorship/pluggable-transports/goptlib"

	"github.com/armanlife/arman-vpn-client/core/internal/logx"
)

// The transports log through goptlib, which writes to stdout for tor's
// managed-proxy protocol. Here stdout is the app's command channel, so
// those lines go to the core's log instead.
type ptLog struct{}

func (ptLog) Write(p []byte) (int, error) {
	for _, l := range strings.Split(strings.TrimSpace(string(p)), "\n") {
		if l != "" {
			logx.Debug("tor transport: %s", l)
		}
	}
	return len(p), nil
}

func init() { pt.Stdout = ptLog{} }
