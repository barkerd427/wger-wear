# R8 rules for the release build (W-16, final review C-I2), applied after
# proguard-android-optimize.txt and every library's own consumer rules (PowerSync, Ktor/OkHttp,
# kotlinx.serialization, Tink, WorkManager, Tiles/ProtoLayout, Health Services).
#
# 2026-10-26: none were needed. The minified releaseLocal build passed the wear36 smoke against the
# local dev stack (device-grant sign-in, a strength set, finish, device HR upload, PowerSync session and
# log upload, the talk-test recording with the symptom stop, the tile render); see docs/testing.md,
# "Minified release (W-16)". Add a rule here only with a failing minified run that shows the need.
