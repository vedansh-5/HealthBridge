package main

import (
	"context"
	"slices"
	"time"
)

type WindowInput struct {
	Source  string `json:"source" jsonschema:"Exact package name from list_metrics."`
	Zone    string `json:"zone" jsonschema:"Reporting time zone from list_metrics."`
	From    string `json:"from" jsonschema:"First local date as YYYY-MM-DD, inclusive."`
	Through string `json:"through" jsonschema:"Last local date as YYYY-MM-DD, inclusive. Limit 31 days."`
}

// Calendar arithmetic uses UTC date labels. Only instants are converted to the source zone.
func (s *Store) calendar(ctx context.Context, source, zone string, first, last time.Time) (map[string]Snapshot, error) {
	days := make(map[string]Snapshot)
	err := s.visit(ctx, "WHERE source=? AND zone=? AND day BETWEEN ? AND ? ORDER BY day",
		[]any{source, zone, first.Format(time.DateOnly), last.Format(time.DateOnly)}, func(d Snapshot) error {
			days[d.Day] = d
			return nil
		})
	return days, err
}

func (d Snapshot) status(key string) string {
	if d.Day == "" {
		return "not_synced"
	}
	if !slices.Contains(d.Checked, key) {
		return "not_checked"
	}
	if _, exists := d.Metrics[key]; !exists {
		return "no_records"
	}
	return "observed"
}

func (d Snapshot) partial(loc *time.Location) bool {
	return d.Day != "" && d.CapturedAt.In(loc).Format(time.DateOnly) == d.Day
}

type Night struct {
	Status         string             `json:"status"`
	CompleteWindow bool               `json:"complete_window"`
	Sessions       int                `json:"sessions,omitempty"`
	FirstStart     *time.Time         `json:"first_start,omitempty"`
	LastEnd        *time.Time         `json:"last_end,omitempty"`
	Elapsed        float64            `json:"elapsed_seconds,omitempty"`
	Asleep         *float64           `json:"recorded_asleep_seconds,omitempty"`
	Stages         map[string]float64 `json:"stage_seconds,omitempty"`
	Unstaged       float64            `json:"unstaged_seconds,omitempty"`
	Overlap        bool               `json:"overlapping_sessions,omitempty"`
}

// The stored partition is the start date. Examine both candidate dates for a wake date,
// so a nap and a session crossing midnight are included exactly once.
func wakeNight(day time.Time, loc *time.Location, days map[string]Snapshot) Night {
	label := day.Format(time.DateOnly)
	out := Night{Status: "no_records", CompleteWindow: true}
	var sessions []Session
	for _, d := range []Snapshot{days[day.AddDate(0, 0, -1).Format(time.DateOnly)], days[label]} {
		switch d.status("sleep") {
		case "not_synced":
			out.Status = "not_synced"
			out.CompleteWindow = false
		case "not_checked":
			if out.Status != "not_synced" {
				out.Status = "not_checked"
			}
			out.CompleteWindow = false
		}
		if d.partial(loc) {
			out.CompleteWindow = false
		}
		for _, v := range d.Metrics["sleep"].Sessions {
			if v.End.In(loc).Format(time.DateOnly) == label {
				sessions = append(sessions, v)
			}
		}
	}
	if len(sessions) == 0 {
		return out
	}
	out.Status = "observed"
	out.Sessions = len(sessions)
	slices.SortFunc(sessions, func(a, b Session) int { return a.Start.Compare(b.Start) })
	first, last := sessions[0].Start.In(loc), sessions[0].End.In(loc)
	for _, v := range sessions[1:] {
		if v.Start.Before(last) {
			out.Overlap = true
		}
		if v.End.After(last) {
			last = v.End.In(loc)
		}
	}
	out.FirstStart, out.LastEnd = &first, &last
	// Stage totals cannot be assigned uniquely to overlapping intervals.
	if out.Overlap {
		return out
	}
	out.Stages = map[string]float64{}
	var sleepingMS int64
	for _, v := range sessions {
		out.Elapsed += v.End.Sub(v.Start).Seconds()
		remaining := v.End.Sub(v.Start).Milliseconds()
		for stage, ms := range v.StagesMS {
			out.Stages[stage] += float64(ms) / 1000
			remaining -= ms
			switch stage {
			case "deep", "light", "rem", "sleeping":
				sleepingMS += ms
			}
		}
		out.Unstaged += float64(remaining) / 1000
	}
	if sleepingMS > 0 {
		seconds := float64(sleepingMS) / 1000
		out.Asleep = &seconds
	}
	return out
}

var recoveryMetrics = []string{"resting_heart_rate_bpm", "hrv_rmssd_ms", "oxygen_saturation_percent", "respiratory_rate_per_min"}

type RecoveryDay struct {
	Day        string             `json:"day"`
	Partial    bool               `json:"partial_day"`
	CapturedAt *time.Time         `json:"captured_at,omitempty"`
	Sleep      Night              `json:"sleep"`
	Means      map[string]float64 `json:"daily_means"`
	Missing    map[string]string  `json:"missing,omitempty"`
}

type TrendMean struct {
	Days int     `json:"observed_days"`
	Mean float64 `json:"mean"`
}

type RecoveryPeriod struct {
	From         string               `json:"from"`
	Through      string               `json:"through"`
	PartialDays  int                  `json:"partial_days"`
	UnsyncedDays int                  `json:"unsynced_days"`
	Values       map[string]TrendMean `json:"means_for_complete_days"`
}

func (p *RecoveryPeriod) add(key string, value float64) {
	m := p.Values[key]
	m.Days++
	m.Mean += (value - m.Mean) / float64(m.Days)
	p.Values[key] = m
}

type Recovery struct {
	Source   string             `json:"source"`
	Zone     string             `json:"zone"`
	Days     []RecoveryDay      `json:"days"`
	Current  RecoveryPeriod     `json:"current"`
	Previous RecoveryPeriod     `json:"previous"`
	Change   map[string]float64 `json:"current_minus_previous"`
	Basis    string             `json:"basis"`
}

func (s *Store) recovery(ctx context.Context, q WindowInput) (Recovery, error) {
	start, end, loc, err := dateWindow(q.Source, q.Zone, q.From, q.Through, 31)
	if err != nil {
		return Recovery{}, err
	}
	previous := start.AddDate(0, 0, -int(end.Sub(start)/(24*time.Hour))-1)
	data, err := s.calendar(ctx, q.Source, q.Zone, previous.AddDate(0, 0, -1), end)
	if err != nil {
		return Recovery{}, err
	}
	out := Recovery{Source: q.Source, Zone: q.Zone, Change: map[string]float64{},
		Basis: "Sleep uses the wake date including naps. Averages weight each complete observed day equally. Sleep trends require both start dates checked and no overlapping sessions. Recorded sleep and stage trends also require complete stage coverage. Missing measurements are omitted."}
	out.Current = RecoveryPeriod{From: q.From, Through: q.Through, Values: map[string]TrendMean{}}
	out.Previous = RecoveryPeriod{From: previous.Format(time.DateOnly), Through: start.AddDate(0, 0, -1).Format(time.DateOnly), Values: map[string]TrendMean{}}
	for date := previous; !date.After(end); date = date.AddDate(0, 0, 1) {
		key := date.Format(time.DateOnly)
		d := data[key]
		period := &out.Current
		if date.Before(start) {
			period = &out.Previous
		}
		row := RecoveryDay{Day: key, Partial: d.partial(loc), Sleep: wakeNight(date, loc, data), Means: map[string]float64{}, Missing: map[string]string{}}
		if d.Day == "" {
			period.UnsyncedDays++
		} else {
			row.CapturedAt = &d.CapturedAt
		}
		if row.Partial {
			period.PartialDays++
		}
		for _, name := range recoveryMetrics {
			if v := d.Metrics[name].Stats; v != nil {
				row.Means[name] = v.Mean
				if !row.Partial {
					period.add(name, v.Mean)
				}
			} else {
				row.Missing[name] = d.status(name)
			}
		}
		night := row.Sleep
		if night.CompleteWindow && !night.Overlap && night.Sessions > 0 {
			period.add("session_elapsed_seconds", night.Elapsed)
			if night.Asleep != nil && night.Unstaged == 0 && night.Stages["unknown"] == 0 {
				period.add("recorded_asleep_seconds", *night.Asleep)
				for stage, seconds := range night.Stages {
					period.add(stage+"_seconds", seconds)
				}
			}
		}
		if !date.Before(start) {
			out.Days = append(out.Days, row)
		}
	}
	for name, v := range out.Current.Values {
		if before, ok := out.Previous.Values[name]; ok {
			out.Change[name] = v.Mean - before.Mean
		}
	}
	return out, nil
}
