//go:build linux && !ios_extension

package sdk

import (
	"context"
	"encoding/json"
	"testing"

	"github.com/urnetwork/connect"
)

func TestOzeroProviderReady(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	var id connect.Id
	point := &ProviderGridPoint{Active: true, State: ProviderStateAdded}
	grid := &ConnectGrid{
		ctx: ctx, generation: 3, ozeroEpoch: 4, windowCurrentSize: 1,
		providerGridPoints: map[connect.Id]*ProviderGridPoint{id: point},
	}
	vc := &ConnectViewController{
		connected: true, connectionStatus: Connecting, generation: 3, ozeroEpoch: 4, grid: grid,
		selectedLocation: &ConnectLocation{ConnectLocationId: &ConnectLocationId{BestAvailable: true}},
	}
	expected := `{"best_available":true}`
	if !vc.OzeroProviderReady(expected) {
		t.Fatal("an added provider for the current destination was not observed")
	}
	vc.connectionStatus = Connected
	if !vc.OzeroProviderReady(expected) {
		t.Fatal("connected provider was not observed")
	}
	vc.connectionStatus = Connecting
	checks := []struct {
		name    string
		change  func()
		restore func()
	}{
		{"stale generation", func() { grid.generation-- }, func() { grid.generation++ }},
		{"stale destination callback", func() { vc.ozeroEpoch++ }, func() { vc.ozeroEpoch-- }},
		{"no provider", func() { point.Active = false }, func() { point.Active = true }},
		{"nil provider", func() { grid.providerGridPoints[id] = nil }, func() { grid.providerGridPoints[id] = point }},
		{"removed provider", func() { point.State = ProviderStateRemoved }, func() { point.State = ProviderStateAdded }},
		{"ended provider", func() { point.EndTime = new(Time) }, func() { point.EndTime = nil }},
		{"grid without context", func() { grid.ctx = nil }, func() { grid.ctx = ctx }},
		{"disconnected", func() { vc.connected = false }, func() { vc.connected = true }},
		{"failed", func() { vc.connectionStatus = ConnectFailed }, func() { vc.connectionStatus = Connecting }},
		{"closed", func() { vc.closed = true }, func() { vc.closed = false }},
	}
	for _, check := range checks {
		check.change()
		if vc.OzeroProviderReady(expected) {
			t.Fatalf("accepted %s", check.name)
		}
		check.restore()
	}
	if vc.OzeroProviderReady(`{"best_available":false}`) || vc.OzeroProviderReady(`invalid`) {
		t.Fatal("accepted a different or malformed destination")
	}
	var selected ConnectLocationId
	region := `{"location_id":"11111111-1111-4111-8111-111111111111"}`
	if err := json.Unmarshal([]byte(region), &selected); err != nil {
		t.Fatal(err)
	}
	vc.selectedLocation = &ConnectLocation{ConnectLocationId: &selected}
	if !vc.OzeroProviderReady(region) || vc.OzeroProviderReady(expected) {
		t.Fatal("the provider snapshot did not preserve the selected region")
	}
	cancel()
	if vc.OzeroProviderReady(region) {
		t.Fatal("accepted a retired grid")
	}
}
