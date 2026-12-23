// Package fsutil contains small filesystem helpers shared by the server
// commands: atomic file replacement and best-effort service ownership.
package fsutil

import (
	"os"
	"path/filepath"
)

// Ownership specs understood by SetOwner. They are intentionally simple
// strings so callers do not have to depend on platform specific uid/gid types.
const (
	// OwnerRoot is "root:root".
	OwnerRoot = "root:root"
	// OwnerService is "root:audiodrop" (the audiodrop system group).
	OwnerService = "root:audiodrop"
)

// EnsureDir creates dir (and missing parents) with the given permissions and
// applies the ownership spec best-effort. Existing entries are chmod'ed too so
// a directory created under a restrictive or permissive umask still ends up
// with the requested mode.
func EnsureDir(dir string, perm os.FileMode, owner string) error {
	if err := os.MkdirAll(dir, perm); err != nil {
		return err
	}
	if err := os.Chmod(dir, perm); err != nil {
		return err
	}
	SetOwner(dir, owner)
	return nil
}

// WriteFileAtomic writes data to path by creating a temporary file in the same
// directory, applying perm before any data is written, fsyncing, optionally
// changing ownership (best-effort) and renaming it over path. A crash either
// leaves the previous file intact or the complete new file.
func WriteFileAtomic(path string, data []byte, perm os.FileMode, owner string) (err error) {
	dir := filepath.Dir(path)
	tmp, err := os.CreateTemp(dir, "."+filepath.Base(path)+".tmp-*")
	if err != nil {
		return err
	}
	tmpName := tmp.Name()
	defer func() {
		if err != nil {
			_ = tmp.Close()
			_ = os.Remove(tmpName)
		}
	}()

	if err = tmp.Chmod(perm); err != nil {
		return err
	}
	if _, err = tmp.Write(data); err != nil {
		return err
	}
	if err = tmp.Sync(); err != nil {
		return err
	}
	if err = tmp.Close(); err != nil {
		return err
	}
	SetOwner(tmpName, owner)
	if err = os.Rename(tmpName, path); err != nil {
		return err
	}
	syncDir(dir)
	return nil
}

// syncDir fsyncs a directory so a rename is durable. It is best-effort: many
// platforms (and Windows in particular) do not allow opening or syncing a
// directory, which is not an error for our purposes.
func syncDir(dir string) {
	d, err := os.Open(dir)
	if err != nil {
		return
	}
	_ = d.Sync()
	_ = d.Close()
}
