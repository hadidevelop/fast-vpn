package mobile

import (
	"strings"
	"testing"
)

func names(st []autoStep) string {
	var n []string
	for _, s := range st {
		n = append(n, s.name)
	}
	return strings.Join(n, ",")
}

func TestLearnedOrder(t *testing.T) {
	var steps []autoStep
	for _, n := range []string{"masque", "warp", "xray", "psiphon", "tor-masque", "tor"} {
		steps = append(steps, autoStep{name: n})
	}
	cases := []struct {
		first []string
		want  string
	}{
		{nil, "masque,warp,xray,psiphon,tor-masque,tor"},
		{[]string{"psiphon"}, "psiphon,masque,warp,xray,tor-masque,tor"},
		{[]string{"tor", "xray"}, "tor,xray,masque,warp,psiphon,tor-masque"},
		{[]string{"firefox", "nope", "warp", "warp"}, "warp,masque,xray,psiphon,tor-masque,tor"},
		{[]string{"tor", "psiphon", "xray", "warp", "masque"}, "tor,psiphon,xray,warp,masque,tor-masque"},
	}
	for _, c := range cases {
		if got := names(learnedOrder(steps, c.first)); got != c.want {
			t.Errorf("%v: got %s want %s", c.first, got, c.want)
		}
	}
	if len(learnedOrder(steps, []string{"tor"})) != len(steps) {
		t.Fatal("a step was lost")
	}
}
