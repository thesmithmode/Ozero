package main

/*
#include <stdint.h>
*/
import "C"

import (
    "context"
    "encoding/json"
    "errors"
    "time"

    "github.com/urnetwork/sdk"
)

//export urnet_ozero_registration_endpoint
func urnet_ozero_registration_endpoint(handle C.uint64_t, outError **C.char) *C.char {
    defer cgoGuard("urnet_ozero_registration_endpoint")
    api, ok := resolveHandle[*sdk.Api](uint64(handle), "urnet_ozero_registration_endpoint")
    if !ok || api == nil { return nil }
    endpoint, err := api.NetworkClientRegistrationEndpoint()
    if err != nil { setErrorOut(outError, errors.New("registration endpoint unavailable")); return nil }
    return cString(endpoint)
}

//export urnet_ozero_register_client
func urnet_ozero_register_client(handle C.uint64_t, raw *C.char, timeoutMillis C.int64_t, outError **C.char) *C.char {
    defer cgoGuard("urnet_ozero_register_client")
    api, ok := resolveHandle[*sdk.Api](uint64(handle), "urnet_ozero_register_client")
    if !ok || api == nil || raw == nil || timeoutMillis <= 0 || timeoutMillis > 300000 { return nil }
    var args sdk.RegisterNetworkClientArgs
    if err := json.Unmarshal([]byte(C.GoString(raw)), &args); err != nil {
        setErrorOut(outError, errors.New("invalid registration request")); return nil
    }
    ctx, cancel := context.WithTimeout(context.Background(), time.Duration(timeoutMillis)*time.Millisecond)
    defer cancel()
    result, err := api.RegisterNetworkClientSyncWithContext(ctx, &args)
    if err != nil {
        var unavailable *sdk.NetworkClientRegistrationUnavailableError
        var unsupported *sdk.NetworkClientRegistrationUnsupportedError
        if errors.As(err, &unavailable) || errors.As(err, &unsupported) {
            setErrorOut(outError, errors.New("transient"))
        } else {
            setErrorOut(outError, errors.New("terminal"))
        }
        return nil
    }
    if result == nil || result.Error != nil {
        setErrorOut(outError, errors.New("terminal")); return nil
    }
    return cJson(result, "urnet_ozero_register_client")
}
