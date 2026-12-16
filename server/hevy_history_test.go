package main

import (
	"bytes"
	"os"
	"testing"
	"time"
)

func exportFixture() Snapshot {
	d := fixture()
	d.Source, d.Checked, d.Metrics = hevySource, []string{"workouts"}, map[string]Reading{}
	start := time.Date(2025, 1, 2, 8, 0, 0, 0, time.UTC)
	index, reps := 0, 9
	d.HevyExport = []HevyWorkout{{Start: start, End: start.Add(30 * time.Minute), Sets: []HevySet{
		{Exercise: "Fictional Barbell Press", Index: &index, Type: "normal", Weight: number(21.25), Reps: &reps, RPE: number(7.5)},
		{Exercise: "Fictional Bike", Index: &index, Type: "normal", Distance: number(1500), Seconds: number(180)},
	}}}
	return d
}

func TestHevyHistoryRetryAndCorrections(t *testing.T) {
	store, path, _ := newTestStore(t)
	d := exportFixture()
	addFixture(t, store, d)
	addFixture(t, store, d)
	file, err := os.ReadFile(path)
	if err != nil || bytes.Contains(file, []byte("Fictional Barbell")) {
		t.Fatal("plaintext set in store")
	}
	window := WindowInput{d.Source, d.Zone, d.Day, d.Day}
	list := func(n int) []Workout {
		t.Helper()
		out, err := store.workouts(t.Context(), WorkoutQuery{WindowInput: window})
		if err != nil || len(out.Sessions) != n || out.Coverage[d.Day] != "observed" {
			t.Fatal("workout count or coverage")
		}
		return out.Sessions
	}
	id := list(1)[0].ID
	fixed := exportFixture()
	fixed.HevyExport[0].Sets[0].Weight = number(30)
	fixed.CapturedAt = d.CapturedAt.Add(time.Second)
	addFixture(t, store, fixed)
	addFixture(t, store, d)
	if got := list(1)[0]; got.SetCount != 2 || got.ID != id {
		t.Fatal("changed workout identity")
	}
	w, err := store.workout(t.Context(), id)
	if err != nil {
		t.Fatal(err)
	}
	part, err := w.detail(WorkoutDetailsInput{PageInput: PageInput{Limit: 1}})
	if err != nil || len(part.Sets) != 1 || part.NextSet == nil || *part.NextSet != 1 || *part.Sets[0].Weight != 30 ||
		part.Heart != nil || len(part.Parts) != 0 || part.Sets[0].Seconds != nil {
		t.Fatal("missing or invented measurements")
	}
	tail, err := w.detail(WorkoutDetailsInput{PageInput: PageInput{Offset: 1}})
	if err != nil || len(tail.Sets) != 1 || *tail.Sets[0].Distance != 1500 || tail.Sets[0].Weight != nil || tail.NextSet != nil {
		t.Fatal("wrong set page")
	}
	more := exportFixture()
	more.HevyExport[0].Start = more.HevyExport[0].Start.Add(time.Hour)
	more.HevyExport[0].End = more.HevyExport[0].End.Add(time.Hour)
	addFixture(t, store, more)
	list(2)
}

func TestHevyExportAndHealthConnectInEitherOrder(t *testing.T) {
	for _, first := range []bool{true, false} {
		s, _, _ := newTestStore(t)
		ex := exportFixture()
		session := ex.HevyExport[0]
		start, end := session.Start.Add(time.Second), session.End.Add(45*time.Second)
		live := exportFixture()
		live.HevyExport = nil
		live.CapturedAt = ex.CapturedAt.Add(-time.Hour)
		live.Metrics["workouts"] = Reading{Sessions: []Session{{Type: "strength_training", Start: start, End: end}}}
		live.Detail = &Measurements{Scope: "workouts", Checked: []string{"total_kcal"},
			Intervals: map[string][]Interval{"total_kcal": {{start, end, number(71)}}}}
		if first {
			addFixture(t, s, ex)
			addFixture(t, s, live)
		} else {
			addFixture(t, s, live)
			addFixture(t, s, ex)
		}
		q := WorkoutQuery{WindowInput: WindowInput{ex.Source, ex.Zone, ex.Day, ex.Day}}
		rows, err := s.workouts(t.Context(), q)
		if err != nil || len(rows.Sessions) != 1 || rows.Sessions[0].SetCount != 2 || !rows.Sessions[0].Start.Equal(start) {
			t.Fatal("same workout counted twice")
		}
		w, err := s.workout(t.Context(), rows.Sessions[0].ID)
		if err != nil || w.summary().Totals["total_kcal"].Value == nil || *w.summary().Totals["total_kcal"].Value != 71 {
			t.Fatal("lost live measurements")
		}
		live.CapturedAt = ex.CapturedAt.Add(time.Hour)
		live.Detail = nil
		live.Metrics = map[string]Reading{}
		addFixture(t, s, live)
		rows, err = s.workouts(t.Context(), q)
		if err != nil || len(rows.Sessions) != 1 || rows.Sessions[0].SetCount != 2 || !rows.Sessions[0].Start.Equal(session.Start) {
			t.Fatal("live refresh erased history")
		}
	}
}

func TestHevyExportValidation(t *testing.T) {
	cases := []func(*Snapshot){
		func(d *Snapshot) { d.Source = zeppSource },
		func(d *Snapshot) { d.Metrics["workouts"] = Reading{} },
		func(d *Snapshot) { d.HevyExport[0].End = d.HevyExport[0].Start },
		func(d *Snapshot) { d.HevyExport[0].ImportedAt = &d.CapturedAt },
		func(d *Snapshot) { d.HevyExport[0].Sets[0].Exercise = "bad\nline" },
		func(d *Snapshot) { d.HevyExport[0].Sets[0].RPE = number(11) },
		func(d *Snapshot) { d.HevyExport[0].Sets[0].Index = nil },
		func(d *Snapshot) { d.HevyExport = append(d.HevyExport, d.HevyExport[0]) },
		func(d *Snapshot) { d.HevyExport[0].Sets = nil },
	}
	for i, mutate := range cases {
		d := exportFixture()
		mutate(&d)
		if d.valid(time.Now()) {
			t.Errorf("accepted invalid input %d", i)
		}
	}
}

func TestInventoryLinksSparseWorkoutsAndCountsEverySetOnce(t *testing.T) {
	s, _, _ := newTestStore(t)
	d := exportFixture()
	original := d.HevyExport[0]
	loc, _ := zoneLocation(d.Zone)
	for i := 0; i < 14; i++ {
		d.HevyExport[0].Start = original.Start.AddDate(0, -i, 0)
		d.HevyExport[0].End = original.End.AddDate(0, -i, 0)
		d.Day = d.HevyExport[0].Start.In(loc).Format(time.DateOnly)
		addFixture(t, s, d)
		addFixture(t, s, d)
	}
	blank := fixture()
	blank.Source = zeppSource
	addFixture(t, s, blank)
	out, err := s.inventory(t.Context())
	if err != nil || len(out.Sources) != 2 {
		t.Fatal("source discovery failed")
	}
	var gym Source
	for _, v := range out.Sources {
		if v.Source == hevySource {
			gym = v
		} else if v.WorkoutCount != 0 || len(v.Recent) != 0 || v.ImportedSets != 0 {
			t.Fatal("mixed sources")
		}
	}
	if gym.WorkoutCount != 14 || gym.ImportedSets != 28 || len(gym.Recent) != 12 {
		t.Fatal("wrong history size or duplicate import")
	}
	for i, ref := range gym.Recent {
		if i > 0 && ref.Day >= gym.Recent[i-1].Day {
			t.Fatal("expected newest first")
		}
		w, err := s.workout(t.Context(), ref.ID)
		if err != nil || w.Start.In(loc).Format(time.DateOnly) != ref.Day || ref.SetCount != len(w.sets) {
			t.Fatal("wrong workout reference")
		}
	}
}
