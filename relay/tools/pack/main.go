// Command pack creates a zip archive from a directory tree using only the Go
// standard library, so relay/build.sh works on machines without a zip tool.
//
// Files under bin/ and scripts/*.sh get executable permission bits in the zip
// header; everything else is stored as 0644. Entries are written in sorted
// order for reproducible archives.
package main

import (
	"archive/zip"
	"flag"
	"fmt"
	"io"
	"io/fs"
	"os"
	"path/filepath"
	"sort"
	"strings"
)

func main() {
	root := flag.String("root", "", "directory whose contents are archived")
	out := flag.String("out", "", "output zip file")
	flag.Parse()
	if *root == "" || *out == "" || flag.NArg() != 0 {
		fmt.Fprintln(os.Stderr, "usage: pack -root DIR -out FILE.zip")
		os.Exit(2)
	}
	if err := pack(*root, *out); err != nil {
		fmt.Fprintln(os.Stderr, "pack:", err)
		os.Exit(1)
	}
}

func pack(root, out string) error {
	absRoot, err := filepath.Abs(root)
	if err != nil {
		return err
	}
	st, err := os.Stat(absRoot)
	if err != nil {
		return err
	}
	if !st.IsDir() {
		return fmt.Errorf("%s is not a directory", root)
	}
	var entries []string
	err = filepath.WalkDir(absRoot, func(path string, d fs.DirEntry, err error) error {
		if err != nil {
			return err
		}
		if d.IsDir() {
			return nil
		}
		rel, err := filepath.Rel(absRoot, path)
		if err != nil {
			return err
		}
		entries = append(entries, filepath.ToSlash(rel))
		return nil
	})
	if err != nil {
		return err
	}
	sort.Strings(entries)

	if err := os.MkdirAll(filepath.Dir(out), 0o755); err != nil {
		return err
	}
	tmp := out + ".tmp"
	f, err := os.Create(tmp)
	if err != nil {
		return err
	}
	cleanup := func() {
		_ = f.Close()
		_ = os.Remove(tmp)
	}
	zw := zip.NewWriter(f)
	type written struct {
		name string
		size int64
	}
	var report []written
	for _, rel := range entries {
		full := filepath.Join(absRoot, filepath.FromSlash(rel))
		info, err := os.Stat(full)
		if err != nil {
			cleanup()
			return err
		}
		hdr, err := zip.FileInfoHeader(info)
		if err != nil {
			cleanup()
			return err
		}
		hdr.Name = rel
		hdr.Method = zip.Deflate
		mode := os.FileMode(0o644)
		if strings.HasPrefix(rel, "bin/") || (strings.HasPrefix(rel, "scripts/") && strings.HasSuffix(rel, ".sh")) {
			mode = 0o755
		}
		hdr.SetMode(mode)
		w, err := zw.CreateHeader(hdr)
		if err != nil {
			cleanup()
			return err
		}
		src, err := os.Open(full)
		if err != nil {
			cleanup()
			return err
		}
		n, copyErr := io.Copy(w, src)
		_ = src.Close()
		if copyErr != nil {
			cleanup()
			return copyErr
		}
		report = append(report, written{name: rel, size: n})
	}
	if err := zw.Close(); err != nil {
		cleanup()
		return err
	}
	if err := f.Sync(); err != nil {
		cleanup()
		return err
	}
	if err := f.Close(); err != nil {
		_ = os.Remove(tmp)
		return err
	}
	if err := os.Rename(tmp, out); err != nil {
		_ = os.Remove(tmp)
		return err
	}
	outInfo, err := os.Stat(out)
	if err != nil {
		return err
	}
	fmt.Printf("pack: %s (%d files, %d bytes)\n", out, len(report), outInfo.Size())
	for _, r := range report {
		fmt.Printf("  %-32s %10d bytes\n", r.name, r.size)
	}
	return nil
}
