package consumer

import (
	"bytes"
	"log/slog"
	"strings"
	"testing"

	"github.com/twmb/franz-go/pkg/kgo"
)

func TestKgoLoggerForwardsOnlyWarningsAndErrors(t *testing.T) {
	var buf bytes.Buffer
	l := kgoLogger{log: slog.New(slog.NewJSONHandler(&buf, &slog.HandlerOptions{Level: slog.LevelDebug}))}
	if l.Level() != kgo.LogLevelWarn {
		t.Fatalf("Level() = %v, want warn", l.Level())
	}
	l.Log(kgo.LogLevelDebug, "debug line")
	l.Log(kgo.LogLevelInfo, "info line")
	if buf.Len() != 0 {
		t.Fatalf("debug and info must not be forwarded, got %q", buf.String())
	}
	l.Log(kgo.LogLevelWarn, "unable to dial", "broker", "127.0.0.1:1")
	l.Log(kgo.LogLevelError, "fetch failed")
	out := buf.String()
	for _, want := range []string{`"level":"WARN"`, `kafka client: unable to dial`, `"broker":"127.0.0.1:1"`, `"level":"ERROR"`, `kafka client: fetch failed`} {
		if !strings.Contains(out, want) {
			t.Errorf("output lacks %s: %s", want, out)
		}
	}
}
