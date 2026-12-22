# Agent notes

- Layout: `:core` (Kotlin JVM, routine model, PowerSync schema/connector/GymStore, HR queue, uuid7, no Android deps), `:watch`
  (Wear OS app), `build-logic` (included build holding `HrGate`).
- Gate: run `./scripts/ci.sh` before every commit; it is what CI would run. Needs JDK 21 and
  `ANDROID_HOME` with `platforms;android-37.0`.
- HR gate: a non-local `wger.baseUrl` fails the build unless `-Pwger.deviceSourceConfirmed=true`
  (only after the wger `device` measurement source is released and deployed). Release builds also
  require an explicit `-Pwger.baseUrl`.
- Don't commit secrets, `local.properties` or keystores.
