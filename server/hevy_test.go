package main

import (
	"slices"
	"testing"
	"time"
)

func TestHevyWorkoutAlignsOnlyZeppHeartRate(t *testing.T) {
	store, _, _ := newTestStore(t)
	day := fixture()
	loc, _ := zoneLocation(day.Zone)
	start := time.Date(2025, 1, 2, 23, 58, 0, 0, loc)
	end := start.Add(4 * time.Minute)
	session := Session{Type: "strength_training", Start: start, End: end}
	day.Source = hevySource
	day.Checked = []string{"workouts"}
	day.Metrics = map[string]Reading{"workouts": {Sessions: []Session{session}}}
	day.Detail = &Measurements{Scope: "workouts", Checked: []string{"total_kcal"},
		Intervals: map[string][]Interval{"total_kcal": {{start, end, number(72)}}}}
	addFixture(t, store, day)
	ref := identifyWorkouts(day, loc)[0].ID
	read := func() workoutData {
		w, err := store.workout(t.Context(), ref)
		if err != nil {
			t.Fatal(err)
		}
		return w
	}
	other := day
	other.Source = "example.different"
	other.Detail = &Measurements{Scope: "all_hr", Checked: []string{heartKey},
		Points: map[string][]Point{heartKey: {{start, number(210)}}}}
	addFixture(t, store, other)
	if w := read(); w.heartSource() != "" || w.summary().Heart != nil {
		t.Fatal("unrelated source supplied HR")
	}

	watch := day
	watch.Source = zeppSource
	watch.Detail = &Measurements{Scope: "all_hr", Checked: []string{heartKey, "power_w", "total_kcal"},
		Points: map[string][]Point{heartKey: {{start.Add(-time.Second), number(200)}, {start, number(100)}, {start.Add(time.Minute), number(120)}},
			"power_w": {{start, number(450)}}},
		Intervals: map[string][]Interval{"total_kcal": {{start, end, number(130)}}}}
	addFixture(t, store, watch)
	watchID := identifyWorkouts(watch, loc)[0].ID
	watch.Day = "2025-01-03"
	watch.Metrics = map[string]Reading{"workouts": {Sessions: []Session{{Type: "walking", Start: end.Add(110 * time.Second), End: end.Add(200 * time.Second)}}}}
	watch.Detail = &Measurements{Scope: "all_hr", Checked: []string{heartKey}, Points: map[string][]Point{heartKey: {
		{end.Add(-time.Second), number(140)}, {end, number(135)}, {end.Add(time.Minute), number(110)}, {end.Add(2 * time.Minute), number(125)},
	}}}
	addFixture(t, store, watch)

	w := read()
	details, err := w.detail(WorkoutDetailsInput{Series: heartKey})
	if err != nil || details.Source != hevySource || details.HeartSource != zeppSource || details.Heart == nil ||
		details.Heart.Mean != 120 || details.Readings.Count != 3 || !slices.Equal(details.ZeppOverlaps, []string{watchID}) {
		t.Fatal("expected separate workout and heart-rate sources with an overlap hint")
	}
	if v := details.Totals["total_kcal"].Value; v == nil || *v != 72 || len(details.Series) != 0 {
		t.Fatal("cross-source double counting")
	}
	heart, err := w.heartSeries(PageInput{Limit: 2})
	if err != nil || heart.HeartSource != zeppSource || heart.Source != hevySource || heart.Page.Count != 3 ||
		heart.Coverage[day.Day] != "all_available_samples_requested" {
		t.Fatal("wrong series attribution")
	}
	zones, err := w.zones(ZoneInput{})
	if err != nil || zones.HeartSource != zeppSource || zones.Covered != 60 {
		t.Fatal("wrong zone data")
	}
	r := w.recovery()
	if r.HeartSource != zeppSource || r.Points[0].Drop == nil || *r.Points[0].Drop != 25 ||
		r.Points[1].Status != "another_workout_started" {
		t.Fatal("wrong recovery source or next session")
	}
	raw, err := store.heartSeries(t.Context(), HeartSeriesInput{Source: hevySource, Zone: day.Zone, Start: start.Format(time.RFC3339), End: end.Format(time.RFC3339)})
	if err != nil || raw.Page.Count != 0 {
		t.Fatal("source-filtered timeseries leaked a different source")
	}
	for _, source := range []string{hevySource, zeppSource} {
		list, err := store.workouts(t.Context(), WorkoutQuery{WindowInput: WindowInput{Source: source, Zone: day.Zone, From: day.Day, Through: day.Day}})
		if err != nil || len(list.Sessions) != 1 || list.ByType[session.Type].Count != 1 {
			t.Fatal("duplicate workout")
		}
	}
	day.CapturedAt = day.CapturedAt.Add(time.Second)
	day.Detail = &Measurements{Scope: "workouts", Checked: []string{heartKey}, Points: map[string][]Point{heartKey: {{start, number(99)}}}}
	addFixture(t, store, day)
	own := read().summary()
	if own.HeartSource != hevySource || own.Heart.Samples != 1 || own.Heart.Mean != 99 {
		t.Fatal("mixed direct and fallback readings")
	}
}

func TestHevyNoHeartRateWithoutAlignedSamples(t *testing.T) {
	store, _, _ := newTestStore(t)
	day := fixture()
	loc, _ := zoneLocation(day.Zone)
	start := time.Date(2025, 1, 2, 12, 0, 0, 0, loc)
	end := start.Add(time.Hour)
	day.Source = hevySource
	day.Checked = []string{"workouts"}
	day.Metrics = map[string]Reading{"workouts": {Sessions: []Session{{Start: start, End: end, Type: "strength_training"}}}}
	addFixture(t, store, day)
	ref := identifyWorkouts(day, loc)[0].ID
	watch := fixture()
	watch.Source = zeppSource
	watch.Detail = &Measurements{Scope: "all_hr", Checked: []string{heartKey},
		Points: map[string][]Point{heartKey: {{start.Add(-time.Second), number(135)}, {end, number(137)}}}}
	addFixture(t, store, watch)
	watch.Zone = "UTC"
	watch.Detail.Points[heartKey] = []Point{{start, number(152)}}
	addFixture(t, store, watch)
	w, err := store.workout(t.Context(), ref)
	if err != nil || w.summary().Heart != nil || w.heartSource() != "" || w.recovery().Baseline != nil {
		t.Fatal("out-of-window samples, other zone or daily data used")
	}
}
