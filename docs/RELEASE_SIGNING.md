# Release signing

Release builds (APK + AAB) are signed with an **upload key** that lives in GitHub Secrets.
The committed `signing/debug.keystore` is debug-only and must never sign a release build:
without the secrets below, a release build fails loudly instead of falling back to it.

## Secrets the owner must add (one-time setup)

Repo → **Settings → Secrets and variables → Actions → New repository secret**.
All four are required; the publish jobs fail with a clear error if any is missing.

| Secret | Value |
|---|---|
| `RELEASE_KEYSTORE_BASE64` | The upload keystore file, base64-encoded (see below) |
| `RELEASE_KEYSTORE_PASSWORD` | The keystore password |
| `RELEASE_KEY_ALIAS` | The key alias (e.g. `upload`) |
| `RELEASE_KEY_PASSWORD` | The key password |

## Generate the upload key (once, on your own machine)

```sh
keytool -genkeypair \
  -keystore pose-tracker-upload.keystore \
  -alias upload -keyalg RSA -keysize 2048 -validity 10000 \
  -storepass '<a strong password>' -keypass '<a strong password>' \
  -dname "CN=pose-trackermmm, O=memo494, C=JO"
base64 -w0 pose-tracker-upload.keystore   # macOS: base64 -i pose-tracker-upload.keystore
```

Copy the base64 output (one long line, no line breaks) into `RELEASE_KEYSTORE_BASE64`,
and the two passwords and the alias into the other three secrets.

**Keep the `.keystore` file and both passwords in a password manager.**
Losing them means the app can no longer be updated with the same key — Play Console
has a key-upgrade flow for that case, but it is a manual recovery, not a routine step.
Never commit the keystore or any password to the repo.

## What CI does with the secrets

- `build` job: runs `scripts/check-release-signing.sh` with a **throwaway** key only.
  It proves release builds fail without secrets and never use the debug key.
  The real upload key is never used here.
- `publish-latest` job (pushes to `main` only): decodes the keystore to a temp file,
  builds the signed release APK + AAB, publishes them to a dated release
  (`build-YYYYMMDD-<run>`) first, then moves the rolling `latest` release to the
  same files.
- `publish-beta` job (same-repo PRs only): builds the signed release APK and
  publishes it to a per-PR pre-release `beta-pr-<number>`, so concurrent PRs stop
  overwriting one shared `beta`.

## Build a signed release locally

```sh
export RELEASE_KEYSTORE_FILE="$PWD/pose-tracker-upload.keystore"
export RELEASE_KEYSTORE_PASSWORD='<keystore password>'
export RELEASE_KEY_ALIAS=upload
export RELEASE_KEY_PASSWORD='<key password>'
./gradlew :app:assembleRelease :app:bundleRelease
```

Without those four variables the build stops with
`Release signing is not configured` — debug builds (`assembleDebug`, `verify.sh`
up to the signing gate) are unaffected.

## Rotating the key

Generate a new keystore as above, replace all four secrets, and (for Play) use
Play Console → Setup → App signing → "Request key upgrade" before publishing an
AAB signed with the new key.
