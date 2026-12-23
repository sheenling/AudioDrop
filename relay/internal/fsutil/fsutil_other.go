//go:build !linux

package fsutil

// SetOwner is a no-op outside Linux.
func SetOwner(path, owner string) {}

// ServiceGroupAvailable always reports true outside Linux (ownership is not
// managed there).
func ServiceGroupAvailable() bool { return true }
