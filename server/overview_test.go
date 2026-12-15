package main

import (
	"testing"
	"time"
)

func TestWorkoutCoverageAndPaging(t *testing.T) {
	s, _, _ := newTestStore(t)
	d := fixture()
	d.Checked = append(d.Checked, "workouts", "weight_kg")
	var workouts []Session
	for i := 25; i >= 0; i-- {
		start := time.Date(2025, 1, 2, 0, i, 0, 0, time.UTC)
		workouts = append(workouts, Session{Type: "strength_training", Start: start, End: start.Add(time.Minute),
			Segments: []ExercisePart{{Type: "bench_press", Repetitions: 8, DurationMS: 30000}}})
	}
	d.Metrics["workouts"] = Reading{Sessions: workouts}
	addFixture(t, s, d)
	window := WindowInput{d.Source, d.Zone, "2025-01-01", d.Day}
	first, err := s.workouts(t.Context(), WorkoutQuery{window, 0})
	if err != nil || len(first.Sessions) != 25 || first.NextOffset == nil || *first.NextOffset != 25 || first.Sessions[0].Start.UTC().Minute() != 0 ||
		first.ByType["strength_training"].Seconds != 1560 || first.Coverage["2025-01-01"] != "not_synced" {
		t.Fatal("incorrect workout list")
	}
	second, err := s.workouts(t.Context(), WorkoutQuery{window, *first.NextOffset})
	if err != nil || len(second.Sessions) != 1 || second.Sessions[0].Segments[0].Repetitions != 8 || second.NextOffset != nil {
		t.Fatal("incorrect next page")
	}
	if _, err := s.workouts(t.Context(), WorkoutQuery{window, -1}); err == nil {
		t.Fatal("negative offset")
	}
	all, err := s.overview(t.Context(), OverviewInput{d.Source, d.Zone, d.Day})
	if err != nil || all.Workouts.Count != 26 || len(all.NoRecords) != 1 || all.NoRecords[0] != "weight_kg" || *all.Measurements["steps"].Total != 24 {
		t.Fatal("invalid summary")
	}
	workouts[0].Segments[0].Repetitions = -1
	if d.valid(time.Now()) {
		t.Fatal("negative repetitions")
	}
	workouts[0].Segments[0].Repetitions = 8
	workouts[0].Segments[0].Type = "arbitrary text"
	if d.valid(time.Now()) {
		t.Fatal("unsafe segment name")
	}
}
