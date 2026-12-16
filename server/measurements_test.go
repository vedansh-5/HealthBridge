package main

import (
	"bytes"
	"os"
	"testing"
	"time"
)

func number(n float64) *float64 { return &n }

func sampleFixture() Snapshot {
	d := fixture()
	at := time.Date(2025, 1, 2, 12, 0, 0, 123000000, time.UTC)
	d.Detail = &Measurements{
		Scope: "all_hr", Checked: []string{"heart_rate_bpm", "speed_m_s", "active_kcal"},
		Points:    map[string][]Point{"heart_rate_bpm": {{at.Add(time.Second), number(120)}, {at, number(80)}}},
		Intervals: map[string][]Interval{"active_kcal": {{at, at.Add(3 * time.Minute), number(30)}}},
	}
	return d
}

func TestMeasurementStorage(t *testing.T) {
	store, path, _ := newTestStore(t)
	d := sampleFixture()
	addFixture(t, store, d)
	at := d.Detail.Points["heart_rate_bpm"][1].At
	read := func(start, end time.Time) measuredWindow {
		t.Helper()
		w, err := store.measurements(t.Context(), d.Source, d.Zone, start, end)
		if err != nil {
			t.Fatal(err)
		}
		return w
	}
	if raw, err := os.ReadFile(path); err != nil || bytes.Contains(raw, []byte("heart_rate_bpm")) || bytes.Contains(raw, []byte(at.Format(time.RFC3339Nano))) {
		t.Fatal("unencrypted data")
	}
	w := read(at, at.Add(time.Second))
	pts := w.Points["heart_rate_bpm"]
	if len(pts) != 1 || !pts[0].At.Equal(at) || *pts[0].Value != 80 || len(w.Intervals["active_kcal"]) != 1 {
		t.Fatal("lost timestamp or leaked upper bound")
	}
	earlier := d
	earlier.CapturedAt = d.CapturedAt.Add(-time.Second)
	earlier.Detail = nil
	addFixture(t, store, earlier)
	if len(read(at, at.Add(2*time.Second)).Points["heart_rate_bpm"]) != 2 {
		t.Fatal("stale upload erased samples")
	}
	if err := store.visit(t.Context(), "", nil, func(row Snapshot) error {
		if row.Detail != nil {
			t.Fatal("summary path leaked measurements")
		}
		return nil
	}); err != nil {
		t.Fatal(err)
	}
	_, err := store.db.Exec("UPDATE measurements SET body=(SELECT body FROM days)")
	if err != nil {
		t.Fatal(err)
	}
	if _, err = store.measurements(t.Context(), d.Source, d.Zone, at, at.Add(time.Minute)); err == nil {
		t.Fatal("substituted ciphertext accepted")
	}
	current := d
	current.Detail = nil
	current.CapturedAt = d.CapturedAt.Add(time.Second)
	addFixture(t, store, current)
	if len(read(at, at.Add(time.Minute)).Scope) != 0 {
		t.Fatal("summary-only revision kept old detail")
	}
}

func TestMeasurementValidation(t *testing.T) {
	for i, change := range []func(*Measurements){
		func(m *Measurements) {
			m.Points["heart_rate_bpm"][0].At = m.Points["heart_rate_bpm"][0].At.Add(24 * time.Hour)
		},
		func(m *Measurements) { m.Points["heart_rate_bpm"][0].Value = nil },
		func(m *Measurements) { m.Points["heart_rate_bpm"][0].Value = number(87.5) },
		func(m *Measurements) { m.Intervals["active_kcal"][0].End = m.Intervals["active_kcal"][0].Start },
		func(m *Measurements) { m.Points["gps"] = m.Points["heart_rate_bpm"] },
		func(m *Measurements) { m.Checked = []string{"active_kcal"} },
		func(m *Measurements) { m.Scope = "raw" },
	} {
		day := sampleFixture()
		change(day.Detail)
		if day.valid(time.Now()) {
			t.Errorf("invalid measurement case %d passed", i)
		}
	}
}
