# DailySummary uses the SDK's public field names to label workout types.
-keepclassmembers class androidx.health.connect.client.records.ExerciseSessionRecord {
    public static final int EXERCISE_TYPE_*;
}
-keepclassmembers class androidx.health.connect.client.records.ExerciseSegment {
    public static final int EXERCISE_SEGMENT_TYPE_*;
}

# Ktor's optional desktop debugger probe catches missing JVM management APIs.
-dontwarn java.lang.management.ManagementFactory
-dontwarn java.lang.management.RuntimeMXBean
