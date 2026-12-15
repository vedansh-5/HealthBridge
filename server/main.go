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
	addr := os.Getenv("HB_LISTEN")
	if addr == "" {
		addr = "127.0.0.1:8787"
	}
	if err := checkListen(addr); err != nil {
		return err
	}
	dir := os.Getenv("HB_DATA_DIR")
	if dir == "" {
		dir = "data"
	}
	key, err := base64.StdEncoding.DecodeString(os.Getenv("HB_DATA_KEY"))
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
	handler, err := newHandler(store, os.Getenv("HB_UPLOAD_TOKEN"), os.Getenv("HB_READ_TOKEN"), oauth)
	if err != nil {
		return err
	}
	server := &http.Server{Addr: addr, Handler: handler, ReadHeaderTimeout: 5 * time.Second, ReadTimeout: 20 * time.Second, WriteTimeout: 30 * time.Second, IdleTimeout: 60 * time.Second, MaxHeaderBytes: 16 << 10}
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	done := make(chan error, 1)
	go func() { done <- server.ListenAndServe() }()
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
