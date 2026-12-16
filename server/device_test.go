package main

import (
	"context"
	"crypto/rand"
	"encoding/json"
	"fmt"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/modelcontextprotocol/go-sdk/mcp"
	"golang.org/x/oauth2"
)

// Run only against an installed debug test package on one USB device.
func TestAndroidRoundTrip(t *testing.T) {
	adb := os.Getenv("HB_TEST_ADB")
	if adb == "" {
		t.Skip("set HB_TEST_ADB to the adb executable for the USB integration check")
	}
	ctx, cancel := context.WithTimeout(t.Context(), 60*time.Second)
	defer cancel()
	bridge := func(direction string, port int) (int, func(), error) {
		out, err := exec.CommandContext(ctx, adb, "-d", direction, "tcp:0", fmt.Sprintf("tcp:%d", port)).Output()
		if err != nil {
			return 0, nil, err
		}
		mapped, err := strconv.Atoi(strings.TrimSpace(string(out)))
		if err != nil || mapped < 1024 || mapped > 65535 {
			return 0, nil, fmt.Errorf("unexpected %s port", direction)
		}
		cleanup := func() {
			if err := exec.Command(adb, "-d", direction, "--remove", fmt.Sprintf("tcp:%d", mapped)).Run(); err != nil {
				t.Errorf("remove %s mapping: %v", direction, err)
			}
		}
		return mapped, cleanup, nil
	}
	store, _, _ := newTestStore(t)
	upload, read := rand.Text()+rand.Text(), rand.Text()+rand.Text()
	handler, err := newHandler(store, upload, read, nil)
	if err != nil {
		t.Fatal(err)
	}
	mux := http.NewServeMux()
	mux.Handle("/", handler)
	mux.HandleFunc("PUT /test/phone", func(w http.ResponseWriter, r *http.Request) {
		var phone struct {
			Port  int
			Token string
		}
		if !same(r.Header.Get("Authorization"), "Bearer "+upload) ||
			json.NewDecoder(http.MaxBytesReader(w, r.Body, 1024)).Decode(&phone) != nil ||
			phone.Port < 1024 || phone.Port > 65535 || len(phone.Token) != 43 {
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		forwarded, cleanup, err := bridge("forward", phone.Port)
		if err != nil {
			t.Errorf("device forward: %v", err)
			w.WriteHeader(http.StatusBadGateway)
			return
		}
		defer cleanup()
		// Preserve the phone's exact Host header while dialing the temporary USB port.
		dialer := &net.Dialer{Timeout: 5 * time.Second}
		transport := &http.Transport{DialContext: func(ctx context.Context, _, _ string) (net.Conn, error) {
			return dialer.DialContext(ctx, "tcp", fmt.Sprintf("127.0.0.1:%d", forwarded))
		}}
		defer transport.CloseIdleConnections()
		usb := context.WithValue(ctx, oauth2.HTTPClient, &http.Client{Transport: transport})
		if err := verifySyntheticSleep(usb, fmt.Sprintf("http://127.0.0.1:%d", phone.Port), phone.Token, true); err != nil {
			t.Errorf("on-device MCP: %v", err)
			w.WriteHeader(http.StatusBadGateway)
			return
		}
		w.WriteHeader(http.StatusNoContent)
	})
	srv := httptest.NewServer(mux)
	defer srv.Close()
	port, cleanup, err := bridge("reverse", srv.Listener.Addr().(*net.TCPAddr).Port)
	if err != nil {
		t.Fatal(err)
	}
	defer cleanup()
	out, err := exec.CommandContext(ctx, adb, "-d", "shell", "am", "instrument", "-w",
		"-e", "class", "dev.vedansh.healthbridge.LinkTest",
		"-e", "fixturePort", strconv.Itoa(port), "-e", "fixtureCredential", upload,
		"dev.vedansh.healthbridge.test/androidx.test.runner.AndroidJUnitRunner").Output()
	if err != nil || !strings.Contains(string(out), "OK (1 test)") {
		t.Fatalf("USB fixture failed. Check the debug and test packages. Exit error %v", err)
	}
	if err := verifySyntheticSleep(ctx, srv.URL, read, false); err != nil {
		t.Fatal(err)
	}
	inventory, err := store.inventory(ctx)
	if err != nil || len(inventory.Sources) != 1 || len(inventory.Sources[0].Checked) != len(metricKinds) {
		t.Fatal("phone and server metric catalogs differ")
	}
}

func verifySyntheticSleep(ctx context.Context, origin, token string, phone bool) error {
	client := mcp.NewClient(&mcp.Implementation{Name: "usb-test", Version: "1"}, nil)
	httpClient := oauth2.NewClient(ctx, oauth2.StaticTokenSource(&oauth2.Token{AccessToken: token}))
	session, err := client.Connect(ctx, &mcp.StreamableClientTransport{Endpoint: origin + "/mcp", HTTPClient: httpClient}, nil)
	if err != nil {
		return err
	}
	defer session.Close()
	tools, err := session.ListTools(ctx, nil)
	want := 12
	if phone {
		want = 3
	}
	if err != nil || len(tools.Tools) != want {
		return fmt.Errorf("tool discovery failed: %v", err)
	}
	var args any = map[string]string{"metric": "sleep"}
	if !phone {
		args = Range{"example.fixture", "Asia/Kolkata", "sleep", "2025-01-31", "2025-01-31"}
	}
	response, err := session.CallTool(ctx, &mcp.CallToolParams{Name: "read_daily_metric", Arguments: args})
	if err != nil || response.IsError {
		return fmt.Errorf("sleep query failed: %v", err)
	}
	var output Days
	raw, err := json.Marshal(response.StructuredContent)
	if err != nil || json.Unmarshal(raw, &output) != nil || len(output.Days) != 1 ||
		output.Days[0].Value == nil || len(output.Days[0].Value.Sessions) != 1 ||
		output.Days[0].Value.Sessions[0].StagesMS["deep"] != 3600000 {
		return fmt.Errorf("sleep stage did not survive the round trip")
	}
	return nil
}
