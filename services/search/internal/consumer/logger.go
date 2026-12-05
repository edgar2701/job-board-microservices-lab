package consumer

import (
	"log/slog"

	"github.com/twmb/franz-go/pkg/kgo"
)

// kgoLogger sends the warnings and errors of the franz-go client to slog. Without it a dead broker is silent: the
// client retries inside and PollFetches reports nothing for a long while.
type kgoLogger struct {
	log *slog.Logger
}

// Level keeps the client quiet below warnings (no per-request debug or info lines).
func (l kgoLogger) Level() kgo.LogLevel { return kgo.LogLevelWarn }

// Log forwards warnings and errors with their key/value pairs.
func (l kgoLogger) Log(level kgo.LogLevel, msg string, keyvals ...any) {
	switch level {
	case kgo.LogLevelError:
		l.log.Error("kafka client: "+msg, keyvals...)
	case kgo.LogLevelWarn:
		l.log.Warn("kafka client: "+msg, keyvals...)
	}
}
