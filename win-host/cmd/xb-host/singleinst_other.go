//go:build !windows

package main

func acquireSingleInstance(_ int) (func(), bool) {
	return func() {}, true
}
