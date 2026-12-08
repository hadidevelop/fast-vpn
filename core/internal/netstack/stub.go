//go:build !with_gvisor

package netstack

import "errors"

// Stack is unavailable without the build tag with_gvisor.
type Stack struct{}

// Available reports whether this build has the stack.
const Available = false

// Start fails: the build has no stack.
func Start(Options) (*Stack, error) {
	return nil, errors.New("netstack: built without with_gvisor")
}

// Close does nothing.
func (*Stack) Close() {}
