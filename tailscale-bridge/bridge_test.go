package tailnetbridge

import (
	"fmt"
	"strings"
	"testing"
)

func TestSanitizeErrorRedactsAuthKeys(t *testing.T) {
	// Keep the token-shaped values split so secret scanners do not mistake a
	// unit-test fixture for a live Tailscale auth key.
	prefix := "tskey-" + "auth-"
	key := prefix + "exampleSecret_123456"
	other := prefix + "other-secret"
	err := fmt.Errorf("login %s failed; another %s was seen", key, other)
	got := sanitizeError(err, key)
	if strings.Contains(got, "exampleSecret") || strings.Contains(got, "other-secret") {
		t.Fatalf("sanitizeError leaked an auth key: %q", got)
	}
	if !strings.Contains(got, "[redacted]") {
		t.Fatalf("sanitizeError did not mark redacted text: %q", got)
	}
}

func TestStatusMessageUsesSafeDefaults(t *testing.T) {
	if got := statusMessage("Running", false, false); got != "Connected to tailnet" {
		t.Fatalf("unexpected Running message: %q", got)
	}
	if got := statusMessage("NeedsLogin", true, true); !strings.Contains(got, "auth key") {
		t.Fatalf("NeedsLogin should explain the auth-key problem: %q", got)
	}
}
