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

//export urnet_ozero_new_pinned_network_space_manager
func urnet_ozero_new_pinned_network_space_manager(storage *C.char, raw *C.char) C.uint64_t {
    defer cgoGuard("urnet_ozero_new_pinned_network_space_manager")
    if storage == nil || raw == nil { return 0 }
    manager := sdk.NewOzeroPinnedNetworkSpaceManager(C.GoString(storage), C.GoString(raw))
    if manager == nil { return 0 }
    return C.uint64_t(newHandle(manager))
}
