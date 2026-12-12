package ru.ozero.enginegfvpn;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;

class GfVpnProcessOperationNameTest {
    @Test void namesEverySupportedWorkerOperationForWatchdogDiagnostics() {
        assertEquals("start", GfVpnProcessService.operationName(GfVpnProcessService.START));
        assertEquals("attach-tun", GfVpnProcessService.operationName(GfVpnProcessService.ATTACH_TUN));
        assertEquals("stop", GfVpnProcessService.operationName(GfVpnProcessService.STOP));
        assertEquals("probe", GfVpnProcessService.operationName(GfVpnProcessService.PROBE));
        assertEquals("probe-tun", GfVpnProcessService.operationName(GfVpnProcessService.PROBE_TUN));
        assertEquals("network-changed", GfVpnProcessService.operationName(GfVpnProcessService.NETWORK_CHANGED));
        assertEquals("unknown", GfVpnProcessService.operationName(GfVpnProcessService.ABORT));
    }
}
