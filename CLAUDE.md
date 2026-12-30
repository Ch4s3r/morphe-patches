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
Never uninstall the app and sideload a re-signed APK — that wipes app data.

The device is rooted (APatch/Magisk, `su` available). **Update the existing local bundle in place** rather than re-importing — the VIEW import intent (`application/zip` → `MainActivity`) creates a *new* local bundle each time and leaves soft-deleted tombstone rows, so it churns the source list. Morphe stores each local bundle as `app_patch_bundles/<uid>/patches.jar`, tracked in the `patch_bundles` table of the `databases/manager` SQLite DB. To update, overwrite that jar and bump the row:

```bash
UID=441620514   # the canonical local "Ch4s3r Patches" bundle uid; check: sqlite3 manager "SELECT uid,name,source,removed FROM patch_bundles WHERE source='local' AND removed=0;"
D=/data/data/app.morphe.manager/databases/manager
BDIR=/data/data/app.morphe.manager/app_patch_bundles/$UID
adb -s 37151FDJG003MX push patches/build/libs/patches-1.0.1.mpp /data/local/tmp/patches-new.mpp
adb -s 37151FDJG003MX shell "su -c '
  am force-stop app.morphe.manager;
  cp /data/local/tmp/patches-new.mpp $BDIR/patches.jar;
  chown u0_a433:u0_a433_cache $BDIR/patches.jar; chmod 400 $BDIR/patches.jar;
  rm -rf $BDIR/oat;   # drop the stale AOT cache so the new jar is re-optimized
  sqlite3 $D \"UPDATE patch_bundles SET updated_at=\$(date +%s)000 WHERE uid=$UID; PRAGMA wal_checkpoint(TRUNCATE);\";
  rm -f /data/local/tmp/patches-new.mpp
'"
```

Force-stop before touching the DB (WAL), back it up to `/data/local/tmp` first, and `PRAGMA foreign_keys=ON` when deleting bundle rows (dependent tables cascade). Note the app's data-dir owner uid (`u0_a433` here) can change on reinstall — read it from `ls -la $BDIR` before chowning. The `https://morphe.software/add-source` deep link is for remote sources, not a local file.

## Code style
- Install tooling via `nix shell` (`nix search nixpkgs <app>`). Use `zword` for decompiling.
- No comments except `ponytail:` markers on deliberate shortcuts; prefer self-explanatory names.
- Meaningful, readable identifiers — no raw API abbreviations.
- Add a readable test derived from the use case for non-trivial logic; trivial one-liners need no test.
- Update `README.md` for user-facing features.
