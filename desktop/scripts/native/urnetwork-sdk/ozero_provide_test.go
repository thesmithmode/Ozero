package sdk

import (
	"errors"
	"reflect"
	"testing"
)

type ozeroFakeProvide struct {
	paused bool
	control ProvideControlMode
	mode ProvideMode
	closed bool
	ignorePause bool
	ignoreResume bool
	failAlways bool
	ignoreAlways bool
	panicAlways bool
	calls []string
}

func (d *ozeroFakeProvide) ozeroSetControl(m ProvideControlMode) error {
	d.calls = append(d.calls, "control:"+string(m))
	if m == ProvideControlModeAlways && d.panicAlways { panic("failed") }
	if m == ProvideControlModeAlways && d.failAlways { return errors.New("failed") }
	if m == ProvideControlModeAlways && d.ignoreAlways { return nil }
	d.control = m
	if m == ProvideControlModeNever { d.mode = ProvideModeNone }
	if m == ProvideControlModeAlways { d.mode = ProvideModePublic }
	return nil
}
func (d *ozeroFakeProvide) SetProvidePaused(p bool) {
	if p { d.calls = append(d.calls, "pause") } else { d.calls = append(d.calls, "resume") }
	if !d.ignorePause && (p || !d.ignoreResume) { d.paused = p }
}
func (d *ozeroFakeProvide) GetProvidePaused() bool { return d.paused }
func (d *ozeroFakeProvide) GetProvideControlMode() ProvideControlMode { return d.control }
func (d *ozeroFakeProvide) GetProvideMode() ProvideMode { return d.mode }
func (d *ozeroFakeProvide) ozeroProvideClosed() bool { return d.closed }

func TestOzeroProvide(t *testing.T) {
	t.Run("enable and disable", ozeroTestProvideTransitions)
	t.Run("failed enable", ozeroTestProvideRollback)
}

func ozeroTestProvideTransitions(t *testing.T) {
	d := &ozeroFakeProvide{control: ProvideControlModeManual, mode: ProvideModeNone}
	if !ozeroSetProviding(d, true) { t.Fatal("enable failed") }
	want := []string{"pause", "control:never", "control:always", "resume"}
	if !reflect.DeepEqual(d.calls, want) { t.Fatalf("calls %v", d.calls) }
	if d.paused || d.control != ProvideControlModeAlways || d.mode != ProvideModePublic { t.Fatal("not enabled") }
	d.calls = nil
	if !ozeroSetProviding(d, false) { t.Fatal("disable failed") }
	if !reflect.DeepEqual(d.calls, []string{"pause", "control:never"}) { t.Fatalf("calls %v", d.calls) }
	if !d.paused || d.control != ProvideControlModeNever || d.mode != ProvideModeNone { t.Fatal("not disabled") }
}

func ozeroTestProvideRollback(t *testing.T) {
	for _, broken := range []*ozeroFakeProvide{{ignorePause: true}, {ignoreResume: true}, {failAlways: true}, {ignoreAlways: true}, {panicAlways: true}} {
		if ozeroSetProviding(broken, true) { t.Fatal("accepted failed enable") }
		if broken.control != ProvideControlModeNever || broken.mode != ProvideModeNone { t.Fatal("failure did not disable") }
	}
	if ozeroSetProviding(&ozeroFakeProvide{closed: true}, true) { t.Fatal("accepted closed device") }
}
