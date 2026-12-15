package main

import (
	"errors"
	"net"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strconv"
	"strings"
)

// A system unit can make credentials available as read-only, per-service files.
func credential(name string) (string, error) {
	dir := os.Getenv("CREDENTIALS_DIRECTORY")
	value := os.Getenv(name)
	if dir == "" {
		return value, nil
	}
	data, err := os.ReadFile(filepath.Join(dir, name))
	if errors.Is(err, os.ErrNotExist) {
		return value, nil
	}
	if err != nil || value != "" {
		return "", errors.New("cannot load an unambiguous credential for " + name)
	}
	return strings.TrimSuffix(string(data), "\n"), nil
}

// Accept one socket from the service manager. Never fall back to TCP if it is missing.
func listen(addr string) (net.Listener, error) {
	if addr != "systemd" {
		if err := checkListen(addr); err != nil {
			return nil, err
		}
		return net.Listen("tcp", addr)
	}
	if os.Getenv("LISTEN_PID") != strconv.Itoa(os.Getpid()) || os.Getenv("LISTEN_FDS") != "1" {
		return nil, errors.New("expected one socket for this process")
	}
	f := os.NewFile(3, "listener")
	if f == nil {
		return nil, errors.New("missing listener")
	}
	defer f.Close()
	return unixListener(f)
}

func unixListener(f *os.File) (net.Listener, error) {
	ln, err := net.FileListener(f)
	if err != nil {
		return nil, err
	}
	if ln.Addr().Network() != "unix" || !filepath.IsAbs(ln.Addr().String()) {
		ln.Close()
		return nil, errors.New("only a filesystem Unix stream socket can be inherited")
	}
	return ln, nil
}

// The proxy checks TLS SNI. Independently require its original Host here and ignore forwarded hosts.
func privateHost(host string, handler http.Handler) (http.Handler, error) {
	u, err := url.Parse("https://" + host)
	if err != nil || host == "" || u.Hostname() != host || u.Host != host || u.User != nil {
		return nil, errors.New("HB_HOST must be the exact HTTPS hostname without a port or path")
	}
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Host != host && r.Host != host+":443" {
			w.WriteHeader(http.StatusMisdirectedRequest)
			return
		}
		if r.URL.IsAbs() || len(r.Header.Values("Authorization")) > 1 || len(r.Header.Values("Origin")) > 1 {
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		handler.ServeHTTP(w, r)
	}), nil
}
