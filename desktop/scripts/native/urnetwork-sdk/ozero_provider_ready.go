//go:build linux && !ios_extension

package sdk

import (
	"encoding/json"
)

// OzeroProviderReady observes one controller generation, destination callback
// and its current provider grid under the SDK's existing lock order. It is a
// transport readiness signal, not proof of DNS or Internet connectivity.
func (self *ConnectViewController) OzeroProviderReady(expectedJSON string) bool {
	var expected ConnectLocationId
	if json.Unmarshal([]byte(expectedJSON), &expected) != nil {
		return false
	}
	self.stateLock.Lock()
	defer self.stateLock.Unlock()
	grid := self.grid
	if self.closed || !self.connected || self.selectedLocation == nil || grid == nil ||
		self.selectedLocation.ConnectLocationId == nil ||
		self.selectedLocation.ConnectLocationId.Cmp(&expected) != 0 ||
		grid.generation != self.generation || grid.ozeroEpoch != self.ozeroEpoch ||
		(self.connectionStatus != Connecting && self.connectionStatus != Connected) {
		return false
	}
	return grid.ozeroHasActiveProvider()
}

func (grid *ConnectGrid) ozeroHasActiveProvider() bool {
	grid.stateLock.Lock()
	defer grid.stateLock.Unlock()
	if grid.ctx == nil || grid.ctx.Err() != nil {
		return false
	}
	// The SDK's reconcile path can clear a point's Active flag without
	// immediately recomputing windowCurrentSize. Inspect the live points.
	for _, point := range grid.providerGridPoints {
		if point != nil && point.Active && point.State == ProviderStateAdded && point.EndTime == nil {
			return true
		}
	}
	return false
}
