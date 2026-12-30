# Ch4s3r Morphe patches — working notes

## Installing patches on the phone

Target device: Pixel 8 Pro, adb serial `37151FDJG003MX` (`app.morphe.manager` is installed).

**Always deliver a patch by pushing its `.mpp` bundle to the phone and letting the user apply it in Morphe Manager.** Never uninstall the original app and sideload a pre-patched, re-signed APK — that wipes the app's data.

For an unreleased / locally built patch (the usual case while developing):

```bash
adb -s 37151FDJG003MX push patches/build/libs/patches-*.mpp /sdcard/Download/
```

Then the user opens it in Morphe Manager (it handles `.mpp` via a `VIEW` intent) and patches the installed app themselves.

Once a patch is **released** (semantic-release publishes it to `main` as a GitHub Release asset + `patches-list.json`), the Manager's GitHub source can instead be added/refreshed over CLI:

```bash
adb -s 37151FDJG003MX shell am start -a android.intent.action.VIEW -d "https://morphe.software/add-source?github=Ch4s3r/morphe-patches" -p app.morphe.manager
```

The `-p app.morphe.manager` is required: the `morphe.software` app link is not verified on this device, so without it Android hands the URL to Chrome instead of the Manager. The source only serves released bundles, so it will not show a patch that is still on a branch / PR — push the `.mpp` for those.

## Building

Enter the dev env for JDK 21 + Android SDK, and provide GitHub Packages credentials (the Morphe Gradle plugin comes from GitHub Packages):

```bash
export GITHUB_ACTOR=Ch4s3r GITHUB_TOKEN="$(gh auth token)"   # github.com account, needs read:packages
devenv shell -- ./gradlew :patches:test :patches:buildAndroid
```

The bundle lands at `patches/build/libs/patches-*.mpp`.
