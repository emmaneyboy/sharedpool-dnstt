//go:build tools

// Package tools pins build tools used by CI so `go mod tidy` keeps them in the
// module graph. The file is never compiled into the application.
package tools

import (
	_ "golang.org/x/mobile/bind"
)
