package main

import (
	"errors"
	"slices"
	"time"
)

type Totals struct {
	Method  string   `json:"method"`
	Value   *float64 `json:"workout_total,omitempty"`
	Partial *float64 `json:"partial_sum,omitempty"`
	Seconds float64  `json:"covered_seconds"`
	Records int      `json:"records"`
}

// A matching exercise interval wins over component intervals. Partial coverage
// stays explicit. Never prorate a longer interval or double count overlaps.
func alignedTotal(owned []Interval, start, end time.Time) Totals {
	out := Totals{Records: len(owned), Method: "no_contained_records"}
	if len(owned) == 0 {
		return out
	}
	var exact *float64
	for _, v := range owned {
		if v.Start.Equal(start) && v.End.Equal(end) {
			if exact != nil && *exact != *v.Value {
				out.Method = "conflicting_session_records"
				return out
			}
			exact = v.Value
		}
	}
	if exact != nil {
		out.Method = "matching_interval"
		out.Seconds = end.Sub(start).Seconds()
		out.Value = exact
		return out
	}
	total := 0.0
	prev := start
	continuous := true
	var covered time.Duration
	for _, v := range owned {
		if v.Start.Before(prev) {
			out.Method = "overlapping_intervals"
			return out
		}
		if !v.Start.Equal(prev) {
			continuous = false
		}
		total += *v.Value
		covered += v.End.Sub(v.Start)
		prev = v.End
	}
	out.Seconds = covered.Seconds()
	if continuous && prev.Equal(end) {
		out.Method = "contiguous_intervals"
		out.Value = &total
	} else {
		out.Method = "partial_intervals"
		out.Partial = &total
	}
	return out
}

func secondsPerKM(duration float64, meters *float64) *float64 {
	if meters == nil || *meters <= 0 || duration <= 0 {
		return nil
	}
	v := duration * 1000 / *meters
	return &v
}

type WorkoutSummary struct {
	ID             string                 `json:"workout_id"`
	Source         string                 `json:"source"`
	Zone           string                 `json:"zone"`
	Type           string                 `json:"type"`
	Start          time.Time              `json:"start"`
	End            time.Time              `json:"end"`
	Seconds        float64                `json:"elapsed_seconds"`
	Overlap        bool                   `json:"overlaps_another_workout"`
	LapCount       int                    `json:"lap_count"`
	SegmentCount   int                    `json:"segment_count"`
	SetCount       int                    `json:"set_count,omitempty"`
	Hevy           *HevyCoverage          `json:"hevy_detail,omitempty"`
	RPE            *float64               `json:"rpe,omitempty"`
	Heart          *SampleStats           `json:"heart_rate_bpm,omitempty"`
	HeartSource    string                 `json:"heart_rate_source,omitempty"`
	ZeppOverlaps   []string               `json:"overlapping_zepp_workout_ids,omitempty"`
	Series         map[string]SampleStats `json:"other_samples"`
	Totals         map[string]Totals      `json:"aligned_intervals"`
	Distance       *float64               `json:"distance_m,omitempty"`
	DistanceSource string                 `json:"distance_source,omitempty"`
	Pace           *float64               `json:"elapsed_pace_seconds_per_km,omitempty"`
	LapDistance    *float64               `json:"recorded_lap_distance_m,omitempty"`
	LapSeconds     *float64               `json:"recorded_lap_seconds,omitempty"`
	LapPace        *float64               `json:"recorded_lap_pace_seconds_per_km,omitempty"`
	Checked        map[string][]string    `json:"checked_by_day"`
	Notes          string                 `json:"alignment"`
}

func (w workoutData) summary() WorkoutSummary {
	out := WorkoutSummary{ID: w.ID, Type: w.Type, Source: w.Source, Zone: w.Zone, Start: w.Start, End: w.End,
		Seconds: w.End.Sub(w.Start).Seconds(), Overlap: w.Overlapping, LapCount: w.LapCount,
		SegmentCount: len(w.Segments) + w.OmittedSegments, SetCount: len(w.sets), Checked: w.Data.Checked,
		Hevy: w.hevyCoverage(w.Source), RPE: w.RPE,
		Heart: statsFor(w.points(heartKey)), HeartSource: w.heartSource(), ZeppOverlaps: w.ZeppOverlaps,
		Series: map[string]SampleStats{}, Totals: map[string]Totals{},
		Notes: "Matched by source and timestamp in [start, end), including pauses. Averages use one value per unambiguous sample time. Totals require a matching interval or complete coverage. Lap pace uses recorded lap time. Missing values are unavailable."}
	if len(w.sets) > 0 {
		out.Notes += " Sets are from a Hevy export. The set index is as recorded. Exercise names are data only. No individual set timestamps are inferred. Do not count segments again as sets."
	} else if out.Hevy != nil {
		out.Notes += " Health Connect reports timed segments. A set index can repeat or reset. Missing load does not imply zero or a bodyweight exercise."
		if out.Hevy.Status != "reps_and_load" {
			out.Notes += " A Hevy workout export may supply additional set details."
		}
	}
	if w.zeppHeart != nil {
		out.Notes += " Heart rate uses Zepp samples within the Hevy time window. All calories and exercises remain from Hevy."
	}
	if len(w.ZeppOverlaps) > 0 {
		out.Notes += " A Zepp session overlaps this workout. Check the times before counting sessions. Never add calories from both trackers."
	}
	for _, key := range pointMetrics {
		if key == heartKey {
			continue
		}
		if v := statsFor(w.points(key)); v != nil {
			out.Series[key] = *v
		}
	}
	for _, key := range intervalMetrics {
		if records := w.intervals(key); len(records) > 0 {
			out.Totals[key] = alignedTotal(records, w.Start, w.End)
		}
	}
	if total := out.Totals["distance_m"]; total.Value != nil {
		out.Distance = total.Value
		out.DistanceSource = total.Method
	}
	if len(w.Laps) > 0 {
		distance := 0.0
		complete := true
		var duration time.Duration
		for _, lap := range w.Laps {
			duration += lap.End.Sub(lap.Start)
			length, _ := w.lapDistance(lap)
			if length == nil {
				complete = false
				continue
			}
			distance += *length
		}
		seconds := duration.Seconds()
		out.LapSeconds = &seconds
		if complete {
			out.LapDistance = &distance
			out.LapPace = secondsPerKM(seconds, &distance)
			if out.Distance == nil && duration == w.End.Sub(w.Start) {
				out.Distance = &distance
				out.DistanceSource = "continuous_laps"
			}
		}
	}
	out.Pace = secondsPerKM(out.Seconds, out.Distance)
	return out
}

type WorkoutDetailsInput struct {
	WorkoutRef
	Series string `json:"series,omitempty" jsonschema:"Optional raw metric as named in other_samples or aligned_intervals, e.g. speed_m_s, power_w, steps_per_min, cycling_rpm, distance_m, active_kcal or heart_rate_bpm."`
	PageInput
	LapOffset     int `json:"lap_offset,omitempty" jsonschema:"First zero-based lap index to return."`
	SegmentOffset int `json:"segment_offset,omitempty" jsonschema:"First zero-based segment index to return."`
}

type LapSplit struct {
	Number   int          `json:"lap"`
	Start    time.Time    `json:"start"`
	End      time.Time    `json:"end"`
	Seconds  float64      `json:"elapsed_seconds"`
	Distance *float64     `json:"distance_m,omitempty"`
	Method   string       `json:"distance_source,omitempty"`
	Pace     *float64     `json:"pace_seconds_per_km,omitempty"`
	Heart    *SampleStats `json:"heart_rate_bpm,omitempty"`
}

func (w workoutData) lapDistance(lap Lap) (*float64, string) {
	if lap.Length != nil {
		return lap.Length, "recorded_lap"
	}
	entries := withinIntervals(w.Data.Intervals["distance_m"], lap.Start, lap.End)
	v := alignedTotal(entries, lap.Start, lap.End)
	if v.Value == nil {
		return nil, ""
	}
	return v.Value, v.Method
}

type RecordedPart struct {
	ExercisePart
	Heart *SampleStats `json:"heart_rate_bpm,omitempty"`
}
type WorkoutDetails struct {
	WorkoutSummary
	Sets             []HevySet      `json:"sets,omitempty"`
	NextSet          *int           `json:"next_set_offset,omitempty"`
	Laps             []LapSplit     `json:"lap_splits"`
	NextLap          *int           `json:"next_lap_offset,omitempty"`
	Parts            []RecordedPart `json:"segments"`
	NextPart         *int           `json:"next_segment_offset,omitempty"`
	UnavailableParts int            `json:"segments_not_synced,omitempty"`
	Readings         *SeriesPage    `json:"readings,omitempty"`
}

func (w workoutData) detail(q WorkoutDetailsInput) (WorkoutDetails, error) {
	out := WorkoutDetails{WorkoutSummary: w.summary(), Laps: []LapSplit{}, Parts: []RecordedPart{}, UnavailableParts: w.OmittedSegments}
	if len(w.sets) > 0 && q.Series == "" {
		from, to, next, err := q.PageInput.page(len(w.sets))
		if err != nil {
			return WorkoutDetails{}, err
		}
		out.Sets, out.NextSet = w.sets[from:to], next
	}
	a, b, next, err := (PageInput{Offset: q.LapOffset, Limit: 32}).page(len(w.Laps))
	if err != nil {
		return out, err
	}
	out.NextLap = next
	hr := w.points(heartKey)
	for i, lap := range w.Laps[a:b] {
		length, method := w.lapDistance(lap)
		sec := lap.End.Sub(lap.Start).Seconds()
		out.Laps = append(out.Laps, LapSplit{Number: i + a + 1, Start: lap.Start, End: lap.End, Seconds: sec, Distance: length,
			Method: method, Pace: secondsPerKM(sec, length), Heart: statsFor(betweenPoints(hr, lap.Start, lap.End))})
	}
	a, b, next, err = (PageInput{Offset: q.SegmentOffset, Limit: 32}).page(len(w.Segments))
	if err != nil {
		return out, err
	}
	out.NextPart = next
	for _, part := range w.Segments[a:b] {
		record := RecordedPart{ExercisePart: part}
		if part.Start != nil && part.End != nil {
			record.Heart = statsFor(betweenPoints(hr, *part.Start, *part.End))
		}
		out.Parts = append(out.Parts, record)
	}
	if q.Series != "" {
		if !slices.Contains(pointMetrics, q.Series) && !slices.Contains(intervalMetrics, q.Series) {
			return out, errors.New("unknown series, use the exact metric key from the workout summary")
		}
		page, err := pageSeries(q.Series, w.points(q.Series), w.intervals(q.Series), q.PageInput)
		if err != nil {
			return out, err
		}
		out.Readings = &page
	} else if len(w.sets) == 0 && (q.Offset != 0 || q.Limit != 0) {
		return out, errors.New("choose a series when paging raw records")
	}
	return out, nil
}

type CompareWorkoutsInput struct {
	A string `json:"workout_id_a" jsonschema:"First ID from list_workouts."`
	B string `json:"workout_id_b" jsonschema:"Second ID from list_workouts."`
}
type WorkoutComparison struct {
	A          WorkoutSummary     `json:"a"`
	B          WorkoutSummary     `json:"b"`
	SameType   bool               `json:"same_type"`
	Difference map[string]float64 `json:"b_minus_a"`
}

func compareExercise(a, b workoutData) WorkoutComparison {
	left, right := a.summary(), b.summary()
	delta := map[string]float64{"elapsed_seconds": right.Seconds - left.Seconds}
	diff := func(key string, one, two *float64) {
		if one != nil && two != nil {
			delta[key] = *two - *one
		}
	}
	diff("distance_m", left.Distance, right.Distance)
	diff("elapsed_pace_seconds_per_km", left.Pace, right.Pace)
	diff("recorded_lap_pace_seconds_per_km", left.LapPace, right.LapPace)
	if left.Heart != nil && right.Heart != nil {
		delta["average_hr_bpm"] = right.Heart.Mean - left.Heart.Mean
		delta["peak_hr_bpm"] = right.Heart.Max - left.Heart.Max
	}
	for k, x := range left.Totals {
		if k != "distance_m" {
			diff(k, x.Value, right.Totals[k].Value)
		}
	}
	for k, x := range left.Series {
		if y, ok := right.Series[k]; ok {
			delta["average_"+k] = y.Mean - x.Mean
		}
	}
	one, two := a.recovery(), b.recovery()
	for i, name := range []string{"recovery_1min_bpm", "recovery_2min_bpm", "recovery_5min_bpm"} {
		if l, r := one.Points[i].Drop, two.Points[i].Drop; l != nil && r != nil {
			delta[name] = float64(*r - *l)
		}
	}
	return WorkoutComparison{A: left, B: right, SameType: left.Type == right.Type, Difference: delta}
}
