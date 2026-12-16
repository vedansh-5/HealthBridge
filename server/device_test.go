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
	"sync/atomic"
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
	var advanced atomic.Bool
	mux.Handle("/", handler)
	mux.HandleFunc("PUT /test/phone", func(w http.ResponseWriter, r *http.Request) {
		var phone struct {
			Port     int
			Token    string
			Advanced bool
		}
		if !same(r.Header.Get("Authorization"), "Bearer "+upload) ||
			json.NewDecoder(http.MaxBytesReader(w, r.Body, 1024)).Decode(&phone) != nil ||
			phone.Port < 1024 || phone.Port > 65535 || len(phone.Token) != 43 {
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		advanced.Store(phone.Advanced)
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
		if err := verifySyntheticSleep(usb, fmt.Sprintf("http://127.0.0.1:%d", phone.Port), phone.Token, true, false); err != nil {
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
	testPackage := "dev.vedansh.healthbridge.test"
	if os.Getenv("HB_TEST_ISOLATED") == "1" {
		testPackage = "dev.vedansh.healthbridge.fixture.test"
	}
	out, err := exec.CommandContext(ctx, adb, "-d", "shell", "am", "instrument", "-w",
		"-e", "class", "dev.vedansh.healthbridge.LinkTest",
		"-e", "fixturePort", strconv.Itoa(port), "-e", "fixtureCredential", upload,
		testPackage+"/androidx.test.runner.AndroidJUnitRunner").Output()
	if err != nil || !strings.Contains(string(out), "OK (1 test)") {
		t.Fatalf("USB fixture failed. Check the debug and test packages. Exit error %v", err)
	}
	if err := verifySyntheticSleep(ctx, srv.URL, read, false, advanced.Load()); err != nil {
		t.Fatal(err)
	}
	inventory, err := store.inventory(ctx)
	if err != nil || len(inventory.Sources) != 2 {
		t.Fatal("expected two distinct sources")
	}
	catalog := map[string]int{}
	for _, origin := range inventory.Sources {
		catalog[origin.Source] = len(origin.Checked)
	}
	if catalog[zeppSource] != len(metricKinds) || catalog[hevySource] != 1 {
		t.Fatal("phone and server metric catalogs differ")
	}
}

func verifySyntheticSleep(ctx context.Context, origin, token string, phone, advanced bool) error {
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
		args = Range{zeppSource, "Asia/Kolkata", "sleep", "2025-01-31", "2025-01-31"}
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
	if !phone {
		return verifySyntheticWorkout(ctx, session, advanced)
	}
	return nil
}

func verifySyntheticWorkout(ctx context.Context, session *mcp.ClientSession, advanced bool) error {
	query := func(name string, args any, out any) error {
		response, err := session.CallTool(ctx, &mcp.CallToolParams{Name: name, Arguments: args})
		if err != nil || response.IsError {
			return fmt.Errorf("fixture %s failed: %v", name, err)
		}
		data, err := json.Marshal(response.StructuredContent)
		if err != nil {
			return err
		}
		return json.Unmarshal(data, out)
	}
	var list WorkoutList
	if err := query("list_workouts", map[string]string{"source": zeppSource, "zone": "Asia/Kolkata",
		"from": "2025-01-31", "through": "2025-01-31"}, &list); err != nil || len(list.Sessions) != 1 {
		return fmt.Errorf("missing fixture workout: %v", err)
	}
	id := list.Sessions[0].ID
	var details WorkoutDetails
	if err := query("get_workout_details", map[string]string{"workout_id": id, "series": "heart_rate_bpm"}, &details); err != nil {
		return err
	}
	energy := details.Totals["active_kcal"]
	if len(details.Laps) != 2 || details.Laps[0].Pace == nil || *details.Laps[0].Pace != 300 ||
		len(details.Parts) != 2 || details.Parts[0].Heart == nil || details.Parts[0].Heart.Mean != 130 ||
		details.Heart == nil || details.Heart.Mean != 140 || details.Heart.Max != 150 ||
		details.Series["steps_per_min"].Mean != 172 || energy.Value == nil || *energy.Value != 19 ||
		details.Readings == nil || len(details.Readings.Samples) != 3 ||
		details.Readings.Samples[0].At.Sub(details.Start) != 125*time.Millisecond {
		return fmt.Errorf("phone measurement, interval or split mismatch")
	}
	var recovery ExerciseRecovery
	if err := query("get_workout_recovery", WorkoutRef{ID: id}, &recovery); err != nil || len(recovery.Points) != 3 {
		return fmt.Errorf("fixture recovery failed: %v", err)
	}
	for i, drop := range []int{35, 40, 45} {
		if p := recovery.Points[i]; p.Drop == nil || *p.Drop != drop {
			return fmt.Errorf("recovery mismatch at index %d", i)
		}
	}
	var gym WorkoutList
	if err := query("list_workouts", map[string]string{"source": hevySource, "zone": "Asia/Kolkata",
		"from": "2025-01-31", "through": "2025-01-31"}, &gym); err != nil || len(gym.Sessions) != 1 {
		return fmt.Errorf("missing secondary workout: %v", err)
	}
	var lifted WorkoutDetails
	if err := query("get_workout_details", WorkoutRef{ID: gym.Sessions[0].ID}, &lifted); err != nil {
		return err
	}
	kcal := lifted.Totals["total_kcal"].Value
	if gym.Sessions[0].SetCount != 1 || len(lifted.Sets) != 1 || lifted.Sets[0].Exercise != "Bench Press" ||
		lifted.Sets[0].Weight == nil || *lifted.Sets[0].Weight != 25.5 || lifted.Sets[0].Reps == nil || *lifted.Sets[0].Reps != 8 {
		return fmt.Errorf("exported sets were lost or repeated")
	}
	if lifted.HeartSource != zeppSource || lifted.Source != hevySource || lifted.Heart == nil ||
		len(lifted.Parts) != 1 || lifted.Parts[0].Repetitions != 8 || len(lifted.ZeppOverlaps) != 1 ||
		lifted.ZeppOverlaps[0] != id || kcal == nil || *kcal != 61 || len(lifted.Totals) != 1 {
		return fmt.Errorf("source alignment, repetitions or calories changed during sync")
	}
	if lifted.Hevy == nil || lifted.Hevy.Status != "exported_sets" || lifted.Hevy.Rows != 1 {
		return fmt.Errorf("incorrect set coverage after repeat import")
	}
	part := lifted.Parts[0]
	if advanced {
		if lifted.RPE == nil || *lifted.RPE != 6 || part.SetIndex == nil || *part.SetIndex != 0 ||
			part.Weight == nil || *part.Weight != 27.5 || part.RPE == nil || *part.RPE != 7.5 {
			return fmt.Errorf("native lifting measurements changed during sync")
		}
	} else if lifted.RPE != nil || part.SetIndex != nil || part.Weight != nil || part.RPE != nil {
		return fmt.Errorf("unexpected native lifting measurements")
	}
	return nil
}
