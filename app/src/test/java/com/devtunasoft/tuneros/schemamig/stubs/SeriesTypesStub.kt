// The schemamig JVM harness compiles RecordingScheduleStore.kt on its own.
// That file references SeriesDerivedSchedule (defined in SeriesRuleStore.kt);
// this stub declares the identical data class so the schedule store compiles
// without dragging in the whole SeriesRuleStore + :core graph. Keep the
// shape in sync with SeriesRuleStore.kt.
package com.devtunasoft.tuneros

internal data class SeriesDerivedSchedule(val id: String, val secureSourceKey: String)
