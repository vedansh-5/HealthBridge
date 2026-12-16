package main

// Each row describes either an exported set or a non-rest Health Connect segment.
// Do not promote segments to sets or infer a load from a different workout.
type HevyCoverage struct {
	Source     string `json:"source"`
	Status     string `json:"status"`
	Rows       int    `json:"rows"`
	WithReps   int    `json:"rows_with_repetitions"`
	WithLoad   int    `json:"rows_with_weight"`
	WithIndex  int    `json:"rows_with_set_index"`
	WithEffort int    `json:"rows_with_rpe"`
}

func (c *HevyCoverage) include(reps bool, weight *float64, index *int, effort *float64) {
	c.Rows++
	if reps {
		c.WithReps++
	}
	if weight != nil {
		c.WithLoad++
	}
	if index != nil {
		c.WithIndex++
	}
	if effort != nil {
		c.WithEffort++
	}
}

func (s Session) hevyCoverage(source string) *HevyCoverage {
	if source != hevySource {
		return nil
	}
	if len(s.sets) > 0 {
		c := &HevyCoverage{Source: "hevy_export", Status: "exported_sets"}
		for _, part := range s.sets {
			c.include(part.Reps != nil, part.Weight, part.Index, part.RPE)
		}
		return c
	}
	c := &HevyCoverage{Source: "health_connect"}
	for _, part := range s.Segments {
		if part.Type == "pause" || part.Type == "rest" {
			continue
		}
		c.include(part.Repetitions > 0, part.Weight, part.SetIndex, part.RPE)
	}
	switch {
	case c.Rows == 0:
		c.Status = "session_only"
	case c.WithReps == 0:
		c.Status = "no_reps_recorded"
	case c.WithLoad == 0:
		c.Status = "no_load_recorded"
	case c.WithLoad < c.Rows || c.WithReps < c.Rows || s.OmittedSegments > 0:
		c.Status = "partial_reps_or_load"
	default:
		c.Status = "reps_and_load"
	}
	return c
}
