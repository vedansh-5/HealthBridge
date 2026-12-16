package main

import (
	"context"
	"errors"
	"slices"
	"sort"
	"time"

	"github.com/modelcontextprotocol/go-sdk/mcp"
)

// A bounded index avoids scanning months of empty dates to find sparse workouts.
// Exercise names, times and readings are returned only by the workout tools.
type WorkoutIndexEntry struct {
	Day        string `json:"day"`
	ID         string `json:"workout_id"`
	SetCount   int    `json:"set_count,omitempty"`
	HevyStatus string `json:"hevy_detail,omitempty"`
}

type Source struct {
	Source       string              `json:"source"`
	Label        string              `json:"label,omitempty"`
	Zone         string              `json:"zone"`
	FirstDay     string              `json:"first_day"`
	LastDay      string              `json:"last_day"`
	LastSync     time.Time           `json:"last_sync"`
	Observed     []string            `json:"observed"`
	Checked      []string            `json:"checked"`
	WorkoutCount int                 `json:"workout_count,omitempty"`
	ImportedSets int                 `json:"imported_set_count,omitempty"`
	Recent       []WorkoutIndexEntry `json:"recent_workouts,omitempty"`
}

type Inventory struct {
	Sources []Source `json:"sources"`
}

func (s *Store) inventory(ctx context.Context) (Inventory, error) {
	out := Inventory{Sources: []Source{}}
	index := map[[2]string]int{}
	err := s.visit(ctx, "ORDER BY source,zone,day", nil, func(d Snapshot) error {
		key := [2]string{d.Source, d.Zone}
		i, ok := index[key]
		if !ok {
			i = len(out.Sources)
			index[key] = i
			out.Sources = append(out.Sources, Source{Source: d.Source, Zone: d.Zone, FirstDay: d.Day, Observed: []string{}, Checked: []string{}})
		}
		source := &out.Sources[i]
		switch d.Source {
		case hevySource:
			source.Label = "Hevy"
		case zeppSource:
			source.Label = "Zepp"
		}
		source.LastDay = d.Day
		if sessions := d.Metrics["workouts"].Sessions; len(sessions) > 0 {
			// Rows arrive in local calendar order. Keep a fixed number of references
			// while reporting counts for the entire synced history of this source.
			loc, err := zoneLocation(d.Zone)
			if err != nil {
				return err
			}
			for _, w := range identifyWorkouts(d, loc) {
				source.WorkoutCount++
				source.ImportedSets += w.SetCount
				entry := WorkoutIndexEntry{Day: d.Day, ID: w.ID, SetCount: w.SetCount}
				if w.Hevy != nil {
					entry.HevyStatus = w.Hevy.Status
				}
				source.Recent = append(source.Recent, entry)
				if len(source.Recent) > 12 {
					source.Recent = source.Recent[1:]
				}
			}
		}
		if d.CapturedAt.After(source.LastSync) {
			source.LastSync = d.CapturedAt
		}
		for k := range d.Metrics {
			if !slices.Contains(source.Observed, k) {
				source.Observed = append(source.Observed, k)
			}
		}
		for _, k := range d.Checked {
			if !slices.Contains(source.Checked, k) {
				source.Checked = append(source.Checked, k)
			}
		}
		return nil
	})
	for i := range out.Sources {
		slices.Reverse(out.Sources[i].Recent)
		sort.Strings(out.Sources[i].Observed)
		sort.Strings(out.Sources[i].Checked)
	}
	return out, err
}

type Range struct {
	Source  string `json:"source" jsonschema:"Exact source package from list_metrics."`
	Zone    string `json:"zone" jsonschema:"Exact reporting time zone from list_metrics."`
	Metric  string `json:"metric" jsonschema:"One metric key from list_metrics. Numeric units appear in the key."`
	From    string `json:"from" jsonschema:"First calendar date, YYYY-MM-DD, inclusive."`
	Through string `json:"through" jsonschema:"Last calendar date, YYYY-MM-DD, inclusive."`
}

type Day struct {
	Day        string     `json:"day"`
	Status     string     `json:"status"`
	CapturedAt *time.Time `json:"captured_at,omitempty"`
	Value      *Reading   `json:"value,omitempty"`
}

type Days struct {
	Source string `json:"source"`
	Zone   string `json:"zone"`
	Metric string `json:"metric"`
	Days   []Day  `json:"days"`
}

func dateWindow(source, zone, from, through string, maxDays int) (time.Time, time.Time, *time.Location, error) {
	start, err := time.Parse(time.DateOnly, from)
	end, errEnd := time.Parse(time.DateOnly, through)
	loc, errZone := zoneLocation(zone)
	if err != nil || errEnd != nil || end.Before(start) || end.Sub(start) >= time.Duration(maxDays)*24*time.Hour {
		return start, end, nil, errors.New("invalid date range or too many days")
	}
	if len(source) > 200 || !packageName.MatchString(source) || errZone != nil {
		return start, end, nil, errors.New("invalid source or time zone, see list_metrics")
	}
	return start, end, loc, nil
}

func (s *Store) days(ctx context.Context, q Range, maxDays int) (Days, error) {
	var out Days
	start, end, _, err := dateWindow(q.Source, q.Zone, q.From, q.Through, maxDays)
	if err != nil {
		return out, err
	}
	if metricKinds[q.Metric] == "" {
		return out, errors.New("unknown metric, see list_metrics")
	}
	out = Days{Source: q.Source, Zone: q.Zone, Metric: q.Metric}
	for d := start; !d.After(end); d = d.AddDate(0, 0, 1) {
		out.Days = append(out.Days, Day{Day: d.Format(time.DateOnly), Status: "not_synced"})
	}
	err = s.visit(ctx, "WHERE source=? AND zone=? AND day BETWEEN ? AND ? ORDER BY day", []any{q.Source, q.Zone, q.From, q.Through}, func(d Snapshot) error {
		date, err := time.Parse(time.DateOnly, d.Day)
		if err != nil {
			return err
		}
		day := &out.Days[int(date.Sub(start)/(24*time.Hour))]
		day.CapturedAt = &d.CapturedAt
		day.Status = "not_checked"
		if slices.Contains(d.Checked, q.Metric) {
			day.Status = "no_records"
		}
		if val, ok := d.Metrics[q.Metric]; ok {
			if q.Metric == "workouts" {
				for i, v := range val.Sessions {
					val.Sessions[i] = workoutPreview(v)
				}
			}
			day.Value = &val
			day.Status = "observed"
		}
		return nil
	})
	return out, err
}

type ComparisonInput struct {
	Source   string `json:"source" jsonschema:"Exact source package from list_metrics."`
	Zone     string `json:"zone" jsonschema:"Reporting time zone from list_metrics."`
	Metric   string `json:"metric" jsonschema:"Metric key for both periods."`
	FromA    string `json:"from_a" jsonschema:"Period A first date, YYYY-MM-DD, inclusive."`
	ThroughA string `json:"through_a" jsonschema:"Period A last date, inclusive."`
	FromB    string `json:"from_b" jsonschema:"Period B first date, inclusive."`
	ThroughB string `json:"through_b" jsonschema:"Period B last date, inclusive."`
}

type Period struct {
	From               string             `json:"from"`
	Through            string             `json:"through"`
	Coverage           map[string]int     `json:"days_by_status"`
	PartialDays        int                `json:"partial_days"`
	Total              *float64           `json:"total,omitempty"`
	MeanPerObservedDay *float64           `json:"mean_per_observed_day,omitempty"`
	SampleStats        *Stats             `json:"sample_stats,omitempty"`
	Sessions           int                `json:"session_count,omitempty"`
	SessionSeconds     float64            `json:"session_elapsed_seconds,omitempty"`
	StageSeconds       map[string]float64 `json:"reported_stage_seconds,omitempty"`
}

func (s *Store) period(ctx context.Context, q Range) (Period, error) {
	out := Period{From: q.From, Through: q.Through, Coverage: map[string]int{}}
	days, err := s.days(ctx, q, 366)
	if err != nil {
		return out, err
	}
	loc, _ := zoneLocation(q.Zone)
	for _, d := range days.Days {
		out.Coverage[d.Status]++
		if d.CapturedAt != nil && d.CapturedAt.In(loc).Format(time.DateOnly) == d.Day {
			out.PartialDays++
		}
		if d.Value == nil {
			continue
		}
		if v := d.Value.Total; v != nil {
			if out.Total == nil {
				out.Total = new(float64)
			}
			*out.Total += *v
		}
		if v := d.Value.Stats; v != nil {
			if out.SampleStats == nil {
				first := *v
				out.SampleStats = &first
			} else {
				stats := out.SampleStats
				count := stats.Count + v.Count
				stats.Mean += (v.Mean - stats.Mean) * float64(v.Count) / float64(count)
				stats.Count = count
				stats.Min = min(stats.Min, v.Min)
				stats.Max = max(stats.Max, v.Max)
			}
		}
		for _, v := range d.Value.Sessions {
			out.Sessions++
			out.SessionSeconds += v.End.Sub(v.Start).Seconds()
			for stage, ms := range v.StagesMS {
				if out.StageSeconds == nil {
					out.StageSeconds = map[string]float64{}
				}
				out.StageSeconds[stage] += float64(ms) / 1000
			}
		}
	}
	if out.Total != nil {
		avg := *out.Total / float64(out.Coverage["observed"])
		out.MeanPerObservedDay = &avg
	}
	return out, nil
}

type Comparison struct {
	Metric string `json:"metric"`
	Source string `json:"source"`
	Zone   string `json:"zone"`
	A      Period `json:"a"`
	B      Period `json:"b"`
}

func readTool(name, title, description string) *mcp.Tool {
	no := false
	return &mcp.Tool{Name: name, Title: title, Description: description, Annotations: &mcp.ToolAnnotations{
		Title: title, ReadOnlyHint: true, DestructiveHint: &no, IdempotentHint: true, OpenWorldHint: &no,
	}}
}

const serverVersion = "0.9.0"

func newMCP(s *Store) *mcp.Server {
	server := mcp.NewServer(&mcp.Implementation{Name: "healthbridge", Version: serverVersion}, nil)
	mcp.AddTool(server, readTool("list_metrics", "Available health metrics", "List source packages, reporting zones, coverage, checked and observed metrics, per-source workout and imported set counts, and up to 12 recent workout IDs per source. Use get_workout_details for Hevy sets. Counts can overlap between sources."),
		func(ctx context.Context, _ *mcp.CallToolRequest, _ struct{}) (*mcp.CallToolResult, Inventory, error) {
			out, err := s.inventory(ctx)
			return nil, out, err
		})
	mcp.AddTool(server, readTool("read_daily_metric", "Daily health measurements", "Read up to 31 calendar days for one source and metric. Days carry coverage and capture time. Sessions belong to their start date. Sleep stage durations are milliseconds; session elapsed time can include wakefulness."),
		func(ctx context.Context, _ *mcp.CallToolRequest, in Range) (*mcp.CallToolResult, Days, error) {
			out, err := s.days(ctx, in, 31)
			return nil, out, err
		})
	mcp.AddTool(server, readTool("compare_periods", "Compare two periods", "Compare two periods of up to 366 days each for one metric and source. Counts show missing and partial coverage. Sample means are count-weighted; daily averages of totals use observed days."),
		func(ctx context.Context, _ *mcp.CallToolRequest, in ComparisonInput) (*mcp.CallToolResult, Comparison, error) {
			out := Comparison{Metric: in.Metric, Source: in.Source, Zone: in.Zone}
			var err error
			out.A, err = s.period(ctx, Range{in.Source, in.Zone, in.Metric, in.FromA, in.ThroughA})
			if err != nil {
				return nil, out, err
			}
			out.B, err = s.period(ctx, Range{in.Source, in.Zone, in.Metric, in.FromB, in.ThroughB})
			return nil, out, err
		})
	addReportTools(server, s)
	addWorkoutTools(server, s)
	return server
}
