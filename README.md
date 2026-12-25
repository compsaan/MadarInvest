# Madar Android (Kotlin)

Native Android shell for the Madar platform. The platform itself lives on the
`main` branch and is loaded from https://compsaan.github.io/MadarInvest/
(jsDelivr mirror as fallback), so platform edits reach the app without a rebuild.

- Branch: `android-app` (this branch). `main` is untouched.
- App ID: `com.compsaan.madar`, name: Madar.
- Version source of truth: `version.properties` (bump both values per release).
- Build: GitHub Actions workflow `.github/workflows/build-android.yml`
  publishes `Madar-v<version>.apk` to GitHub Releases on every push here.
- Signing: fixed Madar release key, read only from GitHub Actions secrets
  (`MADAR_KEYSTORE_B64` / `MADAR_PASSWORD_B64`).
