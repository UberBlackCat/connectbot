package tsbridge

import "tailscale.com/net/netmon"

// NetworkChanged tells the backend which interface carries the default
// route now, so it rebinds after Wi-Fi/cellular switches.
func NetworkChanged(ifname string) {
	netmon.UpdateLastKnownDefaultRouteInterface(ifname)
}
