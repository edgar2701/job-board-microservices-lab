// Package config reads the Jobs service settings from the environment and loads the JWT verification key.
// Error messages name a variable or file role and never echo a value or key material.
package config

import (
	"crypto/rsa"
	"crypto/x509"
	"encoding/pem"
	"errors"
	"net"
	"os"
	"strconv"
)

const (
	defaultPort        = 8083
	defaultBindAddress = "127.0.0.1"
	defaultTopic       = "jobs.events"
	minRSABits         = 2048
)

// Config holds the validated settings of the service.
type Config struct {
	Port             int
	BindAddress      string
	DatabaseURL      string
	KafkaBootstrap   string
	JWTPublicKeyFile string
	EventsTopic      string
}

// Load reads the settings through env (os.Getenv in production).
func Load(env func(string) string) (Config, error) {
	cfg := Config{Port: defaultPort, BindAddress: defaultBindAddress, EventsTopic: defaultTopic}
	if raw := env("BIND_ADDRESS"); raw != "" {
		if net.ParseIP(raw) == nil {
			return Config{}, errors.New("BIND_ADDRESS must be an IP address (127.0.0.1 by default, 0.0.0.0 in containers)")
		}
		cfg.BindAddress = raw
	}
	if raw := env("PORT"); raw != "" {
		p, err := strconv.Atoi(raw)
		if err != nil || p < 1 || p > 65535 {
			return Config{}, errors.New("PORT must be an integer from 1 to 65535")
		}
		cfg.Port = p
	}
	cfg.DatabaseURL = env("DATABASE_URL")
	if cfg.DatabaseURL == "" {
		return Config{}, errors.New("DATABASE_URL is required")
	}
	cfg.JWTPublicKeyFile = env("JWT_PUBLIC_KEY_FILE")
	if cfg.JWTPublicKeyFile == "" {
		return Config{}, errors.New("JWT_PUBLIC_KEY_FILE is required: the service refuses to start without a token verification key")
	}
	cfg.KafkaBootstrap = env("KAFKA_BOOTSTRAP_SERVERS")
	if t := env("EVENTS_TOPIC"); t != "" {
		cfg.EventsTopic = t
	}
	return cfg, nil
}

// LoadPublicKey reads an X.509 SPKI PEM RSA public key of at least 2048 bits.
func LoadPublicKey(path string) (*rsa.PublicKey, error) {
	data, err := os.ReadFile(path)
	if err != nil {
		return nil, errors.New("JWT_PUBLIC_KEY_FILE cannot be read")
	}
	block, _ := pem.Decode(data)
	if block == nil || block.Type != "PUBLIC KEY" {
		return nil, errors.New("JWT_PUBLIC_KEY_FILE must hold an X.509 SPKI PEM public key (BEGIN PUBLIC KEY)")
	}
	parsed, err := x509.ParsePKIXPublicKey(block.Bytes)
	if err != nil {
		return nil, errors.New("JWT_PUBLIC_KEY_FILE holds an invalid public key")
	}
	key, ok := parsed.(*rsa.PublicKey)
	if !ok {
		return nil, errors.New("JWT_PUBLIC_KEY_FILE must hold an RSA public key")
	}
	if key.N.BitLen() < minRSABits {
		return nil, errors.New("JWT_PUBLIC_KEY_FILE RSA key must be at least 2048 bits")
	}
	return key, nil
}
