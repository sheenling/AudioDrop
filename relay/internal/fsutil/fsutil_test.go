package fsutil_test

import (
	"os"
	"path/filepath"
	"runtime"
	"testing"

	"github.com/sheenling/AudioDrop/relay/internal/fsutil"
)

func TestWriteFileAtomicCreateAndReplace(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "server.key")

	if err := fsutil.WriteFileAtomic(path, []byte("first"), 0o640, fsutil.OwnerService); err != nil {
		t.Fatalf("WriteFileAtomic create: %v", err)
	}
	if data, err := os.ReadFile(path); err != nil || string(data) != "first" {
		t.Fatalf("read back: %q, %v", data, err)
	}
	// Replace atomically with new content and different mode.
	if err := fsutil.WriteFileAtomic(path, []byte("second-content"), 0o600, fsutil.OwnerRoot); err != nil {
		t.Fatalf("WriteFileAtomic replace: %v", err)
	}
	if data, err := os.ReadFile(path); err != nil || string(data) != "second-content" {
		t.Fatalf("read back after replace: %q, %v", data, err)
	}
	if runtime.GOOS == "linux" {
		st, err := os.Stat(path)
		if err != nil {
			t.Fatal(err)
		}
		if perm := st.Mode().Perm(); perm != 0o600 {
			t.Fatalf("perm = %o, want 0600", perm)
		}
	}
	// No temporary files left behind.
	entries, err := os.ReadDir(dir)
	if err != nil {
		t.Fatal(err)
	}
	if len(entries) != 1 || entries[0].Name() != "server.key" {
		names := make([]string, 0, len(entries))
		for _, e := range entries {
			names = append(names, e.Name())
		}
		t.Fatalf("leftover files: %v", names)
	}
}

func TestWriteFileAtomicMissingDir(t *testing.T) {
	if err := fsutil.WriteFileAtomic(filepath.Join(t.TempDir(), "nope", "x"), []byte("x"), 0o600, ""); err == nil {
		t.Fatal("expected error for missing directory")
	}
}

func TestEnsureDir(t *testing.T) {
	dir := filepath.Join(t.TempDir(), "etc", "audiodrop")
	if err := fsutil.EnsureDir(dir, 0o750, fsutil.OwnerService); err != nil {
		t.Fatalf("EnsureDir: %v", err)
	}
	st, err := os.Stat(dir)
	if err != nil || !st.IsDir() {
		t.Fatalf("stat: %v", err)
	}
	if runtime.GOOS == "linux" && st.Mode().Perm() != 0o750 {
		t.Fatalf("dir perm = %o, want 0750", st.Mode().Perm())
	}
	// Idempotent.
	if err := fsutil.EnsureDir(dir, 0o750, fsutil.OwnerService); err != nil {
		t.Fatalf("EnsureDir again: %v", err)
	}
}
