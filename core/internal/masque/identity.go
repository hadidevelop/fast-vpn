package masque

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/x509"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"encoding/pem"
	"errors"
	"fmt"
	"io"
	"math/big"
	"net"
	"net/http"
	"net/netip"
	"os"
	"path/filepath"
	"strings"
	"time"

	"github.com/armanlife/arman-vpn-client/core/internal/securefile"
	"github.com/armanlife/arman-vpn-client/core/internal/vault"
)

// The WARP client API in the version that knows MASQUE keys.
const (
	apiBase       = "https://api.cloudflareclient.com/v0a4471"
	clientVersion = "a-6.35-4471"
	apiUserAgent  = "WARP for Android"
	identityFile  = "masque-identity.json"
)

// Identity is a WARP device whose key is a MASQUE (P-256) key. It is kept
// apart from the WireGuard identity: enrolling a MASQUE key replaces the
// device's WireGuard key, and WARP's WireGuard mode must keep working.
type Identity struct {
	ID          string `json:"id"`
	Token       string `json:"token"`
	PrivateKey  string `json:"private_key"`      // P-256, DER, base64
	PeerKey     string `json:"endpoint_pub_key"` // PEM
	EndpointV4  string `json:"endpoint_v4,omitempty"`
	EndpointV6  string `json:"endpoint_v6,omitempty"`
	Address4    string `json:"address_v4"`
	Address6    string `json:"address_v6"`
	AccountType string `json:"account_type,omitempty"`
	License     string `json:"license,omitempty"`
	// What worked last, tried first next time.
	LastEndpoint string   `json:"last_endpoint,omitempty"`
	LastAttempt  *Attempt `json:"last_attempt,omitempty"`
}

// Plus reports a WARP+ account.
func (id *Identity) Plus() bool { return id.AccountType != "" && id.AccountType != "free" }

// Addresses are the tunnel's own addresses.
func (id *Identity) Addresses() []netip.Addr {
	var out []netip.Addr
	for _, s := range []string{id.Address4, id.Address6} {
		s = strings.TrimSpace(s)
		if p, err := netip.ParsePrefix(s); err == nil {
			s = p.Addr().String()
		}
		if a, err := netip.ParseAddr(s); err == nil {
			out = append(out, a)
		}
	}
	return out
}

func (id *Identity) privateKey() (*ecdsa.PrivateKey, error) {
	der, err := base64.StdEncoding.DecodeString(id.PrivateKey)
	if err != nil {
		return nil, errors.New("MASQUE: the private key is damaged")
	}
	return x509.ParseECPrivateKey(der)
}

func (id *Identity) peerKey() (*ecdsa.PublicKey, error) {
	b, _ := pem.Decode([]byte(id.PeerKey))
	if b == nil {
		return nil, errors.New("MASQUE: the gateway key is damaged")
	}
	k, err := x509.ParsePKIXPublicKey(b.Bytes)
	if err != nil {
		return nil, err
	}
	ec, ok := k.(*ecdsa.PublicKey)
	if !ok {
		return nil, errors.New("MASQUE: the gateway key is not ECDSA")
	}
	return ec, nil
}

// LoadIdentity reads the identity saved in dir.
func LoadIdentity(dir string) (*Identity, error) {
	raw, err := os.ReadFile(filepath.Join(dir, identityFile))
	if err != nil {
		return nil, err
	}
	data, err := vault.Open(raw)
	if err != nil {
		return nil, err
	}
	var id Identity
	if err := json.Unmarshal(data, &id); err != nil {
		return nil, err
	}
	if id.ID == "" || id.PrivateKey == "" || id.PeerKey == "" {
		return nil, errors.New("MASQUE: the saved identity is incomplete")
	}
	return &id, nil
}

// Save writes the identity into dir, sealed with the vault's key.
func (id *Identity) Save(dir string) error {
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return err
	}
	data, err := json.MarshalIndent(id, "", "  ")
	if err != nil {
		return err
	}
	sealed, err := vault.Seal(data)
	if err != nil {
		return err
	}
	return securefile.WritePrivate(filepath.Join(dir, identityFile), sealed)
}

// Client calls the WARP API.
type Client struct {
	HTTP *http.Client
	Base string
}

// NewClient uses dial for its connections (nil: the system's).
func NewClient(dial func(ctx context.Context, network, addr string) (net.Conn, error)) *Client {
	tr := &http.Transport{
		ForceAttemptHTTP2:   true,
		TLSHandshakeTimeout: 15 * time.Second,
		IdleConnTimeout:     30 * time.Second,
	}
	if dial != nil {
		tr.DialContext = dial
	}
	return &Client{HTTP: &http.Client{Transport: tr, Timeout: 30 * time.Second}, Base: apiBase}
}

// APIError is an answer of the WARP API that is not a success.
type APIError struct {
	Status  int
	Message string
}

func (e *APIError) Error() string { return fmt.Sprintf("WARP API: %d %s", e.Status, e.Message) }

func (c *Client) call(ctx context.Context, method, path, token string, body, out any) error {
	var rd io.Reader
	if body != nil {
		b, err := json.Marshal(body)
		if err != nil {
			return err
		}
		rd = bytes.NewReader(b)
	}
	req, err := http.NewRequestWithContext(ctx, method, c.Base+path, rd)
	if err != nil {
		return err
	}
	req.Header.Set("User-Agent", apiUserAgent)
	req.Header.Set("CF-Client-Version", clientVersion)
	req.Header.Set("Content-Type", "application/json; charset=UTF-8")
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	resp, err := c.HTTP.Do(req)
	if err != nil {
		return fmt.Errorf("WARP API: %w", err)
	}
	defer resp.Body.Close()
	data, err := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if err != nil {
		return fmt.Errorf("WARP API: %w", err)
	}
	if resp.StatusCode/100 != 2 {
		var e struct {
			Errors []struct {
				Message string `json:"message"`
			} `json:"errors"`
		}
		_ = json.Unmarshal(data, &e)
		msg := http.StatusText(resp.StatusCode)
		if len(e.Errors) > 0 && e.Errors[0].Message != "" {
			msg = e.Errors[0].Message
		}
		return &APIError{Status: resp.StatusCode, Message: msg}
	}
	if out != nil {
		return json.Unmarshal(data, out)
	}
	return nil
}

type regReply struct {
	ID      string `json:"id"`
	Token   string `json:"token"`
	Account struct {
		AccountType string `json:"account_type"`
		License     string `json:"license"`
	} `json:"account"`
	Config struct {
		Peers []struct {
			PublicKey string `json:"public_key"`
			Endpoint  struct {
				V4 string `json:"v4"`
				V6 string `json:"v6"`
			} `json:"endpoint"`
		} `json:"peers"`
		Interface struct {
			Addresses struct {
				V4 string `json:"v4"`
				V6 string `json:"v6"`
			} `json:"addresses"`
		} `json:"interface"`
	} `json:"config"`
}

// hostOf strips the port the API puts after gateway addresses ("1.2.3.4:0",
// "[2606:...]:0").
func hostOf(s string) string {
	s = strings.TrimSpace(s)
	if h, _, err := net.SplitHostPort(s); err == nil {
		return h
	}
	return strings.Trim(s, "[]")
}

func randomHex(n int) string {
	b := make([]byte, n)
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}

// Register makes a new device and enrolls a fresh P-256 key on it.
func (c *Client) Register(ctx context.Context) (*Identity, error) {
	wg := make([]byte, 32)
	if _, err := rand.Read(wg); err != nil {
		return nil, err
	}
	body := map[string]any{
		"key":           base64.StdEncoding.EncodeToString(wg),
		"install_id":    "",
		"fcm_token":     "",
		"tos":           time.Now().UTC().Format(time.RFC3339),
		"model":         "PC",
		"serial_number": randomHex(8),
		"os_version":    "",
		"key_type":      "curve25519",
		"tunnel_type":   "wireguard",
		"locale":        "en_US",
	}
	var reg regReply
	if err := c.call(ctx, http.MethodPost, "/reg", "", body, &reg); err != nil {
		return nil, err
	}
	if reg.ID == "" || reg.Token == "" {
		return nil, errors.New("WARP API: the registration is incomplete")
	}
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return nil, err
	}
	priv, err := x509.MarshalECPrivateKey(key)
	if err != nil {
		return nil, err
	}
	pub, err := x509.MarshalPKIXPublicKey(&key.PublicKey)
	if err != nil {
		return nil, err
	}
	enroll := map[string]any{
		"key":         base64.StdEncoding.EncodeToString(pub),
		"key_type":    "secp256r1",
		"tunnel_type": "masque",
	}
	var upd regReply
	if err := c.call(ctx, http.MethodPatch, "/reg/"+reg.ID, reg.Token, enroll, &upd); err != nil {
		return nil, err
	}
	if len(upd.Config.Peers) == 0 || upd.Config.Peers[0].PublicKey == "" {
		return nil, errors.New("WARP API: the key enrollment is incomplete")
	}
	p := upd.Config.Peers[0]
	return &Identity{
		ID:          reg.ID,
		Token:       reg.Token,
		PrivateKey:  base64.StdEncoding.EncodeToString(priv),
		PeerKey:     p.PublicKey,
		EndpointV4:  hostOf(p.Endpoint.V4),
		EndpointV6:  hostOf(p.Endpoint.V6),
		Address4:    upd.Config.Interface.Addresses.V4,
		Address6:    upd.Config.Interface.Addresses.V6,
		AccountType: reg.Account.AccountType,
		License:     reg.Account.License,
	}, nil
}

// SetLicense moves the device to a WARP+ license key's account.
func (c *Client) SetLicense(ctx context.Context, id *Identity, license string) error {
	license = strings.TrimSpace(license)
	if err := c.call(ctx, http.MethodPut, "/reg/"+id.ID+"/account", id.Token, map[string]string{"license": license}, nil); err != nil {
		return err
	}
	var acc struct {
		AccountType string `json:"account_type"`
	}
	if err := c.call(ctx, http.MethodGet, "/reg/"+id.ID+"/account", id.Token, nil, &acc); err != nil {
		return err
	}
	id.AccountType, id.License = acc.AccountType, license
	return nil
}

// clientCert is a short-lived self-signed certificate for the device key;
// the gateway checks the key, not the certificate.
func clientCert(key *ecdsa.PrivateKey) ([][]byte, error) {
	der, err := x509.CreateCertificate(rand.Reader, &x509.Certificate{
		SerialNumber: big.NewInt(0),
		NotBefore:    time.Now().Add(-time.Hour),
		NotAfter:     time.Now().Add(24 * time.Hour),
	}, &x509.Certificate{}, &key.PublicKey, key)
	if err != nil {
		return nil, err
	}
	return [][]byte{der}, nil
}
