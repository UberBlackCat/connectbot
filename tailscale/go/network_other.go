//go:build !android

package tsbridge

// NetworkChanged is a no-op off Android; see network_android.go.
func NetworkChanged(ifname string) {}
