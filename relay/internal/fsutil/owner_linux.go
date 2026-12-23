//go:build linux

package fsutil

import (
	"os"
	"os/user"
	"strconv"
)

// SetOwner applies owner (one of the Owner* constants) to path. It is
// best-effort and only has an effect when running as root on Linux: a missing
// group or a filesystem that does not support chown is ignored (the file
// keeps the process default ownership).
func SetOwner(path, owner string) {
	if owner == "" || os.Geteuid() != 0 {
		return
	}
	switch owner {
	case OwnerRoot:
		_ = os.Chown(path, 0, 0)
	case OwnerService:
		gr, err := user.LookupGroup("audiodrop")
		if err != nil {
			return
		}
		gid, err := strconv.Atoi(gr.Gid)
		if err != nil {
			return
		}
		_ = os.Chown(path, 0, gid)
	}
}

// ServiceGroupAvailable reports whether the audiodrop group exists. Callers
// running as root on Linux can use it to warn that files could not be chowned
// to root:audiodrop.
func ServiceGroupAvailable() bool {
	if os.Geteuid() != 0 {
		return true
	}
	_, err := user.LookupGroup("audiodrop")
	return err == nil
}
