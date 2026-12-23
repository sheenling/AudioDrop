package server

import (
	"encoding/json"
	"errors"
	"fmt"
	"os"
)

// Limits configures the relay's admission limits. A zero or negative value in
// server.json (or a missing key) falls back to the default.
type Limits struct {
	MaxClients           int `json:"max_clients"`
	MaxRooms             int `json:"max_rooms"`
	MaxClientsPerRoom    int `json:"max_clients_per_room"`
	MaxPublishersPerRoom int `json:"max_publishers_per_room"`
	MaxStreamsPerRoom    int `json:"max_streams_per_room"`
	MaxStreamsPerClient  int `json:"max_streams_per_client"`
	MaxSubsPerClient     int `json:"max_subs_per_client"`
}

// DefaultLimits returns the documented relay limits.
func DefaultLimits() Limits {
	return Limits{
		MaxClients:           64,
		MaxRooms:             64,
		MaxClientsPerRoom:    16,
		MaxPublishersPerRoom: 8,
		MaxStreamsPerRoom:    16,
		MaxStreamsPerClient:  2,
		MaxSubsPerClient:     16,
	}
}

// WithDefaults returns l with every non-positive field replaced by its
// default.
func (l Limits) WithDefaults() Limits {
	d := DefaultLimits()
	if l.MaxClients <= 0 {
		l.MaxClients = d.MaxClients
	}
	if l.MaxRooms <= 0 {
		l.MaxRooms = d.MaxRooms
	}
	if l.MaxClientsPerRoom <= 0 {
		l.MaxClientsPerRoom = d.MaxClientsPerRoom
	}
	if l.MaxPublishersPerRoom <= 0 {
		l.MaxPublishersPerRoom = d.MaxPublishersPerRoom
	}
	if l.MaxStreamsPerRoom <= 0 {
		l.MaxStreamsPerRoom = d.MaxStreamsPerRoom
	}
	if l.MaxStreamsPerClient <= 0 {
		l.MaxStreamsPerClient = d.MaxStreamsPerClient
	}
	if l.MaxSubsPerClient <= 0 {
		l.MaxSubsPerClient = d.MaxSubsPerClient
	}
	return l
}

// Config is the on-disk server.json configuration.
type Config struct {
	Listen       string `json:"listen"`
	PublicHost   string `json:"public_host"`
	PublicPort   int    `json:"public_port"`
	CertFile     string `json:"cert_file"`
	KeyFile      string `json:"key_file"`
	TokenKeyFile string `json:"token_key_file"`
	Limits       Limits `json:"limits"`
}

// LoadConfig reads and validates a server.json file. Missing or zero limits
// are filled with defaults; the returned Config always carries effective
// limits.
func LoadConfig(path string) (*Config, error) {
	data, err := os.ReadFile(path)
	if err != nil {
		return nil, fmt.Errorf("server: read config: %w", err)
	}
	var cfg Config
	if err := json.Unmarshal(data, &cfg); err != nil {
		return nil, fmt.Errorf("server: parse config %s: %w", path, err)
	}
	if cfg.Listen == "" {
		cfg.Listen = ":443"
	}
	cfg.Limits = cfg.Limits.WithDefaults()
	if err := cfg.Validate(); err != nil {
		return nil, err
	}
	return &cfg, nil
}

// Validate checks the fields required by the serve command.
func (c *Config) Validate() error {
	if c.Listen == "" {
		return errors.New("server: config listen address is required")
	}
	if c.CertFile == "" || c.KeyFile == "" || c.TokenKeyFile == "" {
		return errors.New("server: config cert_file, key_file and token_key_file are required")
	}
	return nil
}

// MarshalJSONIndent renders cfg as indented JSON with a trailing newline for
// server.json.
func (c *Config) MarshalJSONIndent() ([]byte, error) {
	data, err := json.MarshalIndent(c, "", "  ")
	if err != nil {
		return nil, err
	}
	return append(data, '\n'), nil
}
