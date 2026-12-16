package main

import (
	"context"
	"errors"
	"slices"
	"time"

	"github.com/modelcontextprotocol/go-sdk/mcp"
)

type OverviewInput struct {
	Source string `json:"source" jsonschema:"Source package from list_metrics."`
	Zone   string `json:"zone" jsonschema:"Reporting time zone from list_metrics."`
	Day    string `json:"day" jsonschema:"Local calendar date as YYYY-MM-DD."`
}

type Overview struct {
	Source        string             `json:"source"`
	Zone          string             `json:"zone"`
	Day           string             `json:"day"`
	Synced        bool               `json:"synced"`
	Partial       bool               `json:"partial_day"`
	CapturedAt    *time.Time         `json:"captured_at,omitempty"`
	Measurements  map[string]Reading `json:"measurements"`
	NoRecords     []string           `json:"checked_without_records"`
	Sleep         Night              `json:"sleep_by_wake_date"`
	Workouts      WorkoutTotal       `json:"workouts"`
	WorkoutStatus string             `json:"workout_status"`
}

func (s *Store) overview(ctx context.Context, q OverviewInput) (Overview, error) {
	day, _, loc, err := dateWindow(q.Source, q.Zone, q.Day, q.Day, 1)
	if err != nil {
		return Overview{}, err
	}
	days, err := s.calendar(ctx, q.Source, q.Zone, day.AddDate(0, 0, -1), day)
	if err != nil {
		return Overview{}, err
	}
	d := days[q.Day]
	out := Overview{Source: q.Source, Zone: q.Zone, Day: q.Day, Synced: d.Day != "", Partial: d.partial(loc),
		Measurements: map[string]Reading{}, NoRecords: []string{}, Sleep: wakeNight(day, loc, days), WorkoutStatus: d.status("workouts")}
	if out.Synced {
		out.CapturedAt = &d.CapturedAt
	}
	for _, k := range d.Checked {
		if k == "sleep" || k == "workouts" {
			continue
		}
		if value, ok := d.Metrics[k]; ok {
			out.Measurements[k] = value
		} else {
			out.NoRecords = append(out.NoRecords, k)
		}
	}
	slices.Sort(out.NoRecords)
	for _, session := range d.Metrics["workouts"].Sessions {
		out.Workouts.include(session)
	}
	return out, nil
}

type WorkoutQuery struct {
	WindowInput
	Offset int `json:"offset,omitempty" jsonschema:"Starting session index, default 0. Copy next_offset for another page."`
}

type WorkoutTotal struct {
	Count   int     `json:"count,omitempty"`
	Seconds float64 `json:"elapsed_seconds,omitempty"`
}

func (t *WorkoutTotal) include(v Session) {
	t.Count++
	t.Seconds += v.End.Sub(v.Start).Seconds()
}

type Workout struct {
	Session
	ID       string        `json:"workout_id"`
	Seconds  float64       `json:"elapsed_seconds"`
	SetCount int           `json:"set_count,omitempty"`
	Hevy     *HevyCoverage `json:"hevy_detail,omitempty"`
}

type WorkoutList struct {
	Source      string                  `json:"source"`
	Zone        string                  `json:"zone"`
	From        string                  `json:"from"`
	Through     string                  `json:"through"`
	Coverage    map[string]string       `json:"coverage_by_day"`
	PartialDays []string                `json:"partial_days,omitempty"`
	ByType      map[string]WorkoutTotal `json:"all_sessions_by_type"`
	Sessions    []Workout               `json:"sessions"`
	NextOffset  *int                    `json:"next_offset,omitempty"`
}

func (s *Store) workouts(ctx context.Context, q WorkoutQuery) (WorkoutList, error) {
	if q.Offset < 0 || q.Offset > 31000 {
		return WorkoutList{}, errors.New("invalid session offset")
	}
	start, end, loc, err := dateWindow(q.Source, q.Zone, q.From, q.Through, 31)
	if err != nil {
		return WorkoutList{}, err
	}
	days, err := s.calendar(ctx, q.Source, q.Zone, start, end)
	if err != nil {
		return WorkoutList{}, err
	}
	out := WorkoutList{Source: q.Source, Zone: q.Zone, From: q.From, Through: q.Through,
		Coverage: map[string]string{}, ByType: map[string]WorkoutTotal{}, Sessions: []Workout{}}
	index, parts := 0, 0
	for date := start; !date.After(end); date = date.AddDate(0, 0, 1) {
		key := date.Format(time.DateOnly)
		d := days[key]
		out.Coverage[key] = d.status("workouts")
		if d.partial(loc) {
			out.PartialDays = append(out.PartialDays, key)
		}
		for _, item := range identifyWorkouts(d, loc) {
			v := workoutPreview(item.Session)
			total := out.ByType[v.Type]
			total.include(v)
			out.ByType[v.Type] = total
			if index >= q.Offset && out.NextOffset == nil {
				if len(out.Sessions) >= 25 || parts+len(v.Segments) > 256 {
					next := index
					out.NextOffset = &next
				} else {
					item.Session = v
					out.Sessions = append(out.Sessions, item)
					parts += len(v.Segments)
				}
			}
			index++
		}
	}
	return out, nil
}

func addReportTools(server *mcp.Server, s *Store) {
	mcp.AddTool(server, readTool("get_daily_overview", "Daily overview", "Read all observed metrics for one local date, including sleep by wake date and a workout summary. Check synced, partial_day and coverage before interpreting missing readings."),
		func(ctx context.Context, _ *mcp.CallToolRequest, q OverviewInput) (*mcp.CallToolResult, Overview, error) {
			out, err := s.overview(ctx, q)
			return nil, out, err
		})
	mcp.AddTool(server, readTool("get_recovery_trends", "Sleep and recovery trends", "Show sleep stages by wake date and daily resting pulse, HRV, oxygen saturation and respiratory rate over up to 31 days. Compare complete observed days with the preceding equal period. Descriptive data only, without an inferred recovery score."),
		func(ctx context.Context, _ *mcp.CallToolRequest, q WindowInput) (*mcp.CallToolResult, Recovery, error) {
			out, err := s.recovery(ctx, q)
			return nil, out, err
		})
	mcp.AddTool(server, readTool("list_workouts", "Workout sessions", "Find workout_id values by local start date, up to 31 days. Use these IDs with the workout detail, heart rate, zones, recovery and comparison tools. Includes a segment preview and lap counts. Use next_offset to continue. Type totals cover the full window."),
		func(ctx context.Context, _ *mcp.CallToolRequest, q WorkoutQuery) (*mcp.CallToolResult, WorkoutList, error) {
			out, err := s.workouts(ctx, q)
			return nil, out, err
		})
}
