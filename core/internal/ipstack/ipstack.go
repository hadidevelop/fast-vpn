// Package ipstack is a small userspace TCP/IP stack for tunnels that carry
// raw IP packets (MASQUE's CONNECT-IP): the core dials TCP and UDP through
// it, and the tunnel moves its packets. It needs the build tag with_gvisor.
package ipstack

import "errors"

// ErrNoIPv6 is returned for an IPv6 destination when the tunnel has no
// IPv6 address.
var ErrNoIPv6 = errors.New("the tunnel has no IPv6 address")

// ErrNoStack is returned by builds without with_gvisor.
var ErrNoStack = errors.New("this build has no userspace stack (with_gvisor)")
