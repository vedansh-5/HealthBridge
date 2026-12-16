package main

import (
	"bufio"
	"bytes"
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"time"

	"github.com/modelcontextprotocol/go-sdk/mcp"
	"golang.org/x/oauth2"
)

// The caller gets a single capability. The database key never enters a client process.
func socketClient(path, token string) (*http.Client, error) {
	if !filepath.IsAbs(path) || len(token) < 32 {
		return nil, errors.New("missing private socket or credential")
	}
	dialer := &net.Dialer{Timeout: 5 * time.Second}
	transport := &http.Transport{
		DialContext: func(ctx context.Context, _, _ string) (net.Conn, error) {
			return dialer.DialContext(ctx, "unix", path)
		},
		ResponseHeaderTimeout: 30 * time.Second,
		IdleConnTimeout:       time.Minute,
	}
	return &http.Client{
		Transport:     &oauth2.Transport{Source: oauth2.StaticTokenSource(&oauth2.Token{AccessToken: token}), Base: transport},
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
	}, nil
}

const socketOrigin = "http://healthbridge.invalid"

// Expose only explicitly read-only tools over stdio. The local bearer and incoming
// client metadata never cross this boundary in either direction.
func serveStdio(ctx context.Context, httpClient *http.Client, transport mcp.Transport) error {
	impl := &mcp.Implementation{Name: "healthbridge", Version: serverVersion}
	backend, err := mcp.NewClient(impl, nil).Connect(ctx, &mcp.StreamableClientTransport{
		Endpoint: socketOrigin + "/mcp", HTTPClient: httpClient,
	}, nil)
	if err != nil {
		return errors.New("private MCP connection failed")
	}
	defer backend.Close()
	server := mcp.NewServer(impl, nil)
	count := 0
	for tool, err := range backend.Tools(ctx, nil) {
		if err != nil {
			return errors.New("private tool discovery failed")
		}
		a := tool.Annotations
		if a == nil || !a.ReadOnlyHint || a.DestructiveHint == nil || *a.DestructiveHint {
			continue
		}
		count++
		server.AddTool(tool, func(ctx context.Context, req *mcp.CallToolRequest) (*mcp.CallToolResult, error) {
			result, err := backend.CallTool(ctx, &mcp.CallToolParams{Name: tool.Name, Arguments: req.Params.Arguments})
			if err != nil {
				return nil, errors.New("private tool unavailable")
			}
			return result, nil
		})
	}
	if count == 0 {
		return errors.New("no read-only tools available")
	}
	return server.Run(ctx, transport)
}

// A restricted upload command can submit newline-delimited snapshots over an
// authenticated, encrypted stream. It never echoes a snapshot or a credential.
func receive(ctx context.Context, client *http.Client, in io.Reader, out io.Writer) error {
	scan := bufio.NewScanner(in)
	scan.Buffer(make([]byte, 4096), maxDayBytes+len("CHECK ")+1)
	for scan.Scan() {
		body, validate := bytes.CutPrefix(scan.Bytes(), []byte("CHECK "))
		method, path := http.MethodPut, "/v1/days"
		if validate {
			method, path = http.MethodPost, "/v1/validate"
		}
		req, err := http.NewRequestWithContext(ctx, method, socketOrigin+path, bytes.NewReader(body))
		if err != nil {
			return err
		}
		req.Header.Set("Content-Type", "application/json")
		response, err := client.Do(req)
		if err != nil {
			return errors.New("private upload unavailable")
		}
		response.Body.Close()
		if _, err = fmt.Fprintln(out, response.StatusCode); err != nil {
			return err
		}
		if response.StatusCode != http.StatusNoContent {
			return errors.New("upload rejected")
		}
	}
	if scan.Err() != nil {
		return errors.New("invalid upload stream")
	}
	return nil
}

func privateCommand(mode string) error {
	var name string
	switch mode {
	case "stdio":
		name = "HB_READ_TOKEN"
	case "receive":
		name = "HB_UPLOAD_TOKEN"
	default:
		return errors.New("expected stdio or receive")
	}
	token, err := credential(name)
	if err != nil {
		return err
	}
	path := os.Getenv("HB_SOCKET")
	if path == "" {
		path = "/run/healthbridge.sock"
	}
	client, err := socketClient(path, token)
	if err != nil {
		return err
	}
	if mode == "stdio" {
		return serveStdio(context.Background(), client, &mcp.StdioTransport{})
	}
	return receive(context.Background(), client, os.Stdin, os.Stdout)
}
