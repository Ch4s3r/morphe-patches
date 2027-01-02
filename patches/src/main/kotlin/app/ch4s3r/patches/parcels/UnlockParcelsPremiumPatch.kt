package app.ch4s3r.patches.parcels

import app.ch4s3r.patches.shared.Constants.COMPATIBILITY_PARCELS
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.patch
import app.morphe.patcher.patch.resourceFile

private const val HERMES_BUNDLE = "assets/index.android.bundle"

@Suppress("unused")
val unlockParcelsPremiumPatch = patch(
    name = "Unlock Parcels Premium",
    description = "Unlocks all premium features (unlimited parcels, premium parcel benefits, " +
        "the full push-notification scope and more) by pinning the phone's installation tier " +
        "to VERIFIED: every read of the server-assigned tier in the Hermes bundle reports a " +
        "verified phone, so the free-tier parcel cap and the premium gates never engage. " +
        "Client-side only, for testing on your own device.",
    default = true,
) {
    compatibleWith(COMPATIBILITY_PARCELS)

    execute {
        val bundle = resourceFile(HERMES_BUNDLE)
        if (!bundle.exists()) {
            throw PatchException("$HERMES_BUNDLE not found in the base APK")
        }
        bundle.writeBytes(
            try {
                patchHermesInstallationTier(bundle.readBytes())
            } catch (e: IllegalArgumentException) {
                throw PatchException("Could not unlock the Parcels premium tier: ${e.message}")
            },
        )
    }
}