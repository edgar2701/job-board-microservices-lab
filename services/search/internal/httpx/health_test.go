package httpx

import (
	"context"
	"errors"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func TestHealthOK(t *testing.T) {
	rec := do(Health(func(ctx context.Context) error { return nil }), httptest.NewRequest("GET", "/health", nil))
	if rec.Code != 200 {
		t.Errorf("status %d, want 200", rec.Code)
	}
}

func TestHealthDownDoesNotEchoError(t *testing.T) {
	ping := func(ctx context.Context) error {
		return errors.New("dial postgres://user:HEALTHSECRET@db failed")
	}
	rec := do(Health(ping), httptest.NewRequest("GET", "/health", nil))
	if rec.Code != 503 {
		t.Errorf("status %d, want 503", rec.Code)
	}
	if strings.Contains(rec.Body.String(), "HEALTHSECRET") {
		t.Errorf("health body echoes the ping error: %q", rec.Body.String())
	}
}

func TestHealthHangingPingIsBounded(t *testing.T) {
	block := make(chan struct{})
	defer close(block)
	ping := func(ctx context.Context) error {
		<-block // ignores ctx entirely
		return nil
	}
	start := time.Now()
	rec := do(Health(ping), httptest.NewRequest("GET", "/health", nil))
	elapsed := time.Since(start)
	if rec.Code != 503 {
		t.Errorf("status %d, want 503", rec.Code)
	}
	if elapsed >= 3*time.Second {
		t.Errorf("health took %v with a hanging ping, want under 3s", elapsed)
	}
}

func TestHealthBoundedTo2s(t *testing.T) {
	block := make(chan struct{})
	defer close(block)
	ping := func(ctx context.Context) error {
		<-block // ignores ctx entirely
		return nil
	}
	start := time.Now()
	rec := do(Health(ping), httptest.NewRequest("GET", "/health", nil))
	elapsed := time.Since(start)
	if rec.Code != 503 {
		t.Errorf("status %d, want 503", rec.Code)
	}
	if elapsed >= 2500*time.Millisecond {
		t.Errorf("health took %v with a hanging ping, want within 2.5s", elapsed)
	}
}

func TestHealthPanickingPingAnswers503(t *testing.T) {
	ping := func(ctx context.Context) error {
		var p *int
		_ = *p // nil dereference inside the ping
		return nil
	}
	start := time.Now()
	rec := do(Health(ping), httptest.NewRequest("GET", "/health", nil))
	if rec.Code != 503 {
		t.Errorf("status %d, want 503", rec.Code)
	}
	if elapsed := time.Since(start); elapsed >= 3*time.Second {
		t.Errorf("health took %v with a panicking ping, want under 3s", elapsed)
	}
	if strings.Contains(rec.Body.String(), "nil") || strings.Contains(rec.Body.String(), "panic") {
		t.Errorf("health body leaks the panic: %q", rec.Body.String())
	}
}
