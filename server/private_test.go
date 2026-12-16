package main

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/json"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/modelcontextprotocol/go-sdk/mcp"
)

func TestPrivateTransport(t *testing.T) {
	store, _, _ := newTestStore(t)
	upload, read := rand.Text()+rand.Text(), rand.Text()+rand.Text()
	handler, err := newHandler(store, upload, read, nil)
	if err != nil {
		t.Fatal(err)
	}
	handler, err = privateHost("healthbridge.invalid", handler)
	if err != nil {
		t.Fatal(err)
	}
	dir, err := os.MkdirTemp("/tmp", "hb-")
	if err != nil {
		t.Fatal(err)
	}
	defer os.Remove(dir)
	sock := filepath.Join(dir, "s")
	ln, err := net.Listen("unix", sock)
	if err != nil {
		t.Fatal(err)
	}
	service := &http.Server{Handler: handler}
	defer service.Close()
	go service.Serve(ln)

	reader, err := socketClient(sock, read)
	if err != nil {
		t.Fatal(err)
	}
	writer, err := socketClient(sock, upload)
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(t.Context(), 8*time.Second)
	defer cancel()
	sample, err := json.Marshal(fixture())
	if err != nil {
		t.Fatal(err)
	}
	for _, tt := range []struct {
		client     *http.Client
		text, want string
	}{
		{writer, "CHECK " + string(sample) + "\nCHECK " + string(sample) + "\n", "204\n204\n"},
		{reader, "CHECK " + string(sample) + "\n", "401\n"},
		{writer, "CHECK {\"not_a_snapshot\":true}\n", "400\n"},
		{writer, string(sample) + "\n" + string(sample) + "\n", "204\n204\n"},
		{reader, string(sample), "401\n"},
		{writer, "{\"not_a_snapshot\":true}", "400\n"},
	} {
		var out bytes.Buffer
		err := receive(ctx, tt.client, strings.NewReader(tt.text), &out)
		if (err == nil) != strings.HasPrefix(tt.want, "204") || out.String() != tt.want {
			t.Fatalf("incorrect status %q", out.String())
		}
		if strings.HasPrefix(tt.text, "CHECK ") {
			var rows int
			if err := store.db.QueryRowContext(ctx, "SELECT COUNT(*) FROM days").Scan(&rows); err != nil || rows != 0 {
				t.Fatal("pairing check touched the store")
			}
		}
	}
	first, _ := mcp.NewInMemoryTransports()
	if err := serveStdio(ctx, writer, first); err == nil {
		t.Fatal("upload capability allowed tool discovery")
	}
	front, back := mcp.NewInMemoryTransports()
	done := make(chan error, 1)
	go func() { done <- serveStdio(ctx, reader, back) }()
	client := mcp.NewClient(&mcp.Implementation{Name: "private-test", Version: "1"}, nil)
	session, err := client.Connect(ctx, front, nil)
	if err != nil {
		t.Fatal(err)
	}
	result, err := session.ListTools(ctx, nil)
	if err != nil || len(result.Tools) == 0 {
		t.Fatal("missing forwarded tools")
	}
	for _, tool := range result.Tools {
		if tool.Annotations == nil || !tool.Annotations.ReadOnlyHint {
			t.Fatal("unsafe tool forwarded")
		}
	}
	output, err := session.CallTool(ctx, &mcp.CallToolParams{Name: "read_daily_metric", Arguments: Range{"example.fixture", "Asia/Kolkata", "steps", "2025-01-02", "2025-01-02"}})
	if err != nil || output.IsError {
		t.Fatalf("private call failed %v", err)
	}
	data, err := json.Marshal(output)
	if err != nil || bytes.Contains(data, []byte(read)) || bytes.Contains(data, []byte(upload)) || !bytes.Contains(data, []byte("\"total\":24")) {
		t.Fatal("unexpected private result")
	}
	if err := session.Close(); err != nil {
		t.Fatal(err)
	}
	select {
	case err := <-done:
		if err != nil {
			t.Fatal(err)
		}
	case <-ctx.Done():
		t.Fatal("client did not close")
	}
}
