package db_test

import (
	"context"
	"strings"
	"testing"

	"jobboard/search/internal/db"
)

func TestOpenRejectsBadURLWithoutEchoingIt(t *testing.T) {
	const secret = "s3cr3t-pass"
	_, err := db.Open(context.Background(), "postgres://jobs_svc:"+secret+"@[::1")
	if err == nil {
		t.Fatal("Open accepted a malformed URL")
	}
	if strings.Contains(err.Error(), secret) {
		t.Fatalf("error echoes the URL: %v", err)
	}
}
