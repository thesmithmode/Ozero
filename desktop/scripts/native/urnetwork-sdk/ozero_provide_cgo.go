package main

/*
#include <stdint.h>
#include <stdbool.h>
*/
import "C"

import "github.com/urnetwork/sdk"

//export urnet_ozero_set_providing
func urnet_ozero_set_providing(device C.uint64_t, enabled C.bool) C.bool {
	defer cgoGuard("urnet_ozero_set_providing")
	resolved, ok := resolveHandle[*sdk.DeviceLocal](uint64(device), "urnet_ozero_set_providing")
	if !ok || resolved == nil { return C.bool(false) }
	return C.bool(resolved.OzeroSetProviding(bool(enabled)))
}
