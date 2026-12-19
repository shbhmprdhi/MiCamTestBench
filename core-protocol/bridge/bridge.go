// Package bridge exposes a small Android binding to the camera protocol.
package bridge

import "runtime"

func RuntimeInfo() string {
	return runtime.GOOS + "/" + runtime.GOARCH + " · " + runtime.Version()
}
