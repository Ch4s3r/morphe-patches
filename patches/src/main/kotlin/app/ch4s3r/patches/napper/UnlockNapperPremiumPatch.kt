package app.ch4s3r.patches.napper

import app.ch4s3r.patches.shared.Constants.COMPATIBILITY_NAPPER
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.patch
import app.morphe.patcher.patch.resourceFile

private const val HERMES_BUNDLE = "assets/index.android.bundle"

@Suppress("unused")
val unlockNapperPremiumPatch = patch(
    name = "Unlock Napper Premium",
    description = "Unlocks all premium features (personalized sleep programs, sleep insights, " +
        "trends and stats, sleep sounds and more) by making the app's entitlement check report " +
        "an active premium plan without a purchase. Client-side only, for testing on your own device.",
    default = true,
) {
    compatibleWith(COMPATIBILITY_NAPPER)

    execute {
        val bundle = resourceFile(HERMES_BUNDLE)
        if (!bundle.exists()) {
            throw PatchException("$HERMES_BUNDLE not found in the base APK")
        }
        bundle.writeBytes(
            try {
                patchNapperHermesBundle(bundle.readBytes())
            } catch (e: IllegalArgumentException) {
                throw PatchException("Could not unlock the Napper premium entitlement: ${e.message}")
            }
        )
    }
}