package app.ch4s3r.patches.parcels

import java.security.MessageDigest

/**
 * Rewrites the app's Hermes bytecode bundle (`assets/index.android.bundle`) so every read of
 * the server-provided `installationTier` property reports `"VERIFIED"` instead of whatever the
 * push-installation status endpoint returned.
 *
 * Parcels 4.x gates its premium features on a binary installation tier the server assigns to
 * the phone. The JS side funnels every decision through reads of one property: the snapshot
 * producer stores `response.installationTier`, and the gate helpers (`thisPhoneIsLimited`,
 * `activeParcelLimitOnThisPhone`, `premiumBenefitsHiddenOnThisPhone`,
 * `premiumAddsParcelsOnThisPhone`, `pushSubscriptionLimitScope`, the `installationTier`
 * getter) each read it and compare against `"UNVERIFIED"`/`"VERIFIED"`. Unverified phones get
 * the remote-config parcel cap, hidden premium benefits, and the restricted push scope.
 *
 * Every read site on 4.0.16 is a `GetById` (opcode 0x45, 6 bytes: `op dst base flags idx:u16`)
 * whose string operand resolves, through the bundle's own string table, to the property name
 * `installationTier`. `LoadConstStringLongIndex` (opcode 0x91) is also 6 bytes
 * (`op dst idx:u32`), so each site is rewritten in place into a constant load of `"VERIFIED"`
 * — no reassembly, no width changes, and the string-table indices are resolved at patch time
 * from the bundle being patched, so nothing is pinned to one build.
 *
 * The gate helpers then evaluate `"VERIFIED" === "UNVERIFIED"` (always false: never limited,
 * benefits shown, premium parcels added) and the snapshot always reports a verified tier.
 *
 * The file carries a SHA-1 footer over all preceding bytes, so the footer is recomputed after
 * the edits.
 */
fun patchHermesInstallationTier(bundle: ByteArray): ByteArray {
    if (!bundle.copyOfRange(0, HERMES_MAGIC.size).contentEquals(HERMES_MAGIC)) {
        throw IllegalArgumentException("Not a Hermes bytecode bundle (bad magic)")
    }
    val version = littleEndianInt(bundle, VERSION_FIELD)
    if (version != SUPPORTED_BYTECODE_VERSION) {
        throw IllegalArgumentException(
            "Hermes bytecode version $version is not supported (this patch understands " +
                "$SUPPORTED_BYTECODE_VERSION)",
        )
    }
    val fileSize = littleEndianInt(bundle, FILE_SIZE_FIELD)
    if (fileSize != bundle.size) {
        throw IllegalArgumentException(
            "Hermes file size field ($fileSize) disagrees with bundle size (${bundle.size})",
        )
    }

    val header = HermesHeader.read(bundle)
    val strings = readStrings(bundle, header)
    val tierStringId = strings.indexOf(PROPERTY_INSTALLATION_TIER)
    if (tierStringId < 0) {
        throw IllegalArgumentException("No '$PROPERTY_INSTALLATION_TIER' string in the bundle")
    }
    if (tierStringId > MAX_SMALL_STRING_INDEX) {
        throw IllegalArgumentException(
            "'$PROPERTY_INSTALLATION_TIER' has string id $tierStringId, beyond the 16-bit " +
                "range GetById can reference",
        )
    }
    val verifiedStringId = strings.indexOf(STATE_VERIFIED)
    if (verifiedStringId < 0) {
        throw IllegalArgumentException("No '$STATE_VERIFIED' string in the bundle")
    }

    val patched = bundle.copyOf()
    val sites = findInstallationTierReads(patched, header)
    if (sites.isEmpty()) {
        throw IllegalArgumentException("No reads of '$PROPERTY_INSTALLATION_TIER' found in the bundle")
    }
    for (site in sites) {
        patched[site.offset] = LOAD_CONST_STRING_LONG_INDEX
        patched[site.offset + 1] = site.destinationRegister.toByte()
        littleEndianPutInt(patched, site.offset + 2, verifiedStringId)
    }

    val digest = MessageDigest.getInstance("SHA-1")
    digest.update(patched, 0, patched.size - FOOTER_LENGTH)
    digest.digest().copyInto(patched, patched.size - FOOTER_LENGTH)
    return patched
}

/** One `GetById`/`TryGetById` instruction reading `.installationTier`, at [offset] in the bundle. */
internal class InstallationTierRead(
    val offset: Int,
    val destinationRegister: Int,
)

/**
 * Walks every function body and collects the property-read instructions whose string operand
 * is `installationTier`. Reads expressed through a wider opcode (`GetByIdLong`,
 * `TryGetByIdLong`, `GetByIdWithReceiverLong`) or the 8-bit `GetByIdShort` cannot be replaced
 * by a same-width constant load, so those fail loudly instead of being skipped.
 */
internal fun findInstallationTierReads(bundle: ByteArray, header: HermesHeader): List<InstallationTierRead> {
    val strings = readStrings(bundle, header)
    val tierStringId = strings.indexOf(PROPERTY_INSTALLATION_TIER)
    val reads = mutableListOf<InstallationTierRead>()
    for (function in functionBodies(bundle, header)) {
        var position = function.codeOffset
        val end = function.codeOffset + function.bytecodeSize
        while (position < end) {
            val opcode = bundle[position].toInt() and 0xFF
            val size = OPCODE_SIZES[opcode]
            if (size == 0) {
                throw IllegalArgumentException(
                    "Unknown Hermes opcode 0x%02X at 0x%X while scanning function bodies"
                        .format(opcode, position),
                )
            }
            if (position + size > end) {
                throw IllegalArgumentException(
                    "Instruction at 0x%X overruns its function body".format(position),
                )
            }
            val stringId = when (opcode) {
                OPCODE_GET_BY_ID_SHORT -> littleEndianShort(bundle, position + 4).toInt() and 0xFF
                OPCODE_GET_BY_ID, OPCODE_TRY_GET_BY_ID -> littleEndianShort(bundle, position + 4).toInt() and 0xFFFF
                OPCODE_GET_BY_ID_LONG, OPCODE_TRY_GET_BY_ID_LONG -> littleEndianInt(bundle, position + 4)
                OPCODE_GET_BY_ID_WITH_RECEIVER_LONG -> littleEndianInt(bundle, position + 5)
                else -> -1
            }
            if (stringId == tierStringId) {
                if (size != LOAD_CONST_STRING_LONG_INDEX_SIZE) {
                    throw IllegalArgumentException(
                        "installationTier is read through %d-byte opcode 0x%02X at 0x%X; a " +
                            "same-width replacement is not implemented yet".format(
                                size, opcode, position,
                            ),
                    )
                }
                reads += InstallationTierRead(position, bundle[position + 1].toInt() and 0xFF)
            }
            position += size
        }
    }
    return reads
}

internal class HermesFunctionBody(val codeOffset: Int, val bytecodeSize: Int)

internal class HermesHeader(
    val functionCount: Int,
    val stringKindCount: Int,
    val identifierCount: Int,
    val stringCount: Int,
    val overflowStringCount: Int,
    val stringStorageSize: Int,
) {
    companion object {
        fun read(bundle: ByteArray): HermesHeader {
            // magic u64, version u32, sourceHash 20B, then the counted fields.
            return HermesHeader(
                functionCount = littleEndianInt(bundle, FUNCTION_COUNT_FIELD),
                stringKindCount = littleEndianInt(bundle, STRING_KIND_COUNT_FIELD),
                identifierCount = littleEndianInt(bundle, IDENTIFIER_COUNT_FIELD),
                stringCount = littleEndianInt(bundle, STRING_COUNT_FIELD),
                overflowStringCount = littleEndianInt(bundle, OVERFLOW_STRING_COUNT_FIELD),
                stringStorageSize = littleEndianInt(bundle, STRING_STORAGE_SIZE_FIELD),
            )
        }
    }
}

/** Absolute start offsets of the sections that follow the file header. */
internal class HermesSections(header: HermesHeader) {
    // The file header struct is followed by padding to a 32-byte boundary, then the function
    // table, then each remaining section padded over a 4-byte boundary.
    val functionTable = alignUp(HEADER_STRUCT_SIZE, 32)
    val stringKinds = alignUp(functionTable + header.functionCount * SMALL_HEADER_SIZE, 4)
    val identifierHashes = alignUp(stringKinds + header.stringKindCount * 4, 4)
    val smallStringTable = alignUp(identifierHashes + header.identifierCount * 4, 4)
    val overflowStringTable = alignUp(smallStringTable + header.stringCount * 4, 4)
    val stringStorage = alignUp(overflowStringTable + header.overflowStringCount * 8, 4)
}

/**
 * The function table is a contiguous array of 12-byte small headers right after the file
 * header. A header whose `overflowed` flag is set stores only the high bits of the function
 * name and of the absolute offset of its 33-byte large header.
 */
internal fun functionBodies(bundle: ByteArray, header: HermesHeader): Sequence<HermesFunctionBody> = sequence {
    val sections = HermesSections(header)
    var position = sections.functionTable
    repeat(header.functionCount) {
        val word0 = littleEndianInt(bundle, position)
        val word1 = littleEndianInt(bundle, position + 4)
        val flagsByte = bundle[position + 11].toInt() and 0xFF
        val codeOffset = word0 and SMALL_HEADER_OFFSET_MASK
        val bytecodeSize = word1 and SMALL_HEADER_SIZE_MASK
        val functionNameHighBits = (word1 shr 14) and 0xFF
        val overflowed = (flagsByte shr 5) and 0x1
        if (overflowed == 1) {
            val largeHeaderOffset = (functionNameHighBits shl 24) or codeOffset
            yield(
                HermesFunctionBody(
                    codeOffset = littleEndianInt(bundle, largeHeaderOffset),
                    bytecodeSize = littleEndianInt(bundle, largeHeaderOffset + 12),
                ),
            )
        } else {
            yield(HermesFunctionBody(codeOffset, bytecodeSize))
        }
        position += SMALL_HEADER_SIZE
    }
}

/**
 * Decodes the bundle's string table (identifiers and strings share one id space, identifiers
 * first). Entries are 32-bit little-endian bitfields packed from the least-significant bit:
 * `isUTF16` at bit 0, a 23-bit storage offset at bits 1-23, and an 8-bit length at bits 24-31;
 * a length of 0xFF means the entry overflows into the overflow table, which pairs a 32-bit
 * offset with a 32-bit length.
 */
internal fun readStrings(bundle: ByteArray, header: HermesHeader): List<String> {
    val sections = HermesSections(header)
    val strings = ArrayList<String>(header.stringCount)
    for (index in 0 until header.stringCount) {
        val entry = littleEndianInt(bundle, sections.smallStringTable + index * 4)
        var isUtf16 = entry and 0x1
        var offset = (entry shr 1) and 0x7F_FFFF
        var length = (entry shr 24) and 0xFF
        if (length == 0xFF) {
            val overflowIndex = offset
            offset = littleEndianInt(bundle, sections.overflowStringTable + overflowIndex * 8)
            length = littleEndianInt(bundle, sections.overflowStringTable + overflowIndex * 8 + 4)
        }
        if (isUtf16 == 1) {
            val chars = CharArray(length / 2)
            for (i in chars.indices) {
                chars[i] = ((bundle[sections.stringStorage + offset + i * 2].toInt() and 0xFF) or
                    ((bundle[sections.stringStorage + offset + i * 2 + 1].toInt() and 0xFF) shl 8)).toChar()
            }
            strings += String(chars)
        } else {
            val bytes = ByteArray(length)
            bundle.copyInto(bytes, 0, sections.stringStorage + offset, sections.stringStorage + offset + length)
            strings += String(bytes, Charsets.ISO_8859_1)
        }
    }
    return strings
}

private fun alignUp(value: Int, alignment: Int): Int =
    if (value % alignment == 0) value else value + alignment - value % alignment

private fun littleEndianShort(bytes: ByteArray, offset: Int): Int =
    (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

private fun littleEndianInt(bytes: ByteArray, offset: Int): Int =
    (0 until 4).fold(0) { value, index -> value or ((bytes[offset + index].toInt() and 0xFF) shl (8 * index)) }

private fun littleEndianPutInt(bytes: ByteArray, offset: Int, value: Int) {
    for (index in 0 until 4) {
        bytes[offset + index] = ((value shr (8 * index)) and 0xFF).toByte()
    }
}

private const val HEADER_STRUCT_SIZE = 115
private const val VERSION_FIELD = 8
private const val FILE_SIZE_FIELD = 32
private const val FUNCTION_COUNT_FIELD = 40
private const val STRING_KIND_COUNT_FIELD = 44
private const val IDENTIFIER_COUNT_FIELD = 48
private const val STRING_COUNT_FIELD = 52
private const val OVERFLOW_STRING_COUNT_FIELD = 56
private const val STRING_STORAGE_SIZE_FIELD = 60
private const val SMALL_HEADER_SIZE = 12
private const val SMALL_HEADER_OFFSET_MASK = 0x1FF_FFFF // 25 bits
private const val SMALL_HEADER_SIZE_MASK = 0x3FFF // 14 bits
private const val MAX_SMALL_STRING_INDEX = 0xFFFF
private const val FOOTER_LENGTH = 20
private const val LOAD_CONST_STRING_LONG_INDEX_SIZE = 6

private const val SUPPORTED_BYTECODE_VERSION = 98

private const val OPCODE_GET_BY_ID_SHORT = 0x44
private const val OPCODE_GET_BY_ID = 0x45
private const val OPCODE_GET_BY_ID_LONG = 0x46
private const val OPCODE_GET_BY_ID_WITH_RECEIVER_LONG = 0x47
private const val OPCODE_TRY_GET_BY_ID = 0x48
private const val OPCODE_TRY_GET_BY_ID_LONG = 0x49
private const val LOAD_CONST_STRING_LONG_INDEX: Byte = 0x91.toByte()

private const val PROPERTY_INSTALLATION_TIER = "installationTier"
private const val STATE_VERIFIED = "VERIFIED"

/** "Ἑρμῆ" encoded UTF-16BE and read little-endian: the Hermes file magic. */
private val HERMES_MAGIC = byteArrayOf(0xC6.toByte(), 0x1F, 0xBC.toByte(), 0x03, 0xC1.toByte(), 0x03, 0x19, 0x1F)

/**
 * Instruction width in bytes for every Hermes bytecode 98 opcode, indexed by opcode; 0 marks
 * the handful of unassigned slots. Generated from the Hermes instruction definitions hermes-dec
 * ships for version 98.
 */
private val OPCODE_SIZES = intArrayOf(
    1, 6, 10, 11, 2, 3, 8, 10, 4, 4, 3, 4, 4, 3, 3, 8,
    3, 9, 3, 3, 3, 3, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4,
    4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 3, 3,
    4, 4, 5, 5, 3, 4, 3, 4, 5, 4, 5, 4, 5, 2, 2, 3,
    3, 6, 7, 5, 5, 6, 8, 9, 6, 8, 6, 6, 8, 8, 6, 6,
    8, 8, 4, 7, 4, 7, 6, 8, 4, 7, 4, 5, 5, 4, 4, 5,
    4, 4, 6, 5, 4, 5, 5, 6, 5, 6, 4, 4, 4, 5, 5, 6,
    7, 5, 7, 4, 7, 3, 2, 2, 4, 2, 3, 3, 2, 1, 1, 3,
    6, 8, 7, 9, 5, 7, 4, 5, 4, 3, 6, 3, 6, 10, 4, 6,
    4, 6, 2, 2, 2, 2, 2, 2, 3, 2, 3, 3, 3, 3, 6, 4,
    4, 3, 2, 2, 3, 14, 18, 18, 5, 7, 3, 4, 3, 3, 2, 5,
    3, 6, 3, 6, 3, 6, 8, 4, 7, 4, 7, 4, 7, 4, 7, 4,
    7, 4, 7, 4, 7, 4, 7, 4, 7, 4, 7, 4, 7, 4, 7, 4,
    7, 4, 7, 4, 7, 4, 7, 4, 7, 4, 7, 0, 0, 0, 0, 0,
    0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
    0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
)