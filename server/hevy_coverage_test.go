package main

import (
	"testing"
	"time"
)

func TestHevyCoverageDistinguishesSegmentsAndExportedSets(t *testing.T) {
	zero := 0
	active := ExercisePart{Type: "bench_press", SetIndex: &zero, RPE: number(0)}
	s := Session{Segments: []ExercisePart{{Type: "rest"}, {Type: "pause"}}}
	check := func(status string, rows int) {
		t.Helper()
		h := s.hevyCoverage(hevySource)
		if h.Status != status || h.Rows != rows || s.hevyCoverage(zeppSource) != nil {
			t.Fatalf("wrong coverage %+v", h)
		}
	}
	check("session_only", 0)
	s.Segments = append(s.Segments, active)
	check("no_reps_recorded", 1)
	s.Segments[2].Repetitions = 8
	check("no_load_recorded", 1)
	s.Segments[2].Weight = number(0)
	check("reps_and_load", 1)
	h := s.hevyCoverage(hevySource)
	if h.WithEffort != 1 || h.WithIndex != 1 || h.WithLoad != 1 || h.WithReps != 1 {
		t.Fatal("dropped zero value")
	}
	s.Segments = append(s.Segments, active)
	check("partial_reps_or_load", 2)
	s.sets = exportFixture().HevyExport[0].Sets
	check("exported_sets", 2)
	if s.hevyCoverage(hevySource).WithReps != 1 {
		t.Fatal("combined overlapping segments and sets")
	}
}

func TestHevyLiftingDetailsSurviveSyncAndLateCorrections(t *testing.T) {
	db, _, _ := newTestStore(t)
	d := exportFixture()
	w := d.HevyExport[0]
	d.HevyExport = nil
	session := Session{Start: w.Start, End: w.End, Type: "strength_training", RPE: number(8)}
	update := func(status string) WorkoutDetails {
		t.Helper()
		d.CapturedAt = d.CapturedAt.Add(time.Second)
		d.Metrics["workouts"] = Reading{Sessions: []Session{session}}
		addFixture(t, db, d)
		inv, err := db.inventory(t.Context())
		if err != nil || len(inv.Sources) != 1 {
			t.Fatal("history unavailable")
		}
		source := inv.Sources[0]
		if source.WorkoutCount != 1 || source.Recent[0].HevyStatus != status {
			t.Fatal("wrong coverage in inventory")
		}
		result, err := db.workout(t.Context(), source.Recent[0].ID)
		if err != nil {
			t.Fatal(err)
		}
		details, err := result.detail(WorkoutDetailsInput{})
		if err != nil || details.Hevy.Status != status {
			t.Fatal("wrong coverage in workout details")
		}
		return details
	}
	before := update("session_only")
	index := 0
	end := session.Start.Add(35 * time.Second)
	part := ExercisePart{Start: &session.Start, End: &end, DurationMS: 35000, Type: "bench_press",
		SetIndex: &index, Weight: number(25.5), RPE: number(7.5), Repetitions: 8}
	session.Segments = []ExercisePart{part}
	full := update("reps_and_load")
	if full.ID != before.ID || full.RPE == nil || *full.RPE != 8 || len(full.Parts) != 1 || full.SetCount != 0 {
		t.Fatal("wrong session after correction")
	}
	got := full.Parts[0]
	if *got.SetIndex != 0 || *got.Weight != 25.5 || *got.RPE != 7.5 || got.Repetitions != 8 {
		t.Fatal("lost timed measurements")
	}
	addFixture(t, db, exportFixture())
	matched := update("exported_sets")
	if len(matched.Parts) != 1 || len(matched.Sets) != 2 || matched.Hevy.Rows != 2 {
		t.Fatal("missing independent details")
	}
	for _, bad := range []func(){
		func() { session.Segments[0].Weight = number(-1) },
		func() { session.Segments[0].RPE = number(11) },
		func() { neg := -1; session.Segments[0].SetIndex = &neg },
		func() { session.RPE = number(10.5) },
	} {
		session.Segments[0] = part
		bad()
		d.Metrics["workouts"] = Reading{Sessions: []Session{session}}
		if d.valid(time.Now()) {
			t.Fatal("invalid exercise data accepted")
		}
	}
}
