package app.ch4s3r.patches.shared

import app.morphe.patcher.patch.ApkFileType
import app.morphe.patcher.patch.AppTarget
import app.morphe.patcher.patch.Compatibility

object Constants {
    val COMPATIBILITY_GETCARDS = Compatibility(
        name = "getcards",
        packageName = "io.cards.getcards",
        apkFileType = ApkFileType.APKM,
        appIconColor = 0x1E1E1E,
        targets = listOf(
            AppTarget(version = "6.3.1"),
            AppTarget(version = null, isExperimental = true),
        ),
    )

    val COMPATIBILITY_OEBB = Compatibility(
        name = "ÖBB",
        packageName = "at.oebb.ts",
        apkFileType = ApkFileType.APKM,
        appIconColor = 0xE2002A,
        targets = listOf(
            AppTarget(version = "5.2645.0.2313.27159"),
            AppTarget(version = null, isExperimental = true),
        ),
    )
}
