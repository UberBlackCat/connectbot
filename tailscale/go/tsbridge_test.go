package tsbridge

import "testing"

func TestParseInterfaces(t *testing.T) {
	js := `[{"name":"wlan0","index":30,"mtu":1500,"up":true,"broadcast":true,"loopback":false,"pointToPoint":false,"multicast":true,
	  "addrs":[{"ip":"10.1.2.40","prefixLen":24},{"ip":"fe80::1%wlan0","prefixLen":64},{"ip":"bogus","prefixLen":8},{"ip":"10.0.0.1","prefixLen":40}]},
	 {"name":"lo","index":1,"mtu":65536,"up":true,"loopback":true,"addrs":[{"ip":"127.0.0.1","prefixLen":8}]}]`
	ifs, err := parseInterfaces([]byte(js))
	if err != nil {
		t.Fatal(err)
	}
	if len(ifs) != 2 {
		t.Fatalf("got %d interfaces", len(ifs))
	}
	if !ifs[0].IsUp() || ifs[0].IsLoopback() || !ifs[1].IsLoopback() {
		t.Fatalf("flags wrong: %v %v", ifs[0].Flags, ifs[1].Flags)
	}
	addrs, _ := ifs[0].Addrs()
	if len(addrs) != 2 || addrs[0].String() != "10.1.2.40/24" || addrs[1].String() != "fe80::1/64" {
		t.Fatalf("addrs: %v", addrs)
	}
}

func TestShouldRouteWithoutServer(t *testing.T) {
	cases := map[string]bool{
		"100.101.102.103":          true,
		"[fd7a:115c:a1e0::1]":      true,
		"100.63.0.1":               false,
		"198.51.100.10":            false,
		"server-1.tail1234.ts.net": true,
		"server-1":                 false,
		"example.com":              false,
		"":                         false,
	}
	for host, want := range cases {
		if got := ShouldRoute(host); got != want {
			t.Errorf("ShouldRoute(%q) = %v, want %v", host, got, want)
		}
	}
}

func TestStatusWithoutServer(t *testing.T) {
	if got := StatusJSON(); got != `{"state":"Stopped","peers":[]}` {
		t.Fatalf("status: %s", got)
	}
}
