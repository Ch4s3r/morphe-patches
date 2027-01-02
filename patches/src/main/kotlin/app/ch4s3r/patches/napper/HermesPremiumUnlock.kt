package app.ch4s3r.patches.napper

import java.security.MessageDigest

/**
 * Rewrites the app's Hermes bytecode bundle (`assets/index.android.bundle`) so the premium
 * entitlement check always reports an active premium entitlement.
 *
 * The gate is the JS function `getEffectiveNapperEntitlementInfo`: it seeds `isValid` with
 * `false` and only upgrades it from a purchased `premiumExpirationDate`; a user without a
 * purchase ends up on the app's basic fallback, so every consumer (`isPremium`, `isPaidTier`,
 * `checkEntitlementAccessToFeature`) reads free. Two edits turn that around:
 *
 *  1. At +0x09, the `LoadConstFalse` seed becomes `LoadConstTrue`.
 *  2. At +0x40, the `Greater` instruction that evaluates
 *     `new Date(premiumExpirationDate) > new Date()` writes its result back into `r0`,
 *     overwriting the seed with the real date comparison. Free accounts are not exempt —
 *     Napper stores `premiumExpirationDate = "1970-01-01T00:00:00.000Z"` (plus
 *     `premiumEntitlement = "basic"`) on every baby record — so edit 1 alone would be
 *     undone. Retargeting the comparison's destination register from `r0` to `r8` (dead
 *     from this point on; the frame is 16 registers wide) keeps `r0 = true`, which steers
 *     the function into its `{id: "premium", isValid: true}` literal — the app's own top
 *     entitlement, which its feature map maps to every feature.
 *
 * A sibling `getNapperEntitlementInfo` with the identical shape exists next door in the
 * bundle; it has no callers on 6.123.0 but is patched as well when found.
 *
 * The Hermes file carries a SHA-1 footer over all preceding bytes, so the footer is
 * recomputed after the edits (tooling rejects a bundle whose footer no longer matches).
 */
fun patchNapperHermesBundle(bundle: ByteArray): ByteArray {
    if (!bundle.copyOfRange(0, HERMES_MAGIC.size).contentEquals(HERMES_MAGIC)) {
        throw IllegalArgumentException("Not a Hermes bytecode bundle (bad magic)")
    }
    val source = String(bundle, Charsets.ISO_8859_1)
    val matches = effectiveEntitlementInfo.findAll(source).toList()
    if (matches.isEmpty()) {
        throw IllegalArgumentException("getEffectiveNapperEntitlementInfo not found in the Hermes bundle")
    }
    if (matches.size > 1) {
        throw IllegalArgumentException("getEffectiveNapperEntitlementInfo matched ${matches.size} times")
    }
    val siblings = napperEntitlementInfo.findAll(source).toList()
    if (siblings.size > 1) {
        throw IllegalArgumentException("getNapperEntitlementInfo matched ${siblings.size} times")
    }

    val patched = bundle.copyOf()
    patchEntitlementFunction(patched, matches.single().range.first)
    siblings.singleOrNull()?.let { patchEntitlementFunction(patched, it.range.first) }

    val fileSize = littleEndianInt(patched, FILE_SIZE_FIELD)
    if (fileSize != patched.size) {
        throw IllegalArgumentException("Hermes file size field ($fileSize) disagrees with bundle size (${patched.size})")
    }

    val digest = MessageDigest.getInstance("SHA-1")
    digest.update(patched, 0, patched.size - FOOTER_LENGTH)
    digest.digest().copyInto(patched, patched.size - FOOTER_LENGTH)
    return patched
}

/** Applies both bytecode edits to one entitlement-info function body. */
private fun patchEntitlementFunction(patched: ByteArray, functionStart: Int) {
    val seedIndex = functionStart + IS_VALID_SEED_OFFSET
    if (patched[seedIndex] != LOAD_CONST_FALSE) {
        throw IllegalArgumentException("Expected LoadConstFalse at the entitlement info seed")
    }
    patched[seedIndex] = LOAD_CONST_TRUE

    val greaterIndex = functionStart + GREATER_INSTR_OFFSET
    if (patched[greaterIndex] != GREATER_OPCODE || patched[greaterIndex + 1] != REGISTER_ZERO) {
        throw IllegalArgumentException("Expected `Greater r0, _, _` after the expiration-date check")
    }
    patched[greaterIndex + 1] = DEAD_REGISTER
}

private const val IS_VALID_SEED_OFFSET = 9
private const val GREATER_INSTR_OFFSET = 0x40
private const val LOAD_CONST_FALSE: Byte = 0x96.toByte()
private const val LOAD_CONST_TRUE: Byte = 0x95.toByte()
private const val GREATER_OPCODE: Byte = 0x1c.toByte()
private const val REGISTER_ZERO: Byte = 0x00
private const val DEAD_REGISTER: Byte = 0x08
private const val FILE_SIZE_FIELD = 0x20
private const val FOOTER_LENGTH = 20

/** "Ἑρμῆ" encoded UTF-16BE and read little-endian: the Hermes file magic. */
private val HERMES_MAGIC = byteArrayOf(0xC6.toByte(), 0x1F, 0xBC.toByte(), 0x03, 0xC1.toByte(), 0x03, 0x19, 0x1F)

private fun littleEndianInt(bytes: ByteArray, offset: Int) =
    (0 until 4).fold(0) { value, index -> value or ((bytes[offset + index].toInt() and 0xFF) shl (8 * index)) }

/**
 * Fingerprint of `getEffectiveNapperEntitlementInfo` (215 bytes on 6.123.0): a function that
 * seeds a boolean, reads `premiumExpirationDate`, constructs two `Date`s and compares them,
 * reads `premiumEntitlement` twice around a `'basic'` comparison, and ends on an `isValid`
 * read plus a fallback load and return. `..` wildcards cover string-table indices and jump
 * targets, which shift as the bundle grows; the gap covers the three result-object builders.
 */
private val effectiveEntitlementInfo = hexRegex(
    """
    89 05 01
    45 02 05 00 .. ..
    96 00
    b3 .. 02
    3d 03
    48 06 03 01 .. ..
    45 07 05 00 .. ..
    86 04 06 02
    10 08 04
    6b 02 06 02
    48 03 03 01 .. ..
    86 06 03 02
    10 08 06
    6b 03 03 01
    88 03 06 03
    88 02 04 02
    1c 00 02 03
    34 03 00
    b3 .. 00
    45 02 05 03 .. ..
    b3 .. 02
    45 04 05 03 .. ..
    90 02 .. ..
    {60,160}
    45 04 02 05 .. ..
    b1 07 04
    3b 02 03 05
    76 02
    """,
)

/**
 * Fingerprint of the sibling `getNapperEntitlementInfo` (199 bytes on 6.123.0): same shape
 * as above minus the `isValid` guard, with slightly different register assignments.
 */
private val napperEntitlementInfo = hexRegex(
    """
    89 03 01
    45 02 03 00 .. ..
    96 00
    b3 .. 02
    3d 04
    48 06 04 01 .. ..
    45 07 03 00 .. ..
    86 05 06 02
    10 08 05
    6b 02 06 02
    48 04 04 01 .. ..
    86 06 04 02
    10 08 06
    6b 04 04 01
    88 04 06 04
    88 02 05 02
    1c 00 02 04
    """,
)

private fun hexRegex(template: String): Regex = Regex(
    template.trim().split(Regex("\\s+")).joinToString("") { token ->
        when {
            token == ".." -> "."
            token.startsWith("{") -> token
            else -> token.chunked(2).joinToString("") { "\\x$it" }
        }
    },
    RegexOption.DOT_MATCHES_ALL,
)