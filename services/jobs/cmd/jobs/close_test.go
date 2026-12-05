package main

import (
	"testing"
	"time"
)

func TestCloseWithinReturnsTrueWhenCloseFinishes(t *testing.T) {
	ran := false
	if !closeWithin(func() { ran = true }, time.Second) {
		t.Fatal("closeWithin reported a timeout for a close that returns at once")
	}
	if !ran {
		t.Fatal("close function never ran")
	}
}

func TestCloseWithinGivesUpOnAStuckClose(t *testing.T) {
	block := make(chan struct{})
	defer close(block)
	start := time.Now()
	if closeWithin(func() { <-block }, 50*time.Millisecond) {
		t.Fatal("closeWithin reported success for a close that never returns")
	}
	if d := time.Since(start); d > 2*time.Second {
		t.Fatalf("closeWithin waited %v, want about the timeout", d)
	}
}
