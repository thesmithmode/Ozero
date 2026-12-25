package main

/*
#include <stdint.h>
#include <stdbool.h>
*/
import "C"

import "github.com/urnetwork/sdk"

//export urnet_ozero_set_control_pins
func urnet_ozero_set_control_pins(space C.uint64_t, raw *C.char) C.bool {
    defer cgoGuard("urnet_ozero_set_control_pins")
    resolved, ok := resolveHandle[*sdk.NetworkSpace](uint64(space), "urnet_ozero_set_control_pins")
    if !ok || raw == nil { return C.bool(false) }
    return C.bool(resolved.OzeroSetControlPins(C.GoString(raw)))
}
