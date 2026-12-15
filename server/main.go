package main

import (
	"context"
	"encoding/base64"
	"errors"
	"log"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"syscall"
	"time"
	_ "time/tzdata"
)

func run() error {
	if len(os.Args) == 2 {
		return privateCommand(os.Args[1])
	}
	if len(os.Args) > 2 {
		return errors.New("expected no arguments, stdio or receive")
	}
	addr := os.Getenv("HB_LISTEN")
	if addr == "" {
		addr = "127.0.0.1:8787"
	}
	dir := os.Getenv("HB_DATA_DIR")
	if dir == "" {
		dir = "data"
	}
	encoded, err := credential("HB_DATA_KEY")
	if err != nil {
		return err
	}
	upload, err := credential("HB_UPLOAD_TOKEN")
	if err != nil {
		return err
	}
	read, err := credential("HB_READ_TOKEN")
	if err != nil {
		return err
	}
	key, err := base64.StdEncoding.DecodeString(encoded)
	if err != nil || len(key) != 32 {
		return errors.New("HB_DATA_KEY must be 32 bytes in standard base64")
	}
	oauth, err := readOAuth()
	if err != nil {
		return err
	}
	store, err := openStore(filepath.Join(dir, "healthbridge.sqlite"), key)
	if err != nil {
		return err
	}
	defer store.db.Close()
	handler, err := newHandler(store, upload, read, oauth)
	if err != nil {
		return err
	}
	if host := os.Getenv("HB_HOST"); host != "" || addr == "systemd" {
		if oauth != nil && oauth.Resource != "https://"+host+"/mcp" {
			return errors.New("HB_RESOURCE must match HB_HOST")
		}
		handler, err = privateHost(host, handler)
		if err != nil {
			return err
		}
	}
	ln, err := listen(addr)
	if err != nil {
		return err
	}
	defer ln.Close()
	server := &http.Server{Addr: addr, Handler: handler, ReadHeaderTimeout: 5 * time.Second, ReadTimeout: 20 * time.Second, WriteTimeout: 30 * time.Second, IdleTimeout: 60 * time.Second, MaxHeaderBytes: 16 << 10}
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	done := make(chan error, 1)
	go func() { done <- server.Serve(ln) }()
	log.Printf("HealthBridge listening on %s", addr)
	select {
	case err := <-done:
		return err
	case <-ctx.Done():
		shutdown, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		return server.Shutdown(shutdown)
	}
}

func main() {
	if err := run(); err != nil {
		log.Fatal(err)
	}
}
