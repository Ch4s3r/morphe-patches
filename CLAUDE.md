# morphe-patches — project conventions

Personal Morphe (ReVanced-style Android APK patching) patches. Framework: `Ch4s3r/morphe-patches` on github.com.

## Workflow
- Feature branch → PR into `dev` → semantic-release publishes to `main`.
- Patches are Kotlin: `patch{}` for web/JS-asset rewrites via `resourceFile`, `bytecodePatch{}` for smali.
- Each app's Compatibility lives in `patches/src/main/kotlin/app/ch4s3r/patches/shared/Constants.kt`.
- Extension logic (runtime Java injected into the app) lives in `extensions/extension/src/main/java/app/ch4s3r/extension/<app>/`.

## Build
Enter `devenv shell` (JDK21 + Android SDK) and set GitHub Packages auth for the Morphe Gradle plugin:
```
export GITHUB_ACTOR=Ch4s3r GITHUB_TOKEN="$(gh auth token)"
devenv shell -- ./gradlew :extensions:extension:test :patches:buildAndroid
```
The `:extensions:extension:test` task is a plain JUnit suite (no `--tests` filter support — it runs them all). Output bundle: `patches/build/libs/patches-*.mpp`.

## Delivery to the device (Pixel 8 Pro, adb serial `37151FDJG003MX`)
Never uninstall the app and sideload a re-signed APK — that wipes app data. Instead push the `.mpp` bundle and let Morphe Manager (`app.morphe.manager`) apply it, and register the bundle as a local source via its import intent so it shows up immediately:

```bash
BUNDLE=patches/build/libs/patches-1.0.1.mpp
adb -s 37151FDJG003MX push "$BUNDLE" /sdcard/Download/
# Index the file so MediaStore has a content:// URI for it
adb -s 37151FDJG003MX shell am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE \
  -d "file:///sdcard/Download/$(basename "$BUNDLE")"
MEDIA_ID=$(adb -s 37151FDJG003MX shell content query --uri content://media/external/file \
  --projection _id --where "_display_name=\\'$(basename "$BUNDLE")\\'" | sed -n 's/.*_id=\([0-9]*\).*/\1/p')
# Fire Morphe Manager's add-source VIEW intent (force-stop first so it re-reads the intent on a fresh start)
adb -s 37151FDJG003MX shell am force-stop app.morphe.manager
adb -s 37151FDJG003MX shell am start -n app.morphe.manager/.MainActivity \
  -a android.intent.action.VIEW -d "content://media/external/file/$MEDIA_ID" \
  -t application/zip --grant-read-uri-permission -f 0x14000000
```

Morphe Manager accepts the `.mpp` as a local patch-bundle source through `MainActivity`'s `VIEW` intent filter (schemes `file`/`content`; types `application/zip`, `application/octet-stream`, `application/vnd.ms-project`, `application/java-archive`). Each import adds a new local bundle (e.g. "Ch4s3r Patches (2)"); disable the stale one in Morphe Manager. The `https://morphe.software/add-source` deep link is for remote sources, not a local file.

## Code style
- Install tooling via `nix shell` (`nix search nixpkgs <app>`). Use `zword` for decompiling.
- No comments except `ponytail:` markers on deliberate shortcuts; prefer self-explanatory names.
- Meaningful, readable identifiers — no raw API abbreviations.
- Add a readable test derived from the use case for non-trivial logic; trivial one-liners need no test.
- Update `README.md` for user-facing features.
