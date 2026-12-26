//go:build linux

package main

/*
#include <stdint.h>
#include <stdbool.h>
*/
import "C"

import "github.com/urnetwork/sdk"

//export urnet_ozero_provider_ready
func urnet_ozero_provider_ready(controller C.uint64_t, expected *C.char) C.bool {
	defer cgoGuard("urnet_ozero_provider_ready")
	resolved, ok := resolveHandle[*sdk.ConnectViewController](uint64(controller), "urnet_ozero_provider_ready")
	if !ok || expected == nil {
		return C.bool(false)
	}
	return C.bool(resolved.OzeroProviderReady(C.GoString(expected)))
}
