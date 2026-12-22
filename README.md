# wger Wear

A standalone Wear OS workout companion for a [wger](https://github.com/wger-project/wger) server
(2.7 or newer). It syncs routines, sessions and set logs with the server through PowerSync, so the
watch and the wger phone app can share a workout, and records heart rate during a session with
Health Services.

The workout flow has no warnings, checks or blocks (W1).

This project is **unaffiliated with the wger project**. Licensed under AGPL-3.0; see `NOTICE` for
origins. The launcher icon is original, not the wger logo (see `NOTICE`).

## Build

Needs JDK 21 and an Android SDK (`ANDROID_HOME`) with `platforms;android-37.0` and build-tools.

```
./scripts/ci.sh          # build-logic tests, :core tests, watch unit tests, lint, debug APK
```

Toolchain: Kotlin 2.3.20, AGP 9.2.1, Gradle 9.6.1, compileSdk 37, targetSdk 36, minSdk 30.

## Gradle properties

Pass with `-P` or put in `~/.gradle/gradle.properties`.

| Property | Default | Becomes |
|---|---|---|
| `wger.baseUrl` | debug: `http://10.0.2.2:8000`; release: required | `BuildConfig.WGER_BASE_URL` |
| `wger.clientId` | `wger-wear` | `BuildConfig.WGER_CLIENT_ID` |
| `wger.deviceSourceConfirmed` | `false` | input to the heart-rate gate |
| `wger.signing.storeFile`, `.storePassword`, `.keyAlias`, `.keyPassword` | none (env `WGER_SIGNING_STORE_FILE`, `_STORE_PASSWORD`, `_KEY_ALIAS`, `_KEY_PASSWORD`) | the release signing config |

Cleartext HTTP is allowed only to `10.0.2.2`, and only in debug builds (and `releaseLocal`, below). The
`http://10.0.2.2:8000` default applies to debug only: a release build without `-Pwger.baseUrl=...` fails
with a clear message, and so does one whose URL is not `https://` (even to localhost). A release build
without all four signing values fails at `checkReleaseSigning`, naming the missing ones.
The signing secrets are read from the environment. Never commit a keystore or a password.

`releaseLocal` is the release build (R8, resource shrinking, the same signing) pointed at the local dev
stack (`10.0.2.2` only), for the minified smoke on the emulator. It is never distributed.

### Heart-rate gate

`BuildConfig.HR_SINK_ALLOWED` controls whether heart-rate samples are uploaded. At configuration time,
for every variant, `HrGate` checks `wger.baseUrl`:

- host `10.0.2.2`, `localhost` or `127.0.0.1`: allowed;
- any other host: the **build fails** unless `-Pwger.deviceSourceConfirmed=true` is passed.

Pass that flag only after the wger `device` measurement source has been released and deployed on the
target server. Heart-rate upload needs a wger server that has the `device` measurement source.

## Docs

- `docs/architecture.md`: modules and data flow
- `docs/testing.md`: pinned versions, the CI gate, and gate-check results
- `docs/hr-adapter-contract.md`: how heart-rate samples are stored in wger (shared by all producers)
- `docs/spike/`: the feasibility spike report (on branch `spike/wear-feasibility`)
