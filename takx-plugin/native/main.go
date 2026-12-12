// Package main builds TAK Onboard's tailnet (tsnet) as a C shared library
// for desktop TAKX (Linux .so, Windows .dll, macOS .dylib), loaded into the
// TAKX process through JNA.
//
// The tunnel itself is NOT here: it is the same bridge.go the Android plugin
// uses (module com.atakmap.android.takonboard/tsnet, wired in via a replace
// directive in go.mod), so both clients always run the same code. This file
// only translates it to plain C types:
//   - strings are NUL-terminated char*; returned strings are allocated with
//     malloc and must be released with tn_free;
//   - Go errors become a char* message, NULL meaning success;
//   - the Callback interface becomes three C function pointers.
package main

/*
#include <stdlib.h>

// Callbacks into Java (JNA). Each gets one NUL-terminated UTF-8 string that
// is only valid during the call.
typedef void (*tn_cb)(const char *);

static void tn_call(tn_cb f, const char *s) {
	if (f != NULL)
		f(s);
}
*/
import "C"

import (
	"errors"
	"sync"
	"unsafe"

	// OS key store in pure Go: Secret Service over D-Bus (Linux), Windows
	// Credential Manager, macOS Keychain. No libsecret/glib/gcrypt in
	// TAKX's process: libsecret called through JNA crashed TAKX.
	"github.com/zalando/go-keyring"

	tailnet "com.atakmap.android.takonboard/tsnet"
)

// cCallback adapts the bridge's Callback interface to the C function
// pointers registered by tn_start.
type cCallback struct {
	login, state, log C.tn_cb
}

func (c *cCallback) emit(f C.tn_cb, s string) {
	cs := C.CString(s)
	defer C.free(unsafe.Pointer(cs))
	C.tn_call(f, cs)
}

func (c *cCallback) OnLoginURL(url string) { c.emit(c.login, url) }
func (c *cCallback) OnState(state string)  { c.emit(c.state, state) }
func (c *cCallback) OnLog(line string)     { c.emit(c.log, line) }

// cbMu/current keep the active callback reachable from Go (the C side only
// holds function pointers, never Go pointers).
var (
	cbMu    sync.Mutex
	current *cCallback
)

// errStr turns an error into a malloc'ed C string (NULL for nil).
func errStr(err error) *C.char {
	if err == nil {
		return nil
	}
	return C.CString(err.Error())
}

//export tn_start
func tn_start(controlURL, stateDir, hostname *C.char, onLogin, onState, onLog C.tn_cb) *C.char {
	cb := &cCallback{login: onLogin, state: onState, log: onLog}
	cbMu.Lock()
	current = cb
	cbMu.Unlock()
	return errStr(tailnet.Start(C.GoString(controlURL), C.GoString(stateDir),
		C.GoString(hostname), cb))
}

//export tn_forward
func tn_forward(localPort C.int, remoteAddr *C.char) *C.char {
	return errStr(tailnet.Forward(int(localPort), C.GoString(remoteAddr)))
}

//export tn_forward_udp
func tn_forward_udp(localPort C.int, remoteAddr *C.char) *C.char {
	return errStr(tailnet.ForwardUDP(int(localPort), C.GoString(remoteAddr)))
}

//export tn_unforward
func tn_unforward(localPort C.int) {
	tailnet.Unforward(int(localPort))
}

//export tn_probe
func tn_probe(remoteAddr *C.char, timeoutMs C.int) *C.char {
	return errStr(tailnet.Probe(C.GoString(remoteAddr), int(timeoutMs)))
}

//export tn_stop
func tn_stop() {
	tailnet.Stop()
}

//export tn_free
func tn_free(p *C.char) {
	C.free(unsafe.Pointer(p))
}

// main is required by -buildmode=c-shared and never runs.
// tn_secret_set stores a secret under service/account in the OS key store.
//
//export tn_secret_set
func tn_secret_set(service, account, secret *C.char) *C.char {
	return errStr(keyring.Set(C.GoString(service), C.GoString(account),
		C.GoString(secret)))
}

// tn_secret_get returns "ok:<secret>", "none:" when there is no such
// entry, or "err:<message>" (key store unavailable). Free with tn_free.
//
//export tn_secret_get
func tn_secret_get(service, account *C.char) *C.char {
	v, err := keyring.Get(C.GoString(service), C.GoString(account))
	switch {
	case err == nil:
		return C.CString("ok:" + v)
	case errors.Is(err, keyring.ErrNotFound):
		return C.CString("none:")
	default:
		return C.CString("err:" + err.Error())
	}
}

// tn_secret_clear removes every secret of the service (any account).
//
//export tn_secret_clear
func tn_secret_clear(service *C.char) *C.char {
	err := keyring.DeleteAll(C.GoString(service))
	if errors.Is(err, keyring.ErrNotFound) {
		err = nil
	}
	return errStr(err)
}

func main() {}
