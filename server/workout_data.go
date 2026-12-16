package main

import (
	"context"
	"crypto/sha256"
	"errors"
	"fmt"
	"regexp"
	"slices"
	"time"
)

const heartKey = "heart_rate_bpm"
const maxSeriesPage = 250
const hevySource = "com.hevy"
const zeppSource = "com.huami.watch.hmwatchmanager"

type WorkoutRef struct {
	ID string `json:"workout_id" jsonschema:"Copy the workout_id from list_workouts or list_metrics recent_workouts."`
}

type workoutData struct {
	ID           string
	Source, Zone string
	Session
	Data measuredWindow
	// An optional time-aligned view. Never copy watch calories, distances or sessions.
	zeppHeart    *measuredWindow
	ZeppOverlaps []string
	NextStart    *time.Time
	Overlapping  bool
}

var workoutIDPattern = regexp.MustCompile(`^([0-9]{4}-[0-9]{2}-[0-9]{2})_[a-f0-9]{24}$`)

// Stable across backfills, timezone representations, and unrelated sessions being added.
func identifyWorkouts(d Snapshot, loc *time.Location) []Workout {
	items := make([]Workout, 0, len(d.Metrics["workouts"].Sessions))
	duplicates := map[string]int{}
	for _, v := range d.Metrics["workouts"].Sessions {
		raw := fmt.Sprintf("%s\x00%s\x00%s\x00%s\x00%s", d.Source, d.Zone, v.Start.UTC().Format(time.RFC3339Nano), v.End.UTC().Format(time.RFC3339Nano), v.Type)
		sum := sha256.Sum256([]byte(fmt.Sprintf("%s\x00%d", raw, duplicates[raw])))
		duplicates[raw]++
		v.Start, v.End = v.Start.In(loc), v.End.In(loc)
		for i, lap := range v.Laps {
			v.Laps[i].Start = lap.Start.In(loc)
			v.Laps[i].End = lap.End.In(loc)
		}
		for i, part := range v.Segments {
			if part.Start != nil && part.End != nil {
				from, through := part.Start.In(loc), part.End.In(loc)
				v.Segments[i].Start = &from
				v.Segments[i].End = &through
			}
		}
		items = append(items, Workout{ID: fmt.Sprintf("%s_%x", d.Day, sum[:12]), Session: v, Seconds: v.End.Sub(v.Start).Seconds(),
			SetCount: len(v.sets), Hevy: v.hevyCoverage(d.Source)})
	}
	slices.SortStableFunc(items, func(a, b Workout) int { return a.Start.Compare(b.Start) })
	return items
}

func workoutPreview(v Session) Session {
	v.Laps = nil
	if len(v.Segments) > 24 {
		v.OmittedSegments += len(v.Segments) - 24
		v.Segments = v.Segments[:24]
	}
	return v
}

func (s *Store) workout(ctx context.Context, id string) (workoutData, error) {
	var result workoutData
	parts := workoutIDPattern.FindStringSubmatch(id)
	if parts == nil {
		return result, errors.New("invalid workout_id, use list_workouts")
	}
	err := s.visit(ctx, "WHERE day=?", []any{parts[1]}, func(day Snapshot) error {
		loc, err := zoneLocation(day.Zone)
		if err != nil {
			return err
		}
		for _, v := range identifyWorkouts(day, loc) {
			if v.ID == id {
				result = workoutData{ID: id, Source: day.Source, Zone: day.Zone, Session: v.Session}
				break
			}
		}
		return nil
	})
	if err != nil {
		return result, err
	}
	if result.ID == "" {
		return result, errors.New("workout not found, refresh list_workouts")
	}
	// Read past midnight when the session or recovery window crosses a local date boundary.
	until := result.End.Add(6*time.Minute + time.Nanosecond)
	result.Data, err = s.measurements(ctx, result.Source, result.Zone, result.Start, until)
	if err != nil {
		return result, err
	}
	second := result.Source
	if result.Source == hevySource {
		second = zeppSource
		if len(result.Data.Points[heartKey]) == 0 {
			watch, err := s.measurements(ctx, zeppSource, result.Zone, result.Start, until)
			if err != nil {
				return result, err
			}
			if len(betweenPoints(watch.Points[heartKey], result.Start, result.End)) > 0 {
				result.zeppHeart = &watch
			}
		}
	}
	loc := result.Start.Location()
	err = s.visit(ctx, "WHERE source IN (?,?) AND zone=? AND day BETWEEN ? AND ?", []any{result.Source, second, result.Zone,
		result.Start.AddDate(0, 0, -1).Format(time.DateOnly), until.In(loc).Format(time.DateOnly)}, func(day Snapshot) error {
		for _, v := range identifyWorkouts(day, loc) {
			if v.ID == id || !v.End.After(result.Start) || !v.Start.Before(until) {
				continue
			}
			if day.Source != result.Source {
				if v.Start.Before(result.End) {
					result.ZeppOverlaps = append(result.ZeppOverlaps, v.ID)
				}
				if result.zeppHeart == nil {
					continue
				}
			} else if v.Start.Before(result.End) {
				result.Overlapping = true
			}
			if v.End.After(result.End) && (result.NextStart == nil || v.Start.Before(*result.NextStart)) {
				t := v.Start
				result.NextStart = &t
			}
		}
		return nil
	})
	return result, err
}

func betweenPoints(points []Point, start, end time.Time) []Point {
	a, _ := slices.BinarySearchFunc(points, start, func(p Point, t time.Time) int { return p.At.Compare(t) })
	b, _ := slices.BinarySearchFunc(points, end, func(p Point, t time.Time) int { return p.At.Compare(t) })
	return points[a:b]
}

func (w workoutData) points(key string) []Point {
	if key == heartKey && w.zeppHeart != nil {
		return betweenPoints(w.zeppHeart.Points[key], w.Start, w.End)
	}
	return betweenPoints(w.Data.Points[key], w.Start, w.End)
}

func (w workoutData) heartWindow() measuredWindow {
	if w.zeppHeart != nil {
		return *w.zeppHeart
	}
	return w.Data
}

func (w workoutData) heartSource() string {
	if w.zeppHeart != nil {
		return zeppSource
	}
	if len(w.Data.Points[heartKey]) > 0 {
		return w.Source
	}
	return ""
}

func (w workoutData) intervals(key string) []Interval {
	return withinIntervals(w.Data.Intervals[key], w.Start, w.End)
}

func withinIntervals(values []Interval, start, end time.Time) []Interval {
	var owned []Interval
	for _, v := range values {
		// Never allocate a fraction of an overlapping record or use a whole calendar day.
		if v.Start.Before(start) || v.End.After(end) {
			continue
		}
		if v.Start.Hour() == 0 && v.Start.Minute() == 0 && v.Start.Second() == 0 && v.Start.Nanosecond() == 0 && !v.End.Before(v.Start.AddDate(0, 0, 1)) {
			continue
		}
		owned = append(owned, v)
	}
	return owned
}

type SampleStats struct {
	Samples    int       `json:"sample_count"`
	First      time.Time `json:"first_sample"`
	Last       time.Time `json:"last_sample"`
	Min        float64   `json:"min"`
	Mean       float64   `json:"average"`
	Max        float64   `json:"max"`
	LargestGap float64   `json:"largest_gap_seconds"`
	Duplicate  int       `json:"duplicate_readings_excluded,omitempty"`
	Conflicts  int       `json:"ambiguous_timestamps_excluded,omitempty"`
}

// Keep every measurement in raw pages, but give each unambiguous instant one vote in summaries.
func distinctPoints(points []Point) ([]Point, int, int) {
	out := make([]Point, 0, len(points))
	duplicates, conflicts := 0, 0
	for i := 0; i < len(points); {
		j := i + 1
		ambiguous := false
		for j < len(points) && points[i].At.Equal(points[j].At) {
			if *points[i].Value != *points[j].Value {
				ambiguous = true
			}
			j++
		}
		if ambiguous {
			conflicts++
		} else {
			duplicates += j - i - 1
			out = append(out, points[i])
		}
		i = j
	}
	return out, duplicates, conflicts
}

func statsFor(points []Point) *SampleStats {
	ordered, dups, conflicts := distinctPoints(points)
	if len(ordered) == 0 {
		return nil
	}
	f := ordered[0]
	s := SampleStats{Samples: len(ordered), First: f.At, Last: ordered[len(ordered)-1].At, Min: *f.Value, Max: *f.Value, Duplicate: dups, Conflicts: conflicts}
	for i, p := range ordered {
		x := *p.Value
		s.Mean += x
		s.Min = min(s.Min, x)
		s.Max = max(s.Max, x)
		if i > 0 {
			s.LargestGap = max(s.LargestGap, p.At.Sub(ordered[i-1].At).Seconds())
		}
	}
	s.Mean /= float64(len(ordered))
	return &s
}

type PageInput struct {
	Offset int `json:"offset,omitempty" jsonschema:"Zero based index, use next_offset to continue."`
	Limit  int `json:"limit,omitempty" jsonschema:"Number of records per page, 1 to 250. Default 100."`
}

func (q PageInput) page(n int) (int, int, *int, error) {
	if q.Limit == 0 {
		q.Limit = 100
	}
	if q.Offset < 0 || q.Offset > n || q.Limit < 1 || q.Limit > maxSeriesPage {
		return 0, 0, nil, errors.New("invalid offset or limit")
	}
	end := min(n, q.Offset+q.Limit)
	if end == n {
		return q.Offset, end, nil, nil
	}
	return q.Offset, end, &end, nil
}

type SeriesPage struct {
	Metric    string     `json:"metric"`
	Count     int        `json:"total_records"`
	Offset    int        `json:"offset"`
	Next      *int       `json:"next_offset,omitempty"`
	Samples   []Point    `json:"samples,omitempty"`
	Intervals []Interval `json:"intervals,omitempty"`
}

func pageSeries(key string, pts []Point, intervals []Interval, q PageInput) (SeriesPage, error) {
	n := len(pts) + len(intervals)
	from, to, next, err := q.page(n)
	if err != nil {
		return SeriesPage{}, err
	}
	result := SeriesPage{Metric: key, Count: n, Offset: q.Offset, Next: next}
	if len(pts) > 0 {
		result.Samples = pts[from:to]
	} else if len(intervals) > 0 {
		result.Intervals = intervals[from:to]
	}
	return result, nil
}
