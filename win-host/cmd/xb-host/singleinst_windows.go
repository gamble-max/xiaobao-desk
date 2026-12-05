//go:build windows

package main

import (
	"fmt"
	"syscall"
	"unsafe"
)

var (
	modKernel32      = syscall.NewLazyDLL("kernel32.dll")
	procCreateMutexW = modKernel32.NewProc("CreateMutexW")
)

const errAlreadyExists = syscall.Errno(183)

func acquireSingleInstance(port int) (func(), bool) {
	if port <= 0 {
		port = 21118
	}
	name, err := syscall.UTF16PtrFromString(fmt.Sprintf("Local\\XiaobaoDesk_Host_%d", port))
	if err != nil {
		return func() {}, true
	}
	h, _, callErr := procCreateMutexW.Call(0, 0, uintptr(unsafe.Pointer(name)))
	if h == 0 {
		return func() {}, true
	}
	if callErr == errAlreadyExists {
		_ = syscall.CloseHandle(syscall.Handle(h))
		return nil, false
	}
	return func() {
		_ = syscall.CloseHandle(syscall.Handle(h))
	}, true
}
