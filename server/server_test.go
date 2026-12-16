package main

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/modelcontextprotocol/go-sdk/mcp"
	"golang.org/x/oauth2"
)

func newTestStore(t *testing.T) (*Store, string, []byte) {
	t.Helper()
	key := make([]byte, 32)
	if _, err := rand.Read(key); err != nil {
		t.Fatal(err)
	}
	path := filepath.Join(t.TempDir(), "fixture.sqlite")
	s, err := openStore(path, key)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { s.db.Close() })
	return s, path, key
}

func fixture() Snapshot {
	total := 24.0
	return Snapshot{Version: 1, Source: "example.fixture", Zone: "Asia/Kolkata", Day: "2025-01-02",
		CapturedAt: time.Date(2025, 1, 4, 0, 0, 0, 0, time.UTC), Checked: []string{"steps", "heart_rate_bpm", "sleep"},
		Metrics: map[string]Reading{"steps": {Total: &total}, "heart_rate_bpm": {Stats: &Stats{Count: 2, Min: 55, Mean: 60, Max: 65}}}}
}

func TestPhoneUploadToMCP(t *testing.T) {
	store, path, key := newTestStore(t)
	upload, read := rand.Text()+rand.Text(), rand.Text()+rand.Text()
	handler, err := newHandler(store, upload, read, nil)
	if err != nil {
		t.Fatal(err)
	}
	srv := httptest.NewServer(handler)
	defer srv.Close()
	ctx := t.Context()
	put := func(s Snapshot, credential string) int {
		t.Helper()
		data, err := json.Marshal(s)
		if err != nil {
			t.Fatal(err)
		}
		req, _ := http.NewRequestWithContext(ctx, "PUT", srv.URL+"/v1/days", bytes.NewReader(data))
		req.Header.Set("Authorization", "Bearer "+credential)
		res, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		res.Body.Close()
		return res.StatusCode
	}
	f := fixture()
	if put(f, read) != 401 || put(f, upload) != 204 || put(f, upload) != 204 {
		t.Fatal("upload or credential isolation failed")
	}
	if f.Metrics["steps"].Total == nil {
		t.Fatal("missing fixture")
	}
	older := f
	older.CapturedAt = older.CapturedAt.Add(-time.Hour)
	older.Metrics = map[string]Reading{}
	if put(older, upload) != 204 {
		t.Fatal("retry failed")
	}
	second := f
	second.Day = "2025-01-03"
	second.Metrics = map[string]Reading{"heart_rate_bpm": {Stats: &Stats{Count: 1, Min: 90, Mean: 90, Max: 90}}}
	if put(second, upload) != 204 {
		t.Fatal("second upload failed")
	}
	connect := func(credential string) (*mcp.ClientSession, error) {
		client := mcp.NewClient(&mcp.Implementation{Name: "integration-test", Version: "1"}, nil)
		httpClient := oauth2.NewClient(ctx, oauth2.StaticTokenSource(&oauth2.Token{AccessToken: credential}))
		return client.Connect(ctx, &mcp.StreamableClientTransport{Endpoint: srv.URL + "/mcp", HTTPClient: httpClient}, nil)
	}
	if session, err := connect(upload); err == nil {
		session.Close()
		t.Fatal("upload credential could query")
	}
	session, err := connect(read)
	if err != nil {
		t.Fatal(err)
	}
	defer session.Close()
	tools, err := session.ListTools(ctx, nil)
	if err != nil || len(tools.Tools) != 12 {
		t.Fatalf("tool discovery: %v", err)
	}
	for _, tool := range tools.Tools {
		if tool.Annotations == nil || !tool.Annotations.ReadOnlyHint {
			t.Fatal("missing read-only hint")
		}
	}
	call := func(name string, args, output any) {
		t.Helper()
		res, err := session.CallTool(ctx, &mcp.CallToolParams{Name: name, Arguments: args})
		if err != nil || res.IsError || len(res.Content) == 0 {
			t.Fatalf("%s failed: %v", name, err)
		}
		b, err := json.Marshal(res.StructuredContent)
		if err != nil {
			t.Fatal(err)
		}
		if err = json.Unmarshal(b, output); err != nil {
			t.Fatal(err)
		}
	}
	var inventory Inventory
	call("list_metrics", struct{}{}, &inventory)
	if len(inventory.Sources) != 1 || !slices.Equal(inventory.Sources[0].Observed, []string{"heart_rate_bpm", "steps"}) {
		t.Fatalf("inventory: %+v", inventory)
	}
	var overview Overview
	call("get_daily_overview", OverviewInput{f.Source, f.Zone, f.Day}, &overview)
	if !overview.Synced || *overview.Measurements["steps"].Total != 24 {
		t.Fatal("overview unavailable")
	}
	window := WindowInput{f.Source, f.Zone, f.Day, second.Day}
	var recovery Recovery
	call("get_recovery_trends", window, &recovery)
	if len(recovery.Days) != 2 || len(recovery.Change) != 0 {
		t.Fatal("recovery data invented")
	}
	var workouts WorkoutList
	call("list_workouts", window, &workouts)
	if workouts.Coverage[f.Day] != "not_checked" || len(workouts.Sessions) > 0 {
		t.Fatal("workout data invented")
	}
	q := Range{f.Source, f.Zone, "steps", "2025-01-01", "2025-01-03"}
	var days Days
	call("read_daily_metric", q, &days)
	if len(days.Days) != 3 || days.Days[0].Status != "not_synced" || *days.Days[1].Value.Total != 24 || days.Days[2].Status != "no_records" {
		t.Fatalf("coverage: %+v", days)
	}
	var cmp Comparison
	call("compare_periods", ComparisonInput{f.Source, f.Zone, "heart_rate_bpm", "2025-01-01", "2025-01-03", "2025-01-03", "2025-01-03"}, &cmp)
	if cmp.A.SampleStats.Mean != 70 || cmp.A.SampleStats.Count != 3 || cmp.B.SampleStats.Mean != 90 || cmp.A.Coverage["not_synced"] != 1 {
		t.Fatalf("comparison: %+v", cmp)
	}
	q.Metric = "weight_kg"
	call("read_daily_metric", q, &days)
	if days.Days[1].Status != "not_checked" {
		t.Fatal("missing grant looked like empty data")
	}
	replacement := f
	replacement.CapturedAt = f.CapturedAt.Add(time.Minute)
	replacement.Metrics = map[string]Reading{}
	if put(replacement, upload) != 204 {
		t.Fatal("replacement failed")
	}
	q.Metric = "steps"
	call("read_daily_metric", q, &days)
	if days.Days[1].Status != "no_records" {
		t.Fatal("deleted entry survived refresh")
	}
	corrupt := f
	corrupt.Checked = []string{"steps"}
	if put(corrupt, upload) != 400 {
		t.Fatal("accepted unchecked data")
	}
	dbBytes, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	if bytes.Contains(dbBytes, []byte("heart_rate_bpm")) {
		t.Fatal("plaintext payload in database")
	}
	reopened, err := openStore(path, key)
	if err != nil {
		t.Fatal(err)
	}
	reopened.db.Close()
	badKey := make([]byte, 32)
	if other, err := openStore(path, badKey); err == nil {
		other.db.Close()
		t.Fatal("opened existing store with wrong key")
	}
}

func TestOAuthResourceAndAuthorization(t *testing.T) {
	store, _, _ := newTestStore(t)
	resource := "https://health.example.org/mcp"
	subject := "fixture-owner"
	intro := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		id, secret, ok := r.BasicAuth()
		if !ok || id != "fixture-client" || secret != "fixture-secret" {
			w.WriteHeader(401)
			return
		}
		claims := map[string]any{"active": true, "sub": subject, "aud": []string{resource}, "scope": readScope, "exp": time.Now().Add(time.Hour).Unix()}
		switch r.FormValue("token") {
		case "other-user":
			claims["sub"] = "other"
		case "other-audience":
			claims["aud"] = "https://example.org"
		case "expired":
			claims["exp"] = time.Now().Add(-time.Hour).Unix()
		case "future":
			claims["nbf"] = time.Now().Add(time.Hour).Unix()
		case "write-only":
			claims["scope"] = "health:upload"
		case "inactive":
			claims["active"] = false
		case "issuer-mismatch":
			claims["iss"] = "https://other.example.org"
		}
		json.NewEncoder(w).Encode(claims)
	}))
	defer intro.Close()
	o := &OAuth{resource, "https://id.example.org", intro.URL, "fixture-client", "fixture-secret", subject}
	h, err := newHandler(store, rand.Text()+rand.Text(), "", o)
	if err != nil {
		t.Fatal(err)
	}
	req := httptest.NewRequest("GET", "/.well-known/oauth-protected-resource/mcp", nil)
	res := httptest.NewRecorder()
	h.ServeHTTP(res, req)
	if res.Code != 200 || !strings.Contains(res.Body.String(), resource) {
		t.Fatal("resource discovery failed")
	}
	for token, want := range map[string]int{"": 401, "other-user": 401, "other-audience": 401, "inactive": 401, "expired": 401, "future": 401, "issuer-mismatch": 401, "write-only": 403} {
		req = httptest.NewRequest("POST", "/mcp", nil)
		if token != "" {
			req.Header.Set("Authorization", "Bearer "+token)
		}
		res = httptest.NewRecorder()
		h.ServeHTTP(res, req)
		if res.Code != want || !strings.Contains(res.Header().Get("WWW-Authenticate"), "resource_metadata") {
			t.Fatalf("authorization: %d for %q", res.Code, token)
		}
	}
	info, err := o.verify(context.Background(), "owner")
	if err != nil || info.UserID != subject {
		t.Fatal("owner rejected")
	}
	req.Header.Set("Origin", "https://another.example.org")
	res = httptest.NewRecorder()
	h.ServeHTTP(res, req)
	if res.Code != 403 {
		t.Fatal("unexpected browser origin accepted")
	}
}

func TestSleepByStartDate(t *testing.T) {
	store, _, _ := newTestStore(t)
	day := fixture()
	bed := time.Date(2025, 1, 2, 18, 0, 0, 0, time.UTC)
	session := Session{Start: bed, End: bed.Add(7 * time.Hour), Type: "sleep",
		StagesMS: map[string]int64{"deep": 3_600_000, "awake": 30_000}}
	day.Metrics["sleep"] = Reading{Sessions: []Session{session}}
	if !day.valid(time.Now()) {
		t.Fatal("overnight sleep should be assigned to the local start date")
	}
	if err := store.put(t.Context(), day); err != nil {
		t.Fatal(err)
	}
	period, err := store.period(t.Context(), Range{day.Source, day.Zone, "sleep", day.Day, "2025-01-03"})
	if err != nil || period.Sessions != 1 || period.SessionSeconds != 25200 || period.StageSeconds["deep"] != 3600 || period.StageSeconds["awake"] != 30 {
		t.Fatalf("session or stage totals: %+v %v", period, err)
	}
	session.StagesMS["unknown"] = 25_200_000
	if day.valid(time.Now()) {
		t.Fatal("sum of stages exceeds session duration")
	}
}
