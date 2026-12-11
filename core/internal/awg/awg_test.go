package awg

import (
	"encoding/base64"
	"net/netip"
	"strings"
	"testing"
)

const sample = `[Interface]
PrivateKey = qK4u0dLgyuXhq0rG5GVWVRlE7kc8qIAHhJ0yNs8p8Hc=
Address = 10.8.1.2/32, fd00::2/128
DNS = 1.1.1.1, 8.8.8.8
MTU = 1280
Jc = 4
Jmin = 40
Jmax = 70
S1 = 15
S2 = 68
H1 = 1106457265
H2 = 249455488
H3 = 1209847463
H4 = 1646644382
PostUp = iptables -A FORWARD

[Peer]
PublicKey = 2gqEwHQ2Gt3B7ijh2r9C2aHFwOx4NgTx3zGhZ8l3iA0=
PresharedKey = J9yYjK8SgjGCWX0g0e5W3yBPbL2xqfoVg3Hn0g4m2xE=
AllowedIPs = 0.0.0.0/0, ::/0
Endpoint = vpn.example.com:51820
PersistentKeepalive = 30
`

func TestParse(t *testing.T) {
	c, err := Parse(sample)
	if err != nil {
		t.Fatal(err)
	}
	if c.Jc != 4 || c.Jmin != 40 || c.Jmax != 70 || c.S1 != 15 || c.S2 != 68 || c.H4 != "1646644382" {
		t.Fatalf("obfuscation: %+v", c)
	}
	if len(c.Addresses) != 2 || len(c.DNS) != 2 || c.MTU != 1280 || c.Keepalive != 30 || !c.HasPSK {
		t.Fatalf("fields: %+v", c)
	}
	if c.Host() != "vpn.example.com" || !c.Obfuscated() {
		t.Fatal("host or obfuscated")
	}
	u := c.UAPI(netip.MustParseAddrPort("192.0.2.1:51820"))
	for _, want := range []string{"jc=4\n", "jmin=40\n", "s2=68\n", "h1=1106457265\n", "endpoint=192.0.2.1:51820\n", "persistent_keepalive_interval=30\n", "preshared_key="} {
		if !strings.Contains(u, want) {
			t.Fatalf("UAPI lacks %q:\n%s", want, u)
		}
	}
	if strings.Index(u, "h4=") > strings.Index(u, "public_key=") {
		t.Fatal("device keys must come before the peer")
	}
}

func TestParseRefuses(t *testing.T) {
	for _, bad := range []string{
		"",
		"[Interface]\nPrivateKey = x\n",
		strings.Replace(sample, "Endpoint = vpn.example.com:51820", "", 1),
		strings.Replace(sample, "Jmin = 40", "Jmin = 90", 1),
	} {
		if _, err := Parse(bad); err == nil {
			t.Fatalf("accepted:\n%s", bad)
		}
	}
}

func TestPlainWireGuard(t *testing.T) {
	k := base64.StdEncoding.EncodeToString(make([]byte, 32))
	c, err := Parse("[Interface]\nPrivateKey = " + strings.Replace(k, "A", "B", 1) + "\nAddress = 10.0.0.2\n[Peer]\nPublicKey = " + strings.Replace(k, "A", "C", 1) + "\nEndpoint = [2001:db8::1]:51820\n")
	if err != nil {
		t.Fatal(err)
	}
	if c.Obfuscated() || c.Addresses[0].Bits() != 32 || c.Host() != "2001:db8::1" {
		t.Fatalf("%+v", c)
	}
	if strings.Contains(c.UAPI(netip.MustParseAddrPort("[2001:db8::1]:51820")), "jc=") {
		t.Fatal("no junk for plain WireGuard")
	}
}
