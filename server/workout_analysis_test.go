package main

import (
	"encoding/json"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/modelcontextprotocol/go-sdk/mcp"
)

func exerciseFixture(t *testing.T) (*Store, workoutData, workoutData) {
	t.Helper()
	store, _, _ := newTestStore(t)
	day := fixture()
	loc, _ := zoneLocation(day.Zone)
	start := time.Date(2025, 1, 2, 23, 58, 0, 0, loc)
	half, end := start.Add(2*time.Minute), start.Add(4*time.Minute)
	day.Checked = append(day.Checked, "workouts", "active_kcal")
	day.Metrics["active_kcal"] = Reading{Total: number(2000)}
	day.Metrics["workouts"] = Reading{Sessions: []Session{
		{Start: start, End: end, Type: "running", LapCount: 2, Laps: []Lap{
			{Start: start, End: half, Length: number(500)}, {Start: half, End: end, Length: number(400)},
		}, Segments: []ExercisePart{{Type: "running", Start: &start, End: &half, DurationMS: 120000}}},
		{Start: start.Add(-6 * time.Hour), End: start.Add(-5 * time.Hour), Type: "cycling"},
	}}
	day.Detail = &Measurements{Scope: "all_hr", Checked: []string{heartKey, "active_kcal", "power_w"},
		Points: map[string][]Point{
			heartKey:  {{start.Add(-time.Nanosecond), number(199)}, {start, number(100)}, {start.Add(time.Minute), number(120)}},
			"power_w": {{start, number(150)}, {start.Add(time.Minute), number(250)}},
		}, Intervals: map[string][]Interval{
			"active_kcal": {{start, half, number(11)}, {start, end, number(60)}},
		}}
	addFixture(t, store, day)
	// A second app wrote a reading during the same run.
	other := day
	other.Source = "example.alternate"
	other.Detail = &Measurements{Scope: "all_hr", Checked: []string{heartKey}, Points: map[string][]Point{
		heartKey: {{start.Add(time.Second), number(200)}},
	}}
	addFixture(t, store, other)
	day.Day = "2025-01-03"
	day.Metrics = map[string]Reading{}
	day.Detail = &Measurements{Scope: "all_hr", Checked: []string{heartKey, "active_kcal", "power_w"}, Points: map[string][]Point{
		heartKey: {{half, number(140)}, {end.Add(-time.Second), number(160)}, {end, number(158)},
			{end.Add(64 * time.Second), number(132)}, {end.Add(120 * time.Second), number(111)}, {end.Add(331 * time.Second), number(98)}},
	}}
	addFixture(t, store, day)
	found, err := store.workouts(t.Context(), WorkoutQuery{WindowInput: WindowInput{day.Source, day.Zone, "2025-01-02", "2025-01-02"}})
	if err != nil || len(found.Sessions) != 2 {
		t.Fatal("discovery failed", err)
	}
	if len(found.Sessions[1].Laps) != 0 || found.Sessions[1].LapCount != 2 {
		t.Fatal("list should point to details")
	}
	run, err := store.workout(t.Context(), found.Sessions[1].ID)
	if err != nil {
		t.Fatal(err)
	}
	ride, err := store.workout(t.Context(), found.Sessions[0].ID)
	if err != nil {
		t.Fatal(err)
	}
	return store, run, ride
}

func TestIndividualWorkoutAlignment(t *testing.T) {
	store, run, ride := exerciseFixture(t)
	d, err := run.detail(WorkoutDetailsInput{Series: "power_w", PageInput: PageInput{Limit: 1}})
	if err != nil || d.Heart == nil || d.Heart.Samples != 4 || d.Heart.Mean != 130 || d.Heart.Max != 160 || d.Heart.Min != 100 {
		t.Fatal("incorrect time or source alignment", err)
	}
	if d.Readings == nil || d.Readings.Count != 2 || *d.Readings.Next != 1 || *d.Readings.Samples[0].Value != 150 || d.Series["power_w"].Mean != 200 {
		t.Fatal("sample page or average")
	}
	if *d.Totals["active_kcal"].Value != 60 || *d.Distance != 900 || len(d.Laps) != 2 || *d.Laps[0].Pace != 240 || *d.Laps[1].Pace != 300 || d.Laps[1].Heart.Mean != 150 {
		t.Fatal("invalid totals or lap pace")
	}
	if len(d.Parts) != 1 || d.Parts[0].Heart.Mean != 110 {
		t.Fatal("segment stats")
	}
	if r := ride.summary(); r.Heart != nil || r.Distance != nil || len(r.Totals) != 0 || r.Pace != nil {
		t.Fatal("daily value assigned to workout")
	}
	comparison := compareExercise(ride, run)
	if comparison.SameType || len(comparison.Difference) != 1 || comparison.Difference["elapsed_seconds"] != -3360 {
		t.Fatal("missing values produced changes")
	}
	series, err := store.heartSeries(t.Context(), HeartSeriesInput{Source: run.Source, Zone: run.Zone, Start: run.Start.Format(time.RFC3339), End: run.End.Format(time.RFC3339), PageInput: PageInput{Offset: 2, Limit: 1}})
	if err != nil || series.Stats.Mean != 130 || series.Page.Count != 4 || *series.Page.Next != 3 || *series.Page.Samples[0].Value != 140 || len(series.Coverage) != 2 {
		t.Fatal("midnight pagination")
	}
	if _, err := store.workout(t.Context(), strings.Repeat("x", 40)); err == nil {
		t.Fatal("accepted invalid ID")
	}
	if _, err := run.detail(WorkoutDetailsInput{Series: "heart_rate_bpm", PageInput: PageInput{Offset: 99}}); err == nil {
		t.Fatal("invalid offset accepted")
	}
}

func TestTimeInBandsAndRecoveryGaps(t *testing.T) {
	_, run, ride := exerciseFixture(t)
	zones, err := run.zones(ZoneInput{Boundaries: []int{120, 155}})
	if err != nil || len(zones.Bands) != 3 || zones.Bands[0].Seconds != 60 || zones.Bands[1].Seconds != 60 || zones.Bands[2].Seconds != 0 || zones.Missing != 120 {
		t.Fatal("large gap or threshold incorrectly counted", err)
	}
	defaults, _ := run.zones(ZoneInput{})
	if defaults.Custom || defaults.Bands[0].From != 100 || *defaults.Bands[0].To != 120 || defaults.Covered != 120 {
		t.Fatal("default bands")
	}
	for _, q := range []ZoneInput{{Boundaries: []int{100, 100}}, {Boundaries: []int{100, 80}}, {Boundaries: []int{-5}}, {MaxGap: 301}} {
		if _, err := run.zones(q); err == nil {
			t.Fatal("invalid band accepted")
		}
	}
	absent, _ := ride.zones(ZoneInput{})
	if absent.Status != "no_samples" || absent.Covered != 0 || len(absent.Bands) != 0 {
		t.Fatal("invented zones")
	}
	rec := run.recovery()
	if rec.Baseline.BPM != 158 || *rec.Points[0].Drop != 26 || rec.Points[0].Reading.Offset != 4 || *rec.Points[1].Drop != 47 || rec.Points[2].Drop != nil {
		t.Fatal("incorrect recovery pairing")
	}
	run.Data.Points[heartKey] = append(run.Data.Points[heartKey], Point{run.End.Add(5 * time.Minute), number(90)})
	slices.SortFunc(run.Data.Points[heartKey], func(a, b Point) int { return a.At.Compare(b.At) })
	if *run.recovery().Points[2].Drop != 68 {
		t.Fatal("missing 5-minute recovery")
	}
	intervening := run.End.Add(90 * time.Second)
	run.NextStart = &intervening
	interrupted := run.recovery()
	if interrupted.Points[1].Drop != nil || interrupted.Points[2].Status != "another_workout_started" {
		t.Fatal("used readings from new workout")
	}
	run.Data.Points[heartKey] = []Point{{run.End.Add(-time.Minute), number(150)}, {run.End.Add(time.Minute), number(120)}}
	if run.recovery().Points[0].Drop != nil || run.recovery().Baseline != nil {
		t.Fatal("created baseline")
	}
}

func TestIntervalCoverageAndDuplicateReadings(t *testing.T) {
	a := time.Date(2025, 1, 1, 0, 0, 0, 0, time.UTC)
	b, c := a.Add(time.Minute), a.Add(2*time.Minute)
	if len(withinIntervals([]Interval{{a, a.Add(24 * time.Hour), number(1)}}, a, a.Add(24*time.Hour))) != 0 {
		t.Fatal("allocated full day")
	}
	records := []Interval{{a, b, number(12)}, {b, c, number(13)}}
	if *alignedTotal(records, a, c).Value != 25 {
		t.Fatal("failed to sum split records")
	}
	if s := alignedTotal(records[:1], a, c); s.Value != nil || *s.Partial != 12 {
		t.Fatal("assigned partial total")
	}
	records[1].Start = b.Add(-time.Second)
	if alignedTotal(records, a, c).Value != nil {
		t.Fatal("overlap counted")
	}
	stats := statsFor([]Point{{a, number(90)}, {a, number(90)}, {b, number(120)}, {b, number(119)}, {c, number(110)}})
	if stats.Mean != 100 || stats.Conflicts != 1 || stats.Duplicate != 1 {
		t.Fatal("conflicting samples counted")
	}
}

func TestWorkoutToolCalls(t *testing.T) {
	store, run, ride := exerciseFixture(t)
	ctx := t.Context()
	front, back := mcp.NewInMemoryTransports()
	svc, err := newMCP(store).Connect(ctx, back, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer svc.Close()
	session, err := mcp.NewClient(&mcp.Implementation{Name: "test", Version: "1"}, nil).Connect(ctx, front, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer session.Close()
	ref := WorkoutRef{run.ID}
	cases := map[string]any{
		"get_workout_details":       WorkoutDetailsInput{WorkoutRef: ref, Series: "active_kcal"},
		"get_workout_heart_rate":    WorkoutHeartInput{WorkoutRef: ref, PageInput: PageInput{Limit: 2}},
		"get_workout_recovery":      ref,
		"get_workout_zones":         ZoneInput{WorkoutRef: ref, Boundaries: []int{100, 120, 140}},
		"get_heart_rate_timeseries": HeartSeriesInput{Source: run.Source, Zone: run.Zone, Start: run.Start.Format(time.RFC3339), End: run.End.Format(time.RFC3339)},
		"compare_workouts":          CompareWorkoutsInput{ride.ID, run.ID},
	}
	for name, args := range cases {
		out, err := session.CallTool(ctx, &mcp.CallToolParams{Name: name, Arguments: args})
		if err != nil || out.IsError || out.StructuredContent == nil {
			t.Fatalf("MCP %s: %v %+v", name, err, out)
		}
		raw, _ := json.Marshal(out.StructuredContent)
		if len(raw) < 50 || len(raw) > 32000 || strings.Contains(string(raw), "example.alternate") {
			t.Fatal("unexpected output", name)
		}
	}
}
