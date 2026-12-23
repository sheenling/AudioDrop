package token

import (
	"errors"
	"fmt"
	"os"

	"github.com/sheenling/AudioDrop/relay/internal/fsutil"
)

// KeyFilePerm is the mode of token.key (0640 root:audiodrop).
const KeyFilePerm os.FileMode = 0o640

// LoadKeyFile reads a raw 32-byte token key file.
func LoadKeyFile(path string) ([]byte, error) {
	data, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	if len(data) != KeySize {
		return nil, fmt.Errorf("token: key file %s must contain exactly %d raw bytes (got %d)", path, KeySize, len(data))
	}
	return data, nil
}

// SaveKeyFile atomically writes key to path with mode 0640 and best-effort
// ownership root:audiodrop.
func SaveKeyFile(path string, key []byte) error {
	if len(key) != KeySize {
		return errors.New("token: key must be 32 bytes")
	}
	return fsutil.WriteFileAtomic(path, key, KeyFilePerm, fsutil.OwnerService)
}
