package sshtun

import (
	"strings"
	"testing"
)

func TestExpand(t *testing.T) {
	o := Options{Host: "s.example.com", Port: 22, SNI: "front.example.com", Transport: WebSocket}
	p := Expand(DefaultPayload(WebSocket), o)
	if !strings.Contains(p, "Host: front.example.com\r\n") || !strings.HasSuffix(p, "\r\n\r\n") {
		t.Fatalf("payload %q", p)
	}
	p = Expand(DefaultPayload(HTTP), Options{Host: "h", Port: 443, Transport: HTTP})
	if !strings.HasPrefix(p, "CONNECT h:443 HTTP/1.1\r\n") {
		t.Fatalf("payload %q", p)
	}
}
