package accounts

import (
	"os"
	"path/filepath"

	"github.com/armanlife/arman-vpn-client/core/internal/securefile"
	"github.com/armanlife/arman-vpn-client/core/internal/vault"
)

// Account files and credentials are encrypted when the vault has a key
// (vault.SetKey); a file written before that is read as it is and sealed
// when next written.

func readSealed(path string) ([]byte, error) {
	data, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	return vault.Open(data)
}

func writeSealed(path string, data []byte) error {
	sealed, err := vault.Seal(data)
	if err != nil {
		return err
	}
	return securefile.WritePrivate(path, sealed)
}

// SealAll rewrites every account's files with the vault's key, so that
// files from before the key was set do not stay readable.
func (s *Store) SealAll() error {
	if !vault.Enabled() {
		return nil
	}
	list, err := s.List()
	if err != nil {
		return err
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, acc := range list {
		for _, name := range []string{accountFileName, credentialsFileName} {
			path := filepath.Join(s.dir, acc.ID, name)
			raw, err := os.ReadFile(path)
			if err != nil || vault.IsSealed(raw) {
				continue
			}
			if err := writeSealed(path, raw); err != nil {
				return err
			}
		}
	}
	return nil
}
