package main

import (
	"context"
	"errors"
	"slices"
	"time"
)

type HeartSeriesInput struct {
	Source string `json:"source" jsonschema:"Exact source package from list_metrics."`
	Zone   string `json:"zone" jsonschema:"Reporting time zone from list_metrics."`
	Start  string `json:"start" jsonschema:"Inclusive RFC3339 timestamp, including UTC offset."`
	End    string `json:"end" jsonschema:"Exclusive RFC3339 timestamp, within 48 hours of start."`
	PageInput
}

type WorkoutHeartInput struct {
	WorkoutRef
	PageInput
}

type HeartSeries struct {
	HeartSource string            `json:"heart_rate_source,omitempty"`
	WorkoutID   string            `json:"workout_id,omitempty"`
	Source      string            `json:"source"`
	Zone        string            `json:"zone"`
	Start       time.Time         `json:"start"`
	End         time.Time         `json:"end_exclusive"`
	Coverage    map[string]string `json:"coverage_by_day"`
	Stats       *SampleStats      `json:"heart_rate_bpm,omitempty"`
	Method      string            `json:"method"`
	Page        SeriesPage        `json:"readings"`
}

func (data measuredWindow) coverage(key string, start, end time.Time) map[string]string {
	out := map[string]string{}
	t := time.Date(start.Year(), start.Month(), start.Day(), 0, 0, 0, 0, time.UTC)
	last := end.Add(-time.Nanosecond).In(start.Location())
	stop := time.Date(last.Year(), last.Month(), last.Day(), 0, 0, 0, 0, time.UTC)
	for !t.After(stop) {
		day := t.Format(time.DateOnly)
		switch {
		case data.Scope[day] == "":
			out[day] = "measurements_not_synced"
		case !slices.Contains(data.Checked[day], key):
			out[day] = "not_checked"
		case data.Scope[day] == "all_hr" && key == heartKey:
			out[day] = "all_available_samples_requested"
		default:
			out[day] = "workout_windows_only"
		}
		t = t.AddDate(0, 0, 1)
	}
	return out
}

func heartSeries(data measuredWindow, id, source, zone string, start, end time.Time, q PageInput) (HeartSeries, error) {
	pts := betweenPoints(data.Points[heartKey], start, end)
	page, err := pageSeries(heartKey, pts, nil, q)
	if err != nil {
		return HeartSeries{}, err
	}
	return HeartSeries{WorkoutID: id, Source: source, Zone: zone, Start: start, End: end,
		Coverage: data.coverage(heartKey, start, end), Stats: statsFor(pts), Page: page,
		Method: "Raw timestamped BPM. Summary covers the full requested interval, using one reading per unambiguous timestamp. Average is the arithmetic sample mean. No interpolation."}, nil
}
func (w workoutData) heartSeries(q PageInput) (HeartSeries, error) {
	out, err := heartSeries(w.heartWindow(), w.ID, w.Source, w.Zone, w.Start, w.End, q)
	if err != nil {
		return HeartSeries{}, err
	}
	out.HeartSource = w.heartSource()
	if w.zeppHeart != nil {
		out.Method += " Zepp samples aligned to the Hevy session by time."
	}
	return out, nil
}

func (s *Store) heartSeries(ctx context.Context, q HeartSeriesInput) (HeartSeries, error) {
	start, err := time.Parse(time.RFC3339Nano, q.Start)
	end, err2 := time.Parse(time.RFC3339Nano, q.End)
	loc, err3 := zoneLocation(q.Zone)
	if err != nil || err2 != nil || err3 != nil || !end.After(start) || end.Sub(start) > 48*time.Hour {
		return HeartSeries{}, errors.New("supply a valid time zone and a positive RFC3339 range up to 48 hours")
	}
	data, err := s.measurements(ctx, q.Source, q.Zone, start, end)
	if err != nil {
		return HeartSeries{}, err
	}
	return heartSeries(data, "", q.Source, q.Zone, start.In(loc), end.In(loc), q.PageInput)
}

type ZoneInput struct {
	WorkoutRef
	Boundaries []int `json:"cutoffs_bpm,omitempty" jsonschema:"Strictly increasing BPM thresholds. Omit for neutral 20 BPM bands. Each boundary starts a new band."`
	MaxGap     int   `json:"max_gap_seconds,omitempty" jsonschema:"Ignore intervals longer than this many seconds. Default 90, maximum 300."`
}

type HRBand struct {
	From    int     `json:"from_bpm_inclusive"`
	To      *int    `json:"to_bpm_exclusive,omitempty"`
	Count   int     `json:"samples"`
	Seconds float64 `json:"estimated_seconds"`
}
type WorkoutZones struct {
	HeartSource string   `json:"heart_rate_source,omitempty"`
	ID          string   `json:"workout_id"`
	Method      string   `json:"method"`
	Custom      bool     `json:"custom_cutoffs"`
	MaxGap      int      `json:"max_gap_seconds"`
	Bands       []HRBand `json:"bands"`
	Elapsed     float64  `json:"elapsed_seconds"`
	Covered     float64  `json:"estimated_seconds"`
	Missing     float64  `json:"unassigned_seconds"`
	Status      string   `json:"status"`
}

func (w workoutData) zones(q ZoneInput) (WorkoutZones, error) {
	custom := len(q.Boundaries) > 0
	if q.MaxGap == 0 {
		q.MaxGap = 90
	}
	if q.MaxGap < 1 || q.MaxGap > 300 || len(q.Boundaries) > 24 {
		return WorkoutZones{}, errors.New("expected 1 to 300 gap seconds and up to 24 cutoffs")
	}
	if !custom {
		for i := 20; i <= 300; i += 20 {
			q.Boundaries = append(q.Boundaries, i)
		}
	}
	bands := []HRBand{{From: 0}}
	for _, n := range q.Boundaries {
		prev := &bands[len(bands)-1]
		if n <= prev.From || n > 300 {
			return WorkoutZones{}, errors.New("cutoffs must increase from 1 to 300 BPM")
		}
		prev.To = &n
		bands = append(bands, HRBand{From: n})
	}
	points, _, _ := distinctPoints(w.points(heartKey))
	out := WorkoutZones{ID: w.ID, HeartSource: w.heartSource(), Custom: custom, MaxGap: q.MaxGap, Elapsed: w.End.Sub(w.Start).Seconds(), Bands: []HRBand{},
		Method: "Estimated from elapsed session time, including pauses. Each reading counts until the next in-session sample if the gap is within the limit. No duration before the first or beyond the last sample. Default bands are descriptive, not personal training zones."}
	for i, p := range points {
		idx, exact := slices.BinarySearch(q.Boundaries, int(*p.Value))
		if exact {
			idx++
		}
		bands[idx].Count++
		if i+1 == len(points) {
			break
		}
		gap := points[i+1].At.Sub(p.At).Seconds()
		if gap <= float64(q.MaxGap) {
			bands[idx].Seconds += gap
			out.Covered += gap
		}
	}
	out.Missing = max(0, out.Elapsed-out.Covered)
	out.Status = "estimated"
	if len(points) == 0 {
		out.Status = "no_samples"
	} else if out.Covered == 0 {
		out.Status = "insufficient_intervals"
	}
	for _, band := range bands {
		if (custom && len(points) > 0) || band.Count > 0 {
			out.Bands = append(out.Bands, band)
		}
	}
	return out, nil
}

type RecoveryReading struct {
	At     time.Time `json:"at"`
	BPM    int       `json:"bpm"`
	Offset float64   `json:"offset_from_target_seconds"`
}

type RecoveryPoint struct {
	Minutes int              `json:"minutes"`
	Target  time.Time        `json:"target"`
	Status  string           `json:"status"`
	Reading *RecoveryReading `json:"reading,omitempty"`
	Drop    *int             `json:"drop_bpm,omitempty"`
}
type ExerciseRecovery struct {
	HeartSource string           `json:"heart_rate_source,omitempty"`
	ID          string           `json:"workout_id"`
	End         time.Time        `json:"end"`
	Baseline    *RecoveryReading `json:"end_reading,omitempty"`
	Points      []RecoveryPoint  `json:"recovery"`
	Method      string           `json:"method"`
}

func (w workoutData) recovery() ExerciseRecovery {
	out := ExerciseRecovery{ID: w.ID, HeartSource: w.heartSource(), End: w.End,
		Method: "End BPM is the last reading in the final 30 seconds through session end. Drop is end minus the nearest measured BPM within 30 seconds of the target. Offsets show timing error. No interpolation or interpretation."}
	points, _, _ := distinctPoints(w.heartWindow().Points[heartKey])
	for _, p := range points {
		if p.At.After(w.End) {
			break
		}
		if w.End.Sub(p.At) <= 30*time.Second {
			out.Baseline = &RecoveryReading{p.At, int(*p.Value), p.At.Sub(w.End).Seconds()}
		}
	}
	var used time.Time
	for _, minute := range []int{1, 2, 5} {
		target := w.End.Add(time.Duration(minute) * time.Minute)
		item := RecoveryPoint{Minutes: minute, Target: target, Status: "no_reading_within_tolerance"}
		if w.NextStart != nil && !target.Before(*w.NextStart) {
			item.Status = "another_workout_started"
		} else {
			nearest := 30 * time.Second
			for _, p := range points {
				if !p.At.After(w.End) || p.At.Equal(used) {
					continue
				}
				if w.NextStart != nil && !p.At.Before(*w.NextStart) {
					break
				}
				dt := p.At.Sub(target)
				if dt.Abs() > nearest || dt.Abs() == nearest && item.Reading != nil {
					continue
				}
				nearest = dt.Abs()
				item.Reading = &RecoveryReading{p.At, int(*p.Value), dt.Seconds()}
			}
			if item.Reading != nil {
				used = item.Reading.At
				if out.Baseline == nil {
					item.Status = "no_end_reading"
				} else {
					item.Status = "observed"
					change := out.Baseline.BPM - item.Reading.BPM
					item.Drop = &change
				}
			}
		}
		out.Points = append(out.Points, item)
	}
	return out
}
