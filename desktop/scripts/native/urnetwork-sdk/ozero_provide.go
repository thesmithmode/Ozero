package sdk

import "sync"

// The host must serialize this operation with device shutdown and all other
// provider controls. The lock also serializes Ozero's own concurrent calls.
var ozeroProvideLock sync.Mutex

type ozeroProvideDevice interface {
	ozeroSetControl(ProvideControlMode) error
	SetProvidePaused(bool)
	GetProvidePaused() bool
	GetProvideControlMode() ProvideControlMode
	GetProvideMode() ProvideMode
	ozeroProvideClosed() bool
}

type ozeroLocalProvideDevice struct{ *DeviceLocal }

func (d ozeroLocalProvideDevice) ozeroSetControl(mode ProvideControlMode) error {
	notify, err := d.applyProvideControlModeWithLock(mode)
	if notify != nil { notify() }
	return err
}

func (d ozeroLocalProvideDevice) ozeroProvideClosed() bool {
	d.stateLock.Lock()
	defer d.stateLock.Unlock()
	return d.closed
}

// OzeroSetProviding changes only the live device. It never writes an enabled
// preference to the SDK catalog. False requires the owner to close the device.
func (d *DeviceLocal) OzeroSetProviding(enabled bool) bool {
	if d == nil { return false }
	ozeroProvideLock.Lock()
	defer ozeroProvideLock.Unlock()
	return ozeroSetProviding(ozeroLocalProvideDevice{d}, enabled)
}

func ozeroSetProviding(d ozeroProvideDevice, enabled bool) (ok bool) {
	// Never let an SDK panic bypass the attempt to disable providing.
	defer func() {
		if recover() != nil { ok = false }
		if !ok {
			func() {
				defer func() { _ = recover() }()
				d.SetProvidePaused(true)
			}()
			func() {
				defer func() { _ = recover() }()
				_ = d.ozeroSetControl(ProvideControlModeNever)
			}()
		}
	}()
	if d.ozeroProvideClosed() { return false }
	d.SetProvidePaused(true)
	if !d.GetProvidePaused() { return false }
	if err := d.ozeroSetControl(ProvideControlModeNever); err != nil { return false }
	if d.GetProvideControlMode() != ProvideControlModeNever || d.GetProvideMode() != ProvideModeNone { return false }
	if enabled {
		if err := d.ozeroSetControl(ProvideControlModeAlways); err != nil { return false }
		if d.GetProvideControlMode() != ProvideControlModeAlways || d.GetProvideMode() != ProvideModePublic { return false }
		d.SetProvidePaused(false)
		if d.GetProvidePaused() { return false }
	}
	return !d.ozeroProvideClosed()
}
