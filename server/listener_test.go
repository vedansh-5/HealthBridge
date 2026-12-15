package main

import (
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"
)

func TestPrivateHost(t *testing.T) {
	next := http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(204) })
	for _, host := range []string{"", "example.org/", "example.org:443", "user@example.org", "https://example.org"} {
		if _, err := privateHost(host, next); err == nil {
			t.Fatal("invalid host accepted")
		}
	}
	h, err := privateHost("bridge.example.org", next)
	if err != nil {
		t.Fatal(err)
	}
	for _, test := range []struct {
		host     string
		expected int
	}{
		{"bridge.example.org", 204}, {"bridge.example.org:443", 204},
		{"bridge.example.org:8123", 421}, {"unrelated.example.org", 421}, {"localhost", 421},
	} {
		r := httptest.NewRequest("POST", "/mcp", nil)
		r.Host = test.host
		r.Header.Set("X-Forwarded-Host", "bridge.example.org")
		rec := httptest.NewRecorder()
		h.ServeHTTP(rec, r)
		if rec.Code != test.expected {
			t.Fatalf("unexpected result for %q: %d", test.host, rec.Code)
		}
	}
	r := httptest.NewRequest("POST", "/mcp", nil)
	r.Host = "bridge.example.org"
	r.Header["Authorization"] = []string{"first", "second"}
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, r)
	if rec.Code != 400 {
		t.Fatal("accepted duplicate credentials")
	}
}

func TestServiceListener(t *testing.T) {
	t.Setenv("LISTEN_PID", "0")
	if l, err := listen("systemd"); err == nil {
		l.Close()
		t.Fatal("unexpected listener without service activation")
	}
	for _, address := range []string{"0.0.0.0:1", ":80", "localhost:443", "[::]:1234"} {
		if checkListen(address) == nil {
			t.Fatal("accepted non-loopback address")
		}
	}
	dir, err := os.MkdirTemp("/tmp", "hb-")
	if err != nil {
		t.Fatal(err)
	}
	defer os.Remove(dir)
	unix, err := net.ListenUnix("unix", &net.UnixAddr{Name: filepath.Join(dir, "s"), Net: "unix"})
	if err != nil {
		t.Fatal(err)
	}
	defer unix.Close()
	fd, err := unix.File()
	if err != nil {
		t.Fatal(err)
	}
	defer fd.Close()
	ln, err := unixListener(fd)
	if err != nil {
		t.Fatal(err)
	}
	ln.Close()
	tcp, err := net.ListenTCP("tcp", &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer tcp.Close()
	fd, err = tcp.File()
	if err != nil {
		t.Fatal(err)
	}
	defer fd.Close()
	if ln, err = unixListener(fd); err == nil {
		ln.Close()
		t.Fatal("inherited a network listener")
	}
}

func TestCredentialSources(t *testing.T) {
	dir := t.TempDir()
	t.Setenv("CREDENTIALS_DIRECTORY", dir)
	t.Setenv("HB_SAMPLE", "")
	if err := os.WriteFile(filepath.Join(dir, "HB_SAMPLE"), []byte("sample\n"), 0600); err != nil {
		t.Fatal(err)
	}
	got, err := credential("HB_SAMPLE")
	if err != nil || got != "sample" {
		t.Fatal("credential file unavailable")
	}
	t.Setenv("HB_SAMPLE", "alternate")
	if _, err = credential("HB_SAMPLE"); err == nil {
		t.Fatal("ambiguous credentials accepted")
	}
}
