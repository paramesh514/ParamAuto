# Crash / vitals observability (I-76)

Current state: local uncaught-exception handler + ANR watchdog,
reports kept on-device (excluded from backup), no remote crash
SDK — deliberate: no analytics/accounts (see PRIVACY_DATA_SAFETY).

Release process requirement: every Play upload must retain its
R8 mapping file with the release record so stack traces from
Play Console vitals can be deobfuscated:
`app/build/outputs/mapping/release/mapping.txt`, archived next to
the versionCode on the release host (parampi) before the next
build overwrites it. If remote crash reporting is ever adopted,
it needs a privacy-policy + Data Safety update first (I-75).
