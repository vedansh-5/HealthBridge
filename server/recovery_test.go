package main

import (
	"testing"
	"time"
)

func addFixture(t *testing.T, store *Store, d Snapshot) {
	t.Helper()
	if !d.valid(time.Now()) {
		t.Fatal("invalid test data")
	}
	if err := store.put(t.Context(), d); err != nil {
		t.Fatal(err)
	}
}

func TestRecoveryByWakeDateAndCoverage(t *testing.T) {
	store, _, _ := newTestStore(t)
	loc, _ := time.LoadLocation("America/New_York")
	base := time.Date(2025, 3, 6, 0, 0, 0, 0, loc)
	for i := 0; i < 5; i++ {
		d := fixture()
		day := base.AddDate(0, 0, i)
		d.Zone = loc.String()
		d.Day = day.Format(time.DateOnly)
		d.Checked = []string{"sleep", "resting_heart_rate_bpm", "hrv_rmssd_ms", "steps"}
		d.CapturedAt = base.AddDate(0, 0, 9)
		if i == 4 {
			d.CapturedAt = day.Add(12 * time.Hour)
		}
		// Use local clock times on both sides of the transition.
		start := time.Date(day.Year(), day.Month(), day.Day(), 23, 0, 0, 0, loc)
		end := time.Date(day.Year(), day.Month(), day.Day()+1, 7, 0, 0, 0, loc)
		v := Session{Type: "sleep", Start: start, End: end,
			StagesMS: map[string]int64{"light": end.Sub(start).Milliseconds() - 3600000, "deep": 1800000, "awake": 1800000}}
		if i == 4 {
			v = Session{Type: "sleep", Start: day.Add(9 * time.Hour), End: day.Add(10 * time.Hour)}
		}
		pulse := float64(70 - i*2)
		d.Metrics = map[string]Reading{"sleep": {Sessions: []Session{v}},
			"resting_heart_rate_bpm": {Stats: &Stats{Count: int64(20 + i), Mean: pulse, Min: pulse - 1, Max: pulse + 1}}}
		addFixture(t, store, d)
	}
	input := WindowInput{"example.fixture", loc.String(), "2025-03-09", "2025-03-10"}
	out, err := store.recovery(t.Context(), input)
	if err != nil || len(out.Days) != 2 {
		t.Fatalf("recovery %v", err)
	}
	first := out.Days[0].Sleep
	if first.Elapsed != 7*3600 || first.Asleep == nil || *first.Asleep != 6.5*3600 || first.FirstStart.Hour() != 23 || first.LastEnd.Hour() != 7 ||
		!first.CompleteWindow || first.Status != "observed" {
		t.Fatalf("DST sleep %+v", first)
	}
	second := out.Days[1]
	if !second.Partial || second.Sleep.Sessions != 2 || second.Sleep.Unstaged != 3600 || second.Sleep.CompleteWindow {
		t.Fatalf("nap %+v", second)
	}
	if second.Missing["hrv_rmssd_ms"] != "no_records" || second.Missing["oxygen_saturation_percent"] != "not_checked" {
		t.Fatal("lost coverage")
	}
	if out.Current.PartialDays != 1 || out.Current.Values["resting_heart_rate_bpm"].Days != 1 ||
		out.Previous.Values["resting_heart_rate_bpm"].Mean != 67 || out.Change["resting_heart_rate_bpm"] != -3 ||
		out.Change["recorded_asleep_seconds"] != -3600 {
		t.Fatalf("incorrect changes %+v", out.Change)
	}
	overview, err := store.overview(t.Context(), OverviewInput{input.Source, input.Zone, input.From})
	if err != nil || overview.Sleep.Elapsed != first.Elapsed || overview.WorkoutStatus != "not_checked" || len(overview.Measurements) != 1 {
		t.Fatal("daily overview")
	}
	other, err := store.recovery(t.Context(), WindowInput{"other.fixture", input.Zone, input.From, input.Through})
	if err != nil || other.Current.UnsyncedDays != 2 || other.Days[0].Sleep.Status != "not_synced" || len(other.Change) > 0 {
		t.Fatal("wrong origin yielded readings")
	}
	if _, err := store.recovery(t.Context(), WindowInput{input.Source, input.Zone, "2025-01-01", "2025-02-01"}); err == nil {
		t.Fatal("accepted 32 days")
	}
}

func TestSleepWithoutStagesAndOverlaps(t *testing.T) {
	day := time.Date(2025, 1, 2, 0, 0, 0, 0, time.UTC)
	one := Session{Type: "sleep", Start: day.Add(-time.Hour), End: day.Add(7 * time.Hour)}
	prior := Snapshot{Day: "2025-01-01", Checked: []string{"sleep"}, Metrics: map[string]Reading{"sleep": {Sessions: []Session{one}}}}
	data := map[string]Snapshot{prior.Day: prior}
	n := wakeNight(day, time.UTC, data)
	if n.Asleep != nil || n.Elapsed != 28800 || n.Unstaged != 28800 || n.CompleteWindow || n.Status != "observed" {
		t.Fatalf("invented stages %+v", n)
	}
	data["2025-01-02"] = Snapshot{Day: "2025-01-02", Checked: []string{"sleep"}, Metrics: map[string]Reading{
		"sleep": {Sessions: []Session{{Type: "sleep", Start: day.Add(6 * time.Hour), End: day.Add(8 * time.Hour)}}}}}
	n = wakeNight(day, time.UTC, data)
	if !n.Overlap || n.Asleep != nil || n.Elapsed != 0 || n.Sessions != 2 {
		t.Fatal("overlap double counted")
	}
}
