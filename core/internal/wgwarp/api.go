package wgwarp

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/netip"
	"os"
	"path/filepath"
	"strings"
	"time"

	"golang.org/x/crypto/curve25519"

	"github.com/armanlife/arman-vpn-client/core/internal/securefile"
	"github.com/armanlife/arman-vpn-client/core/internal/vault"
)

// Cloudflare's WARP client API: a device registers its WireGuard public key
// and gets its addresses and the peer; a WARP+ license key is set on its
// account.
const (
	apiBase       = "https://api.cloudflareclient.com/v0a2158"
	clientVersion = "a-6.30-3596"
	userAgent     = "okhttp/3.12.1"
	identityFile  = "warp-identity.json"
)

// Identity is this device's WARP registration.
type Identity struct {
	ID          string `json:"id"`
	Token       string `json:"token"`
	PrivateKey  string `json:"private_key"`
	PeerKey     string `json:"peer_public_key"`
	Address4    string `json:"address_v4"`
	Address6    string `json:"address_v6"`
	ClientID    string `json:"client_id"`
	AccountType string `json:"account_type"`
	License     string `json:"license"`
	// Endpoint is the endpoint that worked last.
	Endpoint string `json:"endpoint,omitempty"`
}

// Plus reports a WARP+ (paid or license) account.
func (id *Identity) Plus() bool {
	return id.AccountType != "" && id.AccountType != "free"
}

// Reserved is the three bytes WARP puts in each packet's reserved field.
func (id *Identity) Reserved() [3]byte {
	var r [3]byte
	if b, err := base64.StdEncoding.DecodeString(id.ClientID); err == nil && len(b) >= 3 {
		copy(r[:], b[:3])
	}
	return r
}

func (id *Identity) keys() (private, peer [32]byte, err error) {
	p, err := base64.StdEncoding.DecodeString(id.PrivateKey)
	if err != nil || len(p) != 32 {
		return private, peer, errors.New("WARP: the private key is damaged")
	}
	q, err := base64.StdEncoding.DecodeString(id.PeerKey)
	if err != nil || len(q) != 32 {
		return private, peer, errors.New("WARP: the peer key is damaged")
	}
	copy(private[:], p)
	copy(peer[:], q)
	return private, peer, nil
}

// Addresses are the tunnel's own addresses.
func (id *Identity) Addresses() []netip.Addr {
	var out []netip.Addr
	for _, s := range []string{id.Address4, id.Address6} {
		if a, err := netip.ParseAddr(strings.TrimSpace(s)); err == nil {
			out = append(out, a)
		}
	}
	return out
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
	if id.ID == "" || id.PrivateKey == "" {
		return nil, errors.New("WARP: the saved identity is incomplete")
	}
	return &id, nil
}

// Save writes the identity into dir, encrypted when the vault has a key.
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

type regResponse struct {
	ID      string `json:"id"`
	Token   string `json:"token"`
	Account struct {
		AccountType string `json:"account_type"`
		License     string `json:"license"`
	} `json:"account"`
	Config struct {
		ClientID string `json:"client_id"`
		Peers    []struct {
			PublicKey string `json:"public_key"`
		} `json:"peers"`
		Interface struct {
			Addresses struct {
				V4 string `json:"v4"`
				V6 string `json:"v6"`
			} `json:"addresses"`
		} `json:"interface"`
	} `json:"config"`
}

func (c *Client) call(ctx context.Context, method, path, token string, body any, out any) error {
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
	req.Header.Set("User-Agent", userAgent)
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
		if len(e.Errors) > 0 && e.Errors[0].Message != "" {
			return &APIError{Status: resp.StatusCode, Message: e.Errors[0].Message}
		}
		return &APIError{Status: resp.StatusCode, Message: http.StatusText(resp.StatusCode)}
	}
	if out != nil {
		return json.Unmarshal(data, out)
	}
	return nil
}

// APIError is an answer of the WARP API that is not a success.
type APIError struct {
	Status  int
	Message string
}

func (e *APIError) Error() string { return fmt.Sprintf("WARP API: %d %s", e.Status, e.Message) }

// Register registers a new key pair as a device.
func (c *Client) Register(ctx context.Context) (*Identity, error) {
	var private [32]byte
	if _, err := rand.Read(private[:]); err != nil {
		return nil, err
	}
	private[0] &= 248
	private[31] = (private[31] & 127) | 64
	public, err := curve25519.X25519(private[:], curve25519.Basepoint)
	if err != nil {
		return nil, err
	}
	body := map[string]any{
		"key":           base64.StdEncoding.EncodeToString(public),
		"install_id":    "",
		"fcm_token":     "",
		"tos":           time.Now().UTC().Format("2006-01-02T15:04:05.000Z"),
		"model":         "Android",
		"serial_number": "",
		"locale":        "en_US",
		"type":          "Android",
	}
	var r regResponse
	if err := c.call(ctx, http.MethodPost, "/reg", "", body, &r); err != nil {
		return nil, err
	}
	if r.ID == "" || r.Token == "" || len(r.Config.Peers) == 0 {
		return nil, errors.New("WARP API: the registration is incomplete")
	}
	return &Identity{
		ID:          r.ID,
		Token:       r.Token,
		PrivateKey:  base64.StdEncoding.EncodeToString(private[:]),
		PeerKey:     r.Config.Peers[0].PublicKey,
		Address4:    r.Config.Interface.Addresses.V4,
		Address6:    r.Config.Interface.Addresses.V6,
		ClientID:    r.Config.ClientID,
		AccountType: r.Account.AccountType,
		License:     r.Account.License,
	}, nil
}

// SetLicense moves the device to the account of a WARP+ license key and
// reads the account type back.
func (c *Client) SetLicense(ctx context.Context, id *Identity, license string) error {
	license = strings.TrimSpace(license)
	if !ValidLicense(license) {
		return errors.New("WARP: the license key is not valid (xxxxxxxx-xxxxxxxx-xxxxxxxx)")
	}
	if err := c.call(ctx, http.MethodPut, "/reg/"+id.ID+"/account", id.Token, map[string]string{"license": license}, nil); err != nil {
		return err
	}
	var acc struct {
		AccountType string `json:"account_type"`
		License     string `json:"license"`
	}
	if err := c.call(ctx, http.MethodGet, "/reg/"+id.ID+"/account", id.Token, nil, &acc); err != nil {
		return err
	}
	id.AccountType, id.License = acc.AccountType, license
	return nil
}

// ValidLicense checks the shape of a WARP+ key: three groups of eight
// letters and digits.
func ValidLicense(s string) bool {
	parts := strings.Split(s, "-")
	if len(parts) != 3 {
		return false
	}
	for _, p := range parts {
		if len(p) != 8 {
			return false
		}
		for _, r := range p {
			if !(r >= '0' && r <= '9' || r >= 'a' && r <= 'z' || r >= 'A' && r <= 'Z') {
				return false
			}
		}
	}
	return true
}
