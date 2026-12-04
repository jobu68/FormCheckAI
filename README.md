# FormCheck AI (Lift Analyzer)

Android app that records or imports a lift video, overlays a wire skeleton with joint angles,
traces the bar path (deviation + velocity), scores form, plays back in slow motion,
and saves the annotated video to the gallery. Optional Claude-written coaching tips.

Lifts: Squat, Deadlift, Overhead Press.

## Setup
1. Open the folder in Android Studio (Hedgehog or newer) and let Gradle sync.
2. Copy `local.properties.template` to `local.properties`; set `sdk.dir` and (optionally) `ANTHROPIC_API_KEY`.
3. Run on a physical device (API 26+).

Annotated exports are saved to `Movies/LiftAnalyzer/`.
