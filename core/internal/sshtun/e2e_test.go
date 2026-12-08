package sshtun

import (
	"bufio"
	"context"
	"crypto/ed25519"
	"crypto/rand"
	"encoding/binary"
	"io"
	"net"
	"strconv"
	"testing"
	"time"

	"golang.org/x/crypto/ssh"
)

// sshServer accepts user/pass and serves direct-tcpip to anywhere.
func sshServer(t *testing.T) (string, string) {
	_, priv, _ := ed25519.GenerateKey(rand.Reader)
	signer, _ := ssh.NewSignerFromKey(priv)
	cfg := &ssh.ServerConfig{PasswordCallback: func(m ssh.ConnMetadata, p []byte) (*ssh.Permissions, error) {
		if m.User() == "u" && string(p) == "p" {
			return nil, nil
		}
		return nil, io.EOF
	}}
	cfg.AddHostKey(signer)
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { ln.Close() })
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go func() {
				_, chans, reqs, err := ssh.NewServerConn(c, cfg)
				if err != nil {
					return
				}
				go ssh.DiscardRequests(reqs)
				for nc := range chans {
					d := nc.ExtraData()
					hl := binary.BigEndian.Uint32(d)
					host := string(d[4 : 4+hl])
					port := binary.BigEndian.Uint32(d[4+hl:])
					ch, r, _ := nc.Accept()
					go ssh.DiscardRequests(r)
					go func() {
						defer ch.Close()
						up, err := net.Dial("tcp", net.JoinHostPort(host, itoa(int(port))))
						if err != nil {
							return
						}
						defer up.Close()
						go io.Copy(up, ch)
						io.Copy(ch, up)
					}()
				}
			}()
		}
	}()
	return ln.Addr().String(), Fingerprint(signer.PublicKey())
}

func itoa(n int) string { return strconv.Itoa(n) }

// front reads an HTTP head, answers 101 and passes the stream to sshAddr.
func front(t *testing.T, sshAddr string) string {
	ln, _ := net.Listen("tcp", "127.0.0.1:0")
	t.Cleanup(func() { ln.Close() })
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go func() {
				defer c.Close()
				br := bufio.NewReader(c)
				for {
					l, err := br.ReadString('\n')
					if err != nil {
						return
					}
					if l == "\r\n" {
						break
					}
				}
				io.WriteString(c, "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\n\r\n")
				up, err := net.Dial("tcp", sshAddr)
				if err != nil {
					return
				}
				defer up.Close()
				go io.Copy(up, br)
				io.Copy(c, up)
			}()
		}
	}()
	return ln.Addr().String()
}

func echo(t *testing.T) string {
	ln, _ := net.Listen("tcp", "127.0.0.1:0")
	t.Cleanup(func() { ln.Close() })
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go func() { defer c.Close(); io.Copy(c, c) }()
		}
	}()
	return ln.Addr().String()
}

func TestThroughWebSocketFront(t *testing.T) {
	sshAddr, fp := sshServer(t)
	f := front(t, sshAddr)
	fh, fpText, _ := net.SplitHostPort(f)
	_, spText, _ := net.SplitHostPort(sshAddr)
	o := Options{Host: "127.0.0.1", Port: atoi(spText), User: "u", Password: "p", Transport: WebSocket, ProxyHost: fh, ProxyPort: atoi(fpText), SNI: "front.example.com", HostKey: fp}
	var cl Client
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	if err := cl.Connect(ctx, o); err != nil {
		t.Fatal(err)
	}
	defer cl.Close()
	c, err := cl.Dial(ctx, echo(t))
	if err != nil {
		t.Fatal(err)
	}
	io.WriteString(c, "hello")
	b := make([]byte, 5)
	if _, err := io.ReadFull(c, b); err != nil || string(b) != "hello" {
		t.Fatalf("echo %q %v", b, err)
	}
	o.HostKey = "SHA256:wrong"
	if err := cl.Connect(ctx, o); err == nil {
		t.Fatal("a wrong host key should fail")
	}
}

func atoi(s string) int {
	n, _ := strconv.Atoi(s)
	return n
}
