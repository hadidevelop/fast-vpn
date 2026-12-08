package mobile

import (
	"context"
	"encoding/hex"
	"errors"
	"net"
	"net/http"
	"runtime/debug"
	"sync"
	"time"

	"github.com/armanlife/arman-vpn-client/core/internal/accounts"
	"github.com/armanlife/arman-vpn-client/core/internal/iproutes"
	"github.com/armanlife/arman-vpn-client/core/internal/logx"
	"github.com/armanlife/arman-vpn-client/core/internal/netstack"
	"github.com/armanlife/arman-vpn-client/core/internal/service"
	"github.com/armanlife/arman-vpn-client/core/internal/share"
	"github.com/armanlife/arman-vpn-client/core/internal/vault"
)

// The app's API beside the dashboard's, under /api/mobile/ (core/doc/MOBILE.md).

var (
	shareMu  sync.Mutex
	shareSrv *share.Server
	shareCfg share.Config
)

var keyMu sync.Mutex
var appKey []byte

// SetVaultKey sets the key (64 hex digits) the app keeps in the Android
// Keystore; account data is encrypted with it. Call it before Start.
func SetVaultKey(hexKey string) error {
	key, err := hex.DecodeString(hexKey)
	if err != nil || len(key) != 32 {
		return errors.New("the key must be 64 hex digits")
	}
	keyMu.Lock()
	appKey = key
	keyMu.Unlock()
	return nil
}

// prepareVault sets the vault's key, the app's or one derived for this
// device, and seals account files written before.
func prepareVault(dir string) error {
	keyMu.Lock()
	key := appKey
	keyMu.Unlock()
	if key == nil {
		k, err := vault.DeviceKey(dir)
		if err != nil {
			return err
		}
		key = k
	}
	if err := vault.SetKey(key); err != nil {
		return err
	}
	store, err := accounts.OpenStore(dir)
	if err != nil {
		return err
	}
	return store.SealAll()
}

// limitMemory keeps the Go heap small on 32-bit phones (an A04 has
// little address space for the app), and bounds it elsewhere too.
func limitMemory() {
	if netstack.SmallDevice() {
		debug.SetMemoryLimit(160 << 20)
		debug.SetGCPercent(50)
		return
	}
	debug.SetMemoryLimit(512 << 20)
}

func registerAPI() {
	service.HandleAPI("GET /api/mobile/status", handleStatus)
	service.HandleAPI("POST /api/mobile/vpn/stop", func(w http.ResponseWriter, r *http.Request) {
		StopVPN()
		service.WriteJSON(w, http.StatusOK, Status())
	})
	service.HandleAPI("GET /api/mobile/warp", func(w http.ResponseWriter, r *http.Request) {
		service.WriteJSON(w, http.StatusOK, warpFor(runDir).Status())
	})
	service.HandleAPI("GET /api/mobile/masque", func(w http.ResponseWriter, r *http.Request) {
		service.WriteJSON(w, http.StatusOK, masqueFor(runDir).Status())
	})
	service.HandleAPI("POST /api/mobile/warp/scan", handleWarpScan)
	service.HandleAPI("POST /api/mobile/warp/license", handleWarpLicense)
	service.HandleAPI("POST /api/mobile/warp/endpoint", handleWarpEndpoint)
	service.HandleAPI("GET /api/mobile/share", handleShareGet)
	service.HandleAPI("POST /api/mobile/share", handleShareSet)
	service.HandleAPI("GET /api/mobile/routes/iran", func(w http.ResponseWriter, r *http.Request) {
		service.WriteJSON(w, http.StatusOK, iproutes.IranSplit())
	})
	registerModesAPI()
}

type statusReply struct {
	VPNStatus
	CoreOn   bool       `json:"core_on"`
	Small    bool       `json:"small_device"`
	Share    shareState `json:"share"`
	WarpPlus bool       `json:"warp_plus"`
}

func handleStatus(w http.ResponseWriter, r *http.Request) {
	reply := statusReply{VPNStatus: Status(), Small: netstack.SmallDevice(), Share: currentShare()}
	if d := daemon(); d != nil {
		reply.CoreOn = d.IsOn()
	}
	reply.WarpPlus = warpFor(runDir).Status().Plus
	service.WriteJSON(w, http.StatusOK, reply)
}

func handleWarpScan(w http.ResponseWriter, r *http.Request) {
	ctx, cancel := context.WithTimeout(r.Context(), 60*time.Second)
	defer cancel()
	res, err := warpFor(runDir).Scan(ctx)
	if err != nil {
		service.WriteError(w, http.StatusBadGateway, err.Error())
		return
	}
	service.WriteJSON(w, http.StatusOK, map[string]any{"endpoints": res})
}

func handleWarpLicense(w http.ResponseWriter, r *http.Request) {
	var req struct {
		License string `json:"license"`
	}
	if !service.ReadJSON(w, r, &req) {
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 45*time.Second)
	defer cancel()
	if err := warpFor(runDir).SetLicense(ctx, req.License); err != nil {
		service.WriteError(w, http.StatusBadRequest, err.Error())
		return
	}
	service.WriteJSON(w, http.StatusOK, warpFor(runDir).Status())
}

func handleWarpEndpoint(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Endpoint string `json:"endpoint"`
	}
	if !service.ReadJSON(w, r, &req) {
		return
	}
	if err := warpFor(runDir).Use(req.Endpoint); err != nil {
		service.WriteError(w, http.StatusBadRequest, err.Error())
		return
	}
	service.WriteJSON(w, http.StatusOK, warpFor(runDir).Status())
}

type shareState struct {
	On        bool     `json:"on"`
	Port      int      `json:"port,omitempty"`
	Listening []string `json:"listening,omitempty"`
	Login     bool     `json:"login"`
	Clients   int      `json:"clients"`
	Blocked   []string `json:"blocked,omitempty"`
}

func currentShare() shareState {
	shareMu.Lock()
	defer shareMu.Unlock()
	if shareSrv == nil {
		return shareState{}
	}
	return shareState{
		On: true, Port: shareCfg.Port, Listening: shareSrv.Listening(), Login: shareCfg.Username != "",
		Clients: shareSrv.Clients(), Blocked: shareSrv.Blocked(),
	}
}

func handleShareGet(w http.ResponseWriter, r *http.Request) {
	service.WriteJSON(w, http.StatusOK, currentShare())
}

func handleShareSet(w http.ResponseWriter, r *http.Request) {
	var req struct {
		On bool `json:"on"`
		share.Config
	}
	if !service.ReadJSON(w, r, &req) {
		return
	}
	stopShare()
	if req.On {
		if err := startShare(req.Config); err != nil {
			service.WriteError(w, http.StatusBadRequest, err.Error())
			return
		}
	}
	service.WriteJSON(w, http.StatusOK, currentShare())
}

func startShare(cfg share.Config) error {
	srv, err := share.Start(cfg, dialShared)
	if err != nil {
		return err
	}
	shareMu.Lock()
	shareSrv, shareCfg = srv, cfg
	shareMu.Unlock()
	return nil
}

func stopShare() {
	shareMu.Lock()
	srv := shareSrv
	shareSrv = nil
	shareMu.Unlock()
	if srv != nil {
		srv.Close()
		logx.Info("sharing stopped")
	}
}

// dialShared carries a shared device's connection the way the VPN's mode
// does.
func dialShared(ctx context.Context, target, client string) (net.Conn, error) {
	if s := currentVPN(); s != nil && (s.mode == ModeWarp || s.mode == ModeMasque) {
		return dialTunnel(ctx, s, target)
	}
	if s := currentVPN(); s != nil && streamMode(s.mode) {
		if p := s.currentPath(); p != nil {
			return p.Dial(ctx, target)
		}
		return nil, errTunnelDown
	}
	d := daemon()
	if d == nil {
		return nil, errors.New("the core does not run")
	}
	return d.DialShared(target, client)
}
