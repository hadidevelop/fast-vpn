package mobile

import "testing"

func TestPreferStep(t *testing.T) {
	steps := []autoStep{{name: "masque"}, {name: "warp"}, {name: "xray"}, {name: "psiphon"}}
	names := func(s []autoStep) string {
		out := ""
		for _, x := range s {
			out += x.name + " "
		}
		return out
	}
	if got := names(preferStep(steps, "xray")); got != "xray masque warp psiphon " {
		t.Fatalf("got %q", got)
	}
	if got := names(preferStep(steps, "")); got != "masque warp xray psiphon " {
		t.Fatalf("got %q", got)
	}
	if got := names(preferStep(steps, "nope")); got != "masque warp xray psiphon " {
		t.Fatalf("got %q", got)
	}
	if got := names(preferStep(steps, "masque")); got != "masque warp xray psiphon " {
		t.Fatalf("got %q", got)
	}
}
