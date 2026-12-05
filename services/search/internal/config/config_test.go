package config

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/rsa"
	"crypto/x509"
	"encoding/pem"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func envMap(m map[string]string) func(string) string {
	return func(k string) string { return m[k] }
}

func requiredEnv() map[string]string {
	return map[string]string{
		"DATABASE_URL":            "postgres://jobs_svc:pw@127.0.0.1:5432/jobs",
		"JWT_PUBLIC_KEY_FILE":     "/keys/public.pem",
		"KAFKA_BOOTSTRAP_SERVERS": "127.0.0.1:9092",
	}
}

func TestLoadDefaults(t *testing.T) {
	cfg, err := Load(envMap(requiredEnv()))
	if err != nil {
		t.Fatalf("Load: %v", err)
	}
	if cfg.Port != 8085 {
		t.Errorf("Port = %d, want 8085", cfg.Port)
	}
	if cfg.KafkaBootstrap != "127.0.0.1:9092" {
		t.Errorf("KafkaBootstrap = %q, want the value of KAFKA_BOOTSTRAP_SERVERS", cfg.KafkaBootstrap)
	}
	if cfg.DatabaseURL != requiredEnv()["DATABASE_URL"] || cfg.JWTPublicKeyFile != "/keys/public.pem" {
		t.Errorf("required values not copied: %+v", cfg)
	}
}

func TestLoadOverrides(t *testing.T) {
	env := requiredEnv()
	env["PORT"] = "9001"
	env["KAFKA_BOOTSTRAP_SERVERS"] = "127.0.0.1:9092"
	cfg, err := Load(envMap(env))
	if err != nil {
		t.Fatalf("Load: %v", err)
	}
	if cfg.Port != 9001 || cfg.KafkaBootstrap != "127.0.0.1:9092" {
		t.Errorf("overrides not applied: %+v", cfg)
	}
}

func TestConfigRequiresDatabaseURLAndKeyFile(t *testing.T) {
	for _, missing := range []string{"DATABASE_URL", "JWT_PUBLIC_KEY_FILE"} {
		env := requiredEnv()
		delete(env, missing)
		_, err := Load(envMap(env))
		if err == nil {
			t.Fatalf("Load without %s: want error", missing)
		}
		if !strings.Contains(err.Error(), missing) {
			t.Errorf("error %q does not name %s", err, missing)
		}
	}
}

func TestConfigRequiresKafkaBootstrap(t *testing.T) {
	env := requiredEnv()
	delete(env, "KAFKA_BOOTSTRAP_SERVERS")
	_, err := Load(envMap(env))
	if err == nil {
		t.Fatal("Load without KAFKA_BOOTSTRAP_SERVERS: want error")
	}
	if !strings.Contains(err.Error(), "KAFKA_BOOTSTRAP_SERVERS") {
		t.Errorf("error %q does not name KAFKA_BOOTSTRAP_SERVERS", err)
	}
}

func TestLoadRejectsBadPortWithoutEchoingValue(t *testing.T) {
	for _, bad := range []string{"abc-SECRETVALUE", "0", "65536", "-1"} {
		env := requiredEnv()
		env["PORT"] = bad
		_, err := Load(envMap(env))
		if err == nil {
			t.Fatalf("PORT=%q: want error", bad)
		}
		if !strings.Contains(err.Error(), "PORT") {
			t.Errorf("PORT=%q: error %q does not name PORT", bad, err)
		}
		if strings.Contains(err.Error(), "SECRETVALUE") {
			t.Errorf("error echoes the value: %q", err)
		}
	}
}

func spkiPEM(t *testing.T, pub any) []byte {
	t.Helper()
	der, err := x509.MarshalPKIXPublicKey(pub)
	if err != nil {
		t.Fatal(err)
	}
	return pem.EncodeToMemory(&pem.Block{Type: "PUBLIC KEY", Bytes: der})
}

func writeKey(t *testing.T, data []byte) string {
	t.Helper()
	path := filepath.Join(t.TempDir(), "public.pem")
	if err := os.WriteFile(path, data, 0o600); err != nil {
		t.Fatal(err)
	}
	return path
}

// bodyLine returns one base64 line of the PEM body: a leak check for error messages.
func bodyLine(pemBytes []byte) string {
	lines := strings.Split(string(pemBytes), "\n")
	return lines[1]
}

func TestLoadPublicKeyAccepts2048(t *testing.T) {
	priv, err := rsa.GenerateKey(rand.Reader, 2048)
	if err != nil {
		t.Fatal(err)
	}
	key, err := LoadPublicKey(writeKey(t, spkiPEM(t, &priv.PublicKey)))
	if err != nil {
		t.Fatalf("LoadPublicKey: %v", err)
	}
	if key.N.Cmp(priv.N) != 0 {
		t.Error("loaded key differs from the source key")
	}
}

func TestLoadPublicKeyRejections(t *testing.T) {
	weak, err := rsa.GenerateKey(rand.Reader, 1024)
	if err != nil {
		t.Fatal(err)
	}
	ec, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	pkcs1 := pem.EncodeToMemory(&pem.Block{Type: "RSA PUBLIC KEY", Bytes: x509.MarshalPKCS1PublicKey(&weak.PublicKey)})
	cases := map[string][]byte{
		"1024-bit rsa": spkiPEM(t, &weak.PublicKey),
		"ec key":       spkiPEM(t, &ec.PublicKey),
		"pkcs1 pem":    pkcs1,
		"garbage":      []byte("not a key SECRETBODYTEXT\n"),
	}
	for name, data := range cases {
		_, err := LoadPublicKey(writeKey(t, data))
		if err == nil {
			t.Errorf("%s: want error", name)
			continue
		}
		if strings.Contains(err.Error(), "SECRETBODYTEXT") || (strings.HasPrefix(string(data), "-----") && strings.Contains(err.Error(), bodyLine(data))) {
			t.Errorf("%s: error leaks key material: %q", name, err)
		}
	}
}

func TestLoadPublicKeyMissingFileDoesNotEchoPath(t *testing.T) {
	path := filepath.Join(t.TempDir(), "absent-PATHSECRET.pem")
	_, err := LoadPublicKey(path)
	if err == nil {
		t.Fatal("want error for a missing file")
	}
	if strings.Contains(err.Error(), "PATHSECRET") {
		t.Errorf("error echoes the path: %q", err)
	}
}

func TestConfigBindAddressDefault(t *testing.T) {
	cfg, err := Load(envMap(requiredEnv()))
	if err != nil {
		t.Fatalf("Load: %v", err)
	}
	if cfg.BindAddress != "127.0.0.1" {
		t.Errorf("BindAddress = %q, want 127.0.0.1", cfg.BindAddress)
	}
}

func TestConfigBindAddressOverride(t *testing.T) {
	env := requiredEnv()
	env["BIND_ADDRESS"] = "0.0.0.0"
	cfg, err := Load(envMap(env))
	if err != nil {
		t.Fatalf("Load: %v", err)
	}
	if cfg.BindAddress != "0.0.0.0" {
		t.Errorf("BindAddress = %q, want 0.0.0.0", cfg.BindAddress)
	}
}

func TestConfigBindAddressRejectsNonIP(t *testing.T) {
	env := requiredEnv()
	env["BIND_ADDRESS"] = "not-an-ip-SECRETADDR"
	_, err := Load(envMap(env))
	if err == nil {
		t.Fatal("BIND_ADDRESS=not-an-ip: want error")
	}
	if !strings.Contains(err.Error(), "BIND_ADDRESS") {
		t.Errorf("error %q does not name BIND_ADDRESS", err)
	}
	if strings.Contains(err.Error(), "SECRETADDR") {
		t.Errorf("error echoes the value: %q", err)
	}
}
