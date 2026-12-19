package tsbridge

import (
	"encoding/json"
	"errors"
	"net"
	"net/netip"

	"tailscale.com/net/netmon"
)

type ifaceJSON struct {
	Name         string     `json:"name"`
	Index        int        `json:"index"`
	MTU          int        `json:"mtu"`
	Up           bool       `json:"up"`
	Broadcast    bool       `json:"broadcast"`
	Loopback     bool       `json:"loopback"`
	PointToPoint bool       `json:"pointToPoint"`
	Multicast    bool       `json:"multicast"`
	Addrs        []addrJSON `json:"addrs"`
}

type addrJSON struct {
	IP        string `json:"ip"`
	PrefixLen int    `json:"prefixLen"`
}

func getInterfaces() ([]netmon.Interface, error) {
	p := platform.Load()
	if p == nil || *p == nil {
		return nil, errors.New("no platform")
	}
	js, err := (*p).InterfacesJSON()
	if err != nil {
		return nil, err
	}
	return parseInterfaces([]byte(js))
}

// parseInterfaces turns the JSON from Platform.InterfacesJSON into netmon
// interfaces. Malformed addresses are skipped.
func parseInterfaces(js []byte) ([]netmon.Interface, error) {
	var in []ifaceJSON
	if err := json.Unmarshal(js, &in); err != nil {
		return nil, err
	}
	out := make([]netmon.Interface, 0, len(in))
	for _, i := range in {
		var flags net.Flags
		if i.Up {
			flags |= net.FlagUp | net.FlagRunning
		}
		if i.Broadcast {
			flags |= net.FlagBroadcast
		}
		if i.Loopback {
			flags |= net.FlagLoopback
		}
		if i.PointToPoint {
			flags |= net.FlagPointToPoint
		}
		if i.Multicast {
			flags |= net.FlagMulticast
		}
		addrs := []net.Addr{}
		for _, a := range i.Addrs {
			ip, err := netip.ParseAddr(a.IP)
			if err != nil {
				continue
			}
			ip = ip.WithZone("")
			bits := 128
			if ip.Is4() {
				bits = 32
			}
			if a.PrefixLen < 0 || a.PrefixLen > bits {
				continue
			}
			addrs = append(addrs, &net.IPNet{IP: ip.AsSlice(), Mask: net.CIDRMask(a.PrefixLen, bits)})
		}
		out = append(out, netmon.Interface{
			Interface: &net.Interface{Index: i.Index, MTU: i.MTU, Name: i.Name, Flags: flags},
			AltAddrs:  addrs,
		})
	}
	return out, nil
}
