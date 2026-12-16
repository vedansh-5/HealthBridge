package main

import (
	"context"
	"database/sql"
	"errors"
	"slices"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"
)

// A CSV set has no individual timestamp. Keep it distinct from a timed exercise segment.
type HevySet struct {
	Exercise string   `json:"exercise"`
	Index    *int     `json:"set_index"`
	Type     string   `json:"set_type"`
	Superset *int     `json:"superset_id,omitempty"`
	Weight   *float64 `json:"weight_kg,omitempty"`
	Reps     *int     `json:"repetitions,omitempty"`
	Distance *float64 `json:"distance_m,omitempty"`
	Seconds  *float64 `json:"duration_seconds,omitempty"`
	RPE      *float64 `json:"rpe,omitempty"`
}

type HevyWorkout struct {
	Start      time.Time  `json:"start"`
	End        time.Time  `json:"end"`
	Sets       []HevySet  `json:"sets"`
	ImportedAt *time.Time `json:"imported_at,omitempty"`
}

func within[T int | float64](p *T, low, high T) bool {
	return p == nil || *p >= low && *p <= high
}

func (v HevySet) valid() bool {
	return strings.TrimSpace(v.Exercise) != "" && utf8.RuneCountInString(v.Exercise) <= 160 &&
		strings.IndexFunc(v.Exercise, unicode.IsControl) < 0 &&
		v.Index != nil && within(v.Index, 0, 100000) && len(v.Type) <= 32 && sessionType.MatchString(v.Type) &&
		within(v.Superset, 0, 100000) && within(v.Reps, 0, 100000) &&
		within(v.Weight, -1e5, 1e5) && within(v.Distance, 0, 2e10) &&
		within(v.Seconds, 0, 604800) && within(v.RPE, 0, 10)
}

func (d Snapshot) validExport(loc *time.Location) bool {
	if d.Source != hevySource || len(d.Checked) != 1 || d.Checked[0] != "workouts" ||
		len(d.Metrics) != 0 || d.Detail != nil || len(d.HevyExport) == 0 || len(d.HevyExport) > 1000 {
		return false
	}
	seen := map[time.Time]bool{}
	for _, e := range d.HevyExport {
		if e.ImportedAt != nil || e.Start.IsZero() || e.Start.In(loc).Format(time.DateOnly) != d.Day ||
			!e.End.After(e.Start) || e.End.Sub(e.Start) > 7*24*time.Hour ||
			e.End.After(d.CapturedAt.Add(10*time.Minute)) || len(e.Sets) == 0 || len(e.Sets) > 4096 ||
			seen[e.Start.UTC()] {
			return false
		}
		seen[e.Start.UTC()] = true
		for _, set := range e.Sets {
			if !set.valid() {
				return false
			}
		}
	}
	return true
}

// Both writers share one encrypted day. The SQL revision belongs to Health Connect,
// so importing a CSV cannot invalidate a matching measurement block or advance its cursor.
func (s *Store) reconcileHevy(ctx context.Context, tx *sql.Tx, d *Snapshot) error {
	var revision int64
	var body []byte
	err := tx.QueryRowContext(ctx, "SELECT revision,body FROM days WHERE source=? AND zone=? AND day=?",
		d.Source, d.Zone, d.Day).Scan(&revision, &body)
	var old Snapshot
	switch {
	case errors.Is(err, sql.ErrNoRows):
		if d.HevyExport == nil {
			return nil
		}
		old = *d
		old.HevyExport = nil
	case err != nil:
		return err
	default:
		old, err = s.decryptDay(body, rowKey(d.Source, d.Zone, d.Day, revision))
		if err != nil {
			return err
		}
	}
	if d.HevyExport == nil {
		d.HevyExport = old.HevyExport
		return nil
	}
	// A repeat export updates the same start time. A partial file never clears other workouts.
	index := make(map[time.Time]int)
	for i, row := range old.HevyExport {
		index[row.Start.UTC()] = i
	}
	for _, row := range d.HevyExport {
		row.ImportedAt = &d.CapturedAt
		if i, exists := index[row.Start.UTC()]; exists {
			if t := old.HevyExport[i].ImportedAt; t == nil || !t.After(d.CapturedAt) {
				old.HevyExport[i] = row
			}
		} else {
			old.HevyExport = append(old.HevyExport, row)
		}
	}
	if len(old.HevyExport) > 1000 {
		return errors.New("too many workouts in one day")
	}
	if d.CapturedAt.After(old.CapturedAt) {
		old.CapturedAt = d.CapturedAt
	}
	encrypted, err := s.encrypt(old, rowKey(d.Source, d.Zone, d.Day, revision))
	if err != nil {
		return err
	}
	if len(encrypted) > 2*maxDayBytes {
		return errors.New("combined day too large")
	}
	_, err = tx.ExecContext(ctx, `INSERT INTO days(source,zone,day,revision,body) VALUES(?,?,?,?,?)
        ON CONFLICT(source,zone,day) DO UPDATE SET body=excluded.body`, d.Source, d.Zone, d.Day, revision, encrypted)
	return err
}

// Join only a unique session with matching endpoints at the precision of the export.
// A watch session recorded by a different app stays a separate source.
func (d *Snapshot) includeHevyHistory() {
	if d.Source != hevySource || len(d.HevyExport) == 0 {
		return
	}
	reading := d.Metrics["workouts"]
	native := reading.Sessions
	var extra []Session
	for _, row := range d.HevyExport {
		var match *Session
		for i := range native {
			v := &native[i]
			minute := v.Start.Truncate(time.Minute).Equal(row.Start) && v.End.Truncate(time.Minute).Equal(row.End)
			second := v.Start.Truncate(time.Second).Equal(row.Start) && v.End.Truncate(time.Second).Equal(row.End)
			exact := v.Start.Equal(row.Start) && v.End.Equal(row.End)
			if !minute && !second && !exact {
				continue
			}
			if match != nil {
				match = nil
				break
			}
			match = v
		}
		if match == nil || len(match.sets) > 0 {
			extra = append(extra, Session{Start: row.Start, End: row.End, Type: "hevy_workout", sets: row.Sets})
		} else {
			match.sets = row.Sets
		}
		if row.ImportedAt != nil && row.ImportedAt.After(d.CapturedAt) {
			d.CapturedAt = *row.ImportedAt
		}
	}
	reading.Sessions = append(native, extra...)
	slices.SortStableFunc(reading.Sessions, func(a, b Session) int { return a.Start.Compare(b.Start) })
	d.Metrics["workouts"] = reading
	d.HevyExport = nil
}
