// Package version holds build and protocol version constants shared by the
// AudioDrop Relay binaries.
package version

const (
	// Version is the AudioDrop Relay release version (independent from the
	// AudioDrop LAN app version).
	Version = "0.3.0"

	// Protocol is the ARP protocol version implemented by this module
	// (relay.proto proto_min/proto_max range must contain this value).
	Protocol = 1
)
