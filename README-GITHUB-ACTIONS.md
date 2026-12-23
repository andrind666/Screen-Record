# Build Release APK with GitHub Actions

1. Upload/extract this project into the root of a GitHub repository.
2. Push to `main`/`master`, or open **Actions → Android Release APK → Run workflow**.
3. Open the completed workflow run and download the `dhry-screen-recorder-release` artifact.
4. To publish a GitHub Release, push a version tag such as `v1.0.0`.

## Signing key note

For a quick first build, the workflow creates a temporary signing key automatically. The APK is signed and installable, but a later run uses a different key, so Android will not allow it to update the previous installation in place.

For repeatable updates, add these GitHub repository Actions secrets:

- `KEYSTORE_BASE64`: Base64 contents of your persistent `.jks`/`.keystore` file.
- `STORE_PASSWORD`: keystore password.
- `KEY_PASSWORD`: key password (may be the same as `STORE_PASSWORD`).

The key must contain an alias named `upload`, matching the existing `app/build.gradle.kts` signing configuration. Keep a secure backup of this key; do not commit it to the repository.

## Project settings retained

The workflow builds the uploaded AI Studio project as-is with `./gradlew assembleRelease`; it does not run unit or instrumentation tests. The existing Android application ID and namespace are retained to avoid breaking the generated source package references.
