package main

import (
	"context"
	"encoding/json"
	"errors"
	"math"
	"slices"
	"time"
)

// Individual readings are isolated from the daily rollup. Each key includes its unit.
type Point struct {
	At    time.Time `json:"at"`
	Value *float64  `json:"value"`
}

type Interval struct {
	Start time.Time `json:"start"`
	End   time.Time `json:"end"`
	Value *float64  `json:"value"`
}

type Measurements struct {
	Scope     string                `json:"scope"`
	Checked   []string              `json:"checked"`
	Points    map[string][]Point    `json:"points,omitempty"`
	Intervals map[string][]Interval `json:"intervals,omitempty"`
}

var pointMetrics = []string{"heart_rate_bpm", "speed_m_s", "power_w", "steps_per_min", "cycling_rpm",
	"hrv_rmssd_ms", "oxygen_saturation_percent", "respiratory_rate_per_min", "vo2_max_ml_kg_min"}
var intervalMetrics = []string{"distance_m", "steps", "active_kcal", "total_kcal", "elevation_m", "floors"}

func validMeasurement(key string, v *float64) bool {
	if v == nil || math.IsNaN(*v) || *v < 0 || *v > 1e12 {
		return false
	}
	if key == "heart_rate_bpm" {
		return *v >= 1 && *v <= 300 && math.Trunc(*v) == *v
	}
	return key != "steps" || math.Trunc(*v) == *v
}

func (m *Measurements) valid(loc *time.Location, day string, captured time.Time) bool {
	if m.Scope != "workouts" && m.Scope != "all_hr" {
		return false
	}
	if len(m.Checked) == 0 || len(m.Checked) > len(pointMetrics)+len(intervalMetrics) {
		return false
	}
	checked := make(map[string]bool)
	for _, key := range m.Checked {
		if checked[key] || !(slices.Contains(pointMetrics, key) || slices.Contains(intervalMetrics, key)) {
			return false
		}
		checked[key] = true
	}
	first, err := time.ParseInLocation(time.DateOnly, day, loc)
	if err != nil {
		return false
	}
	limit := first.AddDate(0, 0, 1)
	latest := captured.Add(10 * time.Minute)
	within := func(t time.Time) bool { return !t.Before(first) && t.Before(limit) && !t.After(latest) }
	n := 0
	for key, points := range m.Points {
		if !checked[key] || !slices.Contains(pointMetrics, key) {
			return false
		}
		n += len(points)
		for _, point := range points {
			if !within(point.At) || !validMeasurement(key, point.Value) {
				return false
			}
		}
	}
	for key, records := range m.Intervals {
		if !checked[key] || !slices.Contains(intervalMetrics, key) {
			return false
		}
		n += len(records)
		for _, r := range records {
			if !within(r.Start) || !r.End.After(r.Start) || r.End.Sub(r.Start) > 7*24*time.Hour || !validMeasurement(key, r.Value) {
				return false
			}
		}
	}
	return n <= 150000
}

func seriesKey(key []byte) []byte {
	return append([]byte("measurements\x00"), key...)
}

type measuredWindow struct {
	Points    map[string][]Point
	Intervals map[string][]Interval
	Scope     map[string]string
	Checked   map[string][]string
}

// Select only encrypted blocks covering the requested timestamps. Summary queries never load them.
func (s *Store) measurements(ctx context.Context, source, zone string, start, end time.Time) (measuredWindow, error) {
	out := measuredWindow{map[string][]Point{}, map[string][]Interval{}, map[string]string{}, map[string][]string{}}
	loc, err := zoneLocation(zone)
	if err != nil || !packageName.MatchString(source) || len(source) > 200 || !end.After(start) || end.Sub(start) > 8*24*time.Hour {
		return out, errors.New("invalid measurement window")
	}
	first, last := start.In(loc).Format(time.DateOnly), end.Add(-time.Nanosecond).In(loc).Format(time.DateOnly)
	rows, err := s.db.QueryContext(ctx, `SELECT m.day,m.revision,m.body FROM measurements m
        JOIN days d USING(source,zone,day,revision) WHERE m.source=? AND m.zone=? AND m.day BETWEEN ? AND ? ORDER BY m.day`, source, zone, first, last)
	if err != nil {
		return out, err
	}
	defer rows.Close()
	for rows.Next() {
		var day string
		var revision int64
		var body []byte
		if err := rows.Scan(&day, &revision, &body); err != nil {
			return out, err
		}
		n := s.seal.NonceSize()
		if len(body) < n+s.seal.Overhead() {
			return out, errors.New("invalid measurement block")
		}
		raw, err := s.seal.Open(nil, body[:n], body[n:], seriesKey(rowKey(source, zone, day, revision)))
		if err != nil {
			return out, errors.New("measurement authentication failed")
		}
		var detail Measurements
		if json.Unmarshal(raw, &detail) != nil {
			return out, errors.New("invalid measurement block")
		}
		out.Scope[day] = detail.Scope
		out.Checked[day] = detail.Checked
		for k, points := range detail.Points {
			for _, point := range points {
				if !point.At.Before(start) && point.At.Before(end) {
					point.At = point.At.In(loc)
					out.Points[k] = append(out.Points[k], point)
				}
			}
		}
		for k, records := range detail.Intervals {
			for _, v := range records {
				if !v.Start.Before(start) && v.Start.Before(end) {
					v.Start = v.Start.In(loc)
					v.End = v.End.In(loc)
					out.Intervals[k] = append(out.Intervals[k], v)
				}
			}
		}
	}
	if err := rows.Err(); err != nil {
		return out, err
	}
	for _, points := range out.Points {
		slices.SortStableFunc(points, func(a, b Point) int { return a.At.Compare(b.At) })
	}
	for _, records := range out.Intervals {
		slices.SortStableFunc(records, func(a, b Interval) int { return a.Start.Compare(b.Start) })
	}
	return out, nil
}
