package main

import (
	"context"
	"crypto/aes"
	"crypto/cipher"
	"crypto/rand"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"regexp"
	"slices"
	"strings"
	"time"

	_ "modernc.org/sqlite"
)

// Keys include the unit and stay stable across the phone and the query tools.
var metricKinds = func() map[string]string {
	kinds := make(map[string]string)
	for kind, keys := range map[string]string{
		"total":    "steps distance_m floors elevation_m active_kcal total_kcal nutrition_kcal protein_g carbohydrate_g fat_g",
		"stats":    "heart_rate_bpm resting_heart_rate_bpm hrv_rmssd_ms weight_kg height_m body_fat_percent lean_mass_kg bone_mass_kg body_water_kg oxygen_saturation_percent respiratory_rate_per_min vo2_max_ml_kg_min body_temperature_c systolic_mmhg diastolic_mmhg basal_kcal_per_day speed_m_s power_w blood_glucose_mmol_l",
		"sessions": "sleep workouts",
	} {
		for _, key := range strings.Fields(keys) {
			kinds[key] = kind
		}
	}
	return kinds
}()

type Stats struct {
	Count int64   `json:"count"`
	Min   float64 `json:"min"`
	Mean  float64 `json:"mean"`
	Max   float64 `json:"max"`
}

type Session struct {
	// Populated only when reading an authenticated Hevy export. Keep sets out of daily payloads.
	sets            []HevySet
	Start           time.Time        `json:"start"`
	End             time.Time        `json:"end"`
	Type            string           `json:"type"`
	RPE             *float64         `json:"rpe,omitempty"`
	StagesMS        map[string]int64 `json:"stages_ms,omitempty"`
	Segments        []ExercisePart   `json:"segments,omitempty"`
	LapCount        int              `json:"lap_count,omitempty"`
	Laps            []Lap            `json:"laps,omitempty"`
	OmittedSegments int              `json:"omitted_segments,omitempty"`
}

type ExercisePart struct {
	Type        string     `json:"type"`
	DurationMS  int64      `json:"duration_ms"`
	Repetitions int        `json:"repetitions,omitempty"`
	SetIndex    *int       `json:"set_index,omitempty"`
	Weight      *float64   `json:"weight_kg,omitempty"`
	RPE         *float64   `json:"rpe,omitempty"`
	Start       *time.Time `json:"start,omitempty"`
	End         *time.Time `json:"end,omitempty"`
}

type Lap struct {
	Start  time.Time `json:"start"`
	End    time.Time `json:"end"`
	Length *float64  `json:"length_m,omitempty"`
}

type Reading struct {
	Total    *float64  `json:"total,omitempty"`
	Stats    *Stats    `json:"stats,omitempty"`
	Sessions []Session `json:"sessions,omitempty"`
}

type Snapshot struct {
	Version    int                `json:"version"`
	Source     string             `json:"source"`
	Zone       string             `json:"zone"`
	Day        string             `json:"day"`
	CapturedAt time.Time          `json:"captured_at"`
	Checked    []string           `json:"checked"`
	Metrics    map[string]Reading `json:"metrics"`
	Detail     *Measurements      `json:"measurements,omitempty"`
	HevyExport []HevyWorkout      `json:"hevy_export,omitempty"`
}

var packageName = regexp.MustCompile(`^[A-Za-z0-9_]+(\.[A-Za-z0-9_]+)+$`)
var sessionType = regexp.MustCompile(`^[a-z0-9_]{1,80}$`)
var stageNames = strings.Fields("unknown awake sleeping out_of_bed light deep rem awake_in_bed")

func zoneLocation(zone string) (*time.Location, error) {
	if zone == "" || zone == "Local" || len(zone) > 80 {
		return nil, errors.New("invalid time zone")
	}
	return time.LoadLocation(zone)
}

func (s Snapshot) valid(now time.Time) bool {
	loc, err := zoneLocation(s.Zone)
	if err != nil || len(s.Source) > 200 || !packageName.MatchString(s.Source) {
		return false
	}
	day, err := time.Parse(time.DateOnly, s.Day)
	if err != nil || day.Format(time.DateOnly) != s.Day || s.Version != 1 || len(s.Checked) == 0 ||
		len(s.Checked) > len(metricKinds) || s.Metrics == nil || s.CapturedAt.IsZero() ||
		s.CapturedAt.After(now.Add(10*time.Minute)) || s.Day > s.CapturedAt.In(loc).Format(time.DateOnly) {
		return false
	}
	seen := map[string]bool{}
	for _, key := range s.Checked {
		if metricKinds[key] == "" || seen[key] {
			return false
		}
		seen[key] = true
	}
	for key, value := range s.Metrics {
		if !seen[key] || !value.valid(key, loc, s.Day) {
			return false
		}
	}
	if s.HevyExport != nil {
		return s.validExport(loc)
	}
	return s.Detail == nil || s.Detail.valid(loc, s.Day, s.CapturedAt)
}

func (r Reading) valid(key string, loc *time.Location, day string) bool {
	switch metricKinds[key] {
	case "total":
		return r.Total != nil && *r.Total >= 0 && r.Stats == nil && r.Sessions == nil
	case "stats":
		v := r.Stats
		return v != nil && v.Count > 0 && v.Count <= 100_000_000 && v.Min <= v.Mean && v.Mean <= v.Max && r.Total == nil && r.Sessions == nil
	case "sessions":
		if r.Total != nil || r.Stats != nil || len(r.Sessions) == 0 || len(r.Sessions) > 1000 {
			return false
		}
		for _, v := range r.Sessions {
			if v.RPE != nil && (key != "workouts" || !within(v.RPE, 0, 10)) {
				return false
			}
			if !v.End.After(v.Start) || v.Start.In(loc).Format(time.DateOnly) != day || !sessionType.MatchString(v.Type) {
				return false
			}
			if key == "sleep" && (v.Type != "sleep" || len(v.Segments) > 0 || v.LapCount != 0 || v.OmittedSegments != 0) ||
				key == "workouts" && (len(v.StagesMS) != 0 || v.Type == "sleep") {
				return false
			}
			if v.LapCount < 0 || v.LapCount > 100000 || len(v.Laps) > 4096 || (len(v.Laps) > 0 && v.LapCount != len(v.Laps)) || len(v.Segments) > 4096 || v.OmittedSegments < 0 || v.OmittedSegments > 100000 {
				return false
			}
			previous := v.Start
			for _, lap := range v.Laps {
				if lap.Start.Before(previous) || !lap.End.After(lap.Start) || lap.End.After(v.End) ||
					lap.Length != nil && (*lap.Length < 0 || *lap.Length > 1_000_000) {
					return false
				}
				previous = lap.End
			}
			for _, segment := range v.Segments {
				if !within(segment.Weight, 0, 100000) || !within(segment.RPE, 0, 10) || !within(segment.SetIndex, 0, 100000) {
					return false
				}
				if !sessionType.MatchString(segment.Type) || segment.DurationMS < 0 || segment.DurationMS > v.End.Sub(v.Start).Milliseconds() || segment.Repetitions < 0 || segment.Repetitions > 100000 {
					return false
				}
				if (segment.Start == nil) != (segment.End == nil) || segment.Start != nil &&
					(segment.Start.Before(v.Start) || segment.End.After(v.End) || segment.End.Before(*segment.Start) ||
						segment.End.Sub(*segment.Start).Milliseconds() != segment.DurationMS) {
					return false
				}
			}
			remaining := v.End.Sub(v.Start).Milliseconds()
			for name, ms := range v.StagesMS {
				if !slices.Contains(stageNames, name) || ms < 0 || ms > remaining {
					return false
				}
				remaining -= ms
			}
		}
		return true
	}
	return false
}

type Store struct {
	db   *sql.DB
	seal cipher.AEAD
}

func openStore(path string, key []byte) (*Store, error) {
	block, err := aes.NewCipher(key)
	if err != nil {
		return nil, err
	}
	seal, err := cipher.NewGCM(block)
	if err != nil {
		return nil, err
	}
	if err := os.MkdirAll(filepath.Dir(path), 0700); err != nil {
		return nil, err
	}
	f, err := os.OpenFile(path, os.O_CREATE|os.O_RDWR, 0600)
	if err != nil {
		return nil, err
	}
	if err = f.Chmod(0600); err != nil {
		f.Close()
		return nil, err
	}
	if err = f.Close(); err != nil {
		return nil, err
	}
	db, err := sql.Open("sqlite", path)
	if err != nil {
		return nil, err
	}
	db.SetMaxOpenConns(1)
	_, err = db.Exec(`CREATE TABLE IF NOT EXISTS days (
		source TEXT NOT NULL, zone TEXT NOT NULL, day TEXT NOT NULL,
		revision INTEGER NOT NULL, body BLOB NOT NULL, PRIMARY KEY(source, zone, day)
	);
	CREATE TABLE IF NOT EXISTS measurements (
		source TEXT NOT NULL, zone TEXT NOT NULL, day TEXT NOT NULL,
		revision INTEGER NOT NULL, body BLOB NOT NULL, PRIMARY KEY(source, zone, day)
	)`)
	if err != nil {
		db.Close()
		return nil, err
	}
	s := &Store{db, seal}
	// Check the key before accepting writes to an existing store.
	err = s.visit(context.Background(), "ORDER BY day LIMIT 1", nil, func(Snapshot) error { return nil })
	if err != nil {
		db.Close()
		return nil, fmt.Errorf("cannot open existing snapshots: %w", err)
	}
	return s, nil
}

func rowKey(source, zone, day string, revision int64) []byte {
	return fmt.Appendf(nil, "%s\x00%s\x00%s\x00%d", source, zone, day, revision)
}

func (s *Store) encrypt(value any, aad []byte) ([]byte, error) {
	plain, err := json.Marshal(value)
	if err != nil {
		return nil, err
	}
	nonce := make([]byte, s.seal.NonceSize())
	if _, err = rand.Read(nonce); err != nil {
		return nil, err
	}
	return s.seal.Seal(nonce, nonce, plain, aad), nil
}

func (s *Store) put(ctx context.Context, d Snapshot) error {
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	if d.Source == hevySource {
		importing := d.HevyExport != nil
		if err := s.reconcileHevy(ctx, tx, &d); err != nil {
			return err
		}
		if importing {
			return tx.Commit()
		}
	}
	measurements := d.Detail
	d.Detail = nil
	rev := d.CapturedAt.UnixMilli()
	key := rowKey(d.Source, d.Zone, d.Day, rev)
	body, err := s.encrypt(d, key)
	if err != nil {
		return err
	}
	var detail []byte
	if measurements != nil {
		detail, err = s.encrypt(measurements, seriesKey(key))
		if err != nil {
			return err
		}
	}
	result, err := tx.ExecContext(ctx, `INSERT INTO days(source,zone,day,revision,body) VALUES(?,?,?,?,?)
		ON CONFLICT(source,zone,day) DO UPDATE SET revision=excluded.revision, body=excluded.body
		WHERE excluded.revision > days.revision`, d.Source, d.Zone, d.Day, rev, body)
	if err != nil {
		return err
	}
	if n, err := result.RowsAffected(); err != nil || n == 0 {
		return err
	}
	if measurements == nil {
		_, err = tx.ExecContext(ctx, "DELETE FROM measurements WHERE source=? AND zone=? AND day=?", d.Source, d.Zone, d.Day)
	} else {
		_, err = tx.ExecContext(ctx, "INSERT OR REPLACE INTO measurements(source,zone,day,revision,body) VALUES(?,?,?,?,?)", d.Source, d.Zone, d.Day, rev, detail)
	}
	if err != nil {
		return err
	}
	return tx.Commit()
}

func (s *Store) decryptDay(body, aad []byte) (Snapshot, error) {
	var d Snapshot
	n := s.seal.NonceSize()
	if len(body) < n+s.seal.Overhead() {
		return d, errors.New("invalid snapshot")
	}
	plain, err := s.seal.Open(nil, body[:n], body[n:], aad)
	if err != nil {
		return d, err
	}
	err = json.Unmarshal(plain, &d)
	return d, err
}

// clause is a fixed SQL fragment supplied by the store's callers. All user input is bound.
func (s *Store) visit(ctx context.Context, clause string, args []any, fn func(Snapshot) error) error {
	rows, err := s.db.QueryContext(ctx, "SELECT source,zone,day,revision,body FROM days "+clause, args...)
	if err != nil {
		return err
	}
	defer rows.Close()
	for rows.Next() {
		var src, zone, day string
		var rev int64
		var body []byte
		if err := rows.Scan(&src, &zone, &day, &rev, &body); err != nil {
			return err
		}
		d, err := s.decryptDay(body, rowKey(src, zone, day, rev))
		if err != nil {
			return err
		}
		d.includeHevyHistory()
		if err := fn(d); err != nil {
			return err
		}
	}
	return rows.Err()
}
