package app.ch4s3r.patches.parcels

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import java.security.MessageDigest

class HermesInstallationTierUnlockTest {
    @Test
    fun `rewrites every installationTier read into a VERIFIED constant load`() {
        val bundle = syntheticBundle(
            bodies = listOf(
                // GetById r2, r1, 'installationTier' + LoadConstStringLongIndex r1 + Ret
                b(0x45, 2, 1, 0, TIER_ID, 0) + b(0x91, 1, 7, 0, 0, 0) + b(0x76, 0),
                // GetById r5, r0, 'installationTier' + Ret
                b(0x45, 5, 0, 0, TIER_ID, 0) + b(0x76, 0),
            ),
        )

        val patched = patchHermesInstallationTier(bundle)

        val reads = findInstallationTierReads(patched, HermesHeader.read(patched))
        assertEquals(0, reads.size)

        val firstSite = LAYOUT.starts[0]
        assertEquals(0x91.toByte(), patched[firstSite])
        assertEquals(2.toByte(), patched[firstSite + 1]) // destination register preserved
        assertEquals(VERIFIED_ID.toByte(), patched[firstSite + 2])
        assertEquals(0.toByte(), patched[firstSite + 3])
        assertEquals(0.toByte(), patched[firstSite + 4])
        assertEquals(0.toByte(), patched[firstSite + 5])

        val secondSite = LAYOUT.starts[1]
        assertEquals(0x91.toByte(), patched[secondSite])
        assertEquals(5.toByte(), patched[secondSite + 1])

        assertFooterValid(patched)
    }

    @Test
    fun `fails loudly on a non-Hermes bundle`() {
        val bundle = syntheticBundle(bodies = listOf(b(0x45, 2, 1, 0, TIER_ID, 0) + b(0x76, 0)))
        bundle[0] = 0x00
        assertFailsWithMessage(bundle, "bad magic")
    }

    @Test
    fun `fails loudly on an unsupported bytecode version`() {
        val bundle = syntheticBundle(bodies = listOf(b(0x45, 2, 1, 0, TIER_ID, 0) + b(0x76, 0)))
        littleEndianPut(bundle, VERSION, 97)
        assertFailsWithMessage(bundle, "bytecode version 97")
    }

    @Test
    fun `fails loudly when the VERIFIED string is missing`() {
        val bundle = syntheticBundle(
            bodies = listOf(b(0x45, 2, 1, 0, TIER_ID, 0) + b(0x76, 0)),
            strings = listOf(PROPERTY),
        )
        assertFailsWithMessage(bundle, "No 'VERIFIED' string")
    }

    @Test
    fun `fails loudly when no read site exists`() {
        val bundle = syntheticBundle(bodies = listOf(b(0x76, 0)))
        assertFailsWithMessage(bundle, "No reads of 'installationTier'")
    }

    @Test
    fun `fails loudly on an unknown opcode`() {
        val bundle = syntheticBundle(bodies = listOf(b(0x45, 2, 1, 0, TIER_ID, 0) + b(0xFB)))
        assertFailsWithMessage(bundle, "Unknown Hermes opcode 0xFB")
    }

    @Test
    fun `fails loudly when the read goes through a wide opcode`() {
        // GetByIdLong r2, r1, idx32 = installationTier
        val bundle = syntheticBundle(
            bodies = listOf(
                b(0x46, 2, 1, 0) + intLE(TIER_ID) + b(0x76, 0),
            ),
        )
        assertFailsWithMessage(bundle, "same-width replacement is not implemented yet")
    }

    @Test
    fun `TryGetById sites are rewritten too`() {
        val bundle = syntheticBundle(
            bodies = listOf(
                b(0x48, 3, 1, 0, TIER_ID, 0) + b(0x76, 0),
            ),
        )
        val patched = patchHermesInstallationTier(bundle)
        val site = LAYOUT.starts[0]
        assertEquals(0x91.toByte(), patched[site])
        assertEquals(3.toByte(), patched[site + 1])
        assertFooterValid(patched)
    }

    private fun assertFailsWithMessage(bundle: ByteArray, fragment: String) {
        val message = try {
            patchHermesInstallationTier(bundle)
            error("expected patchHermesInstallationTier to throw")
        } catch (e: IllegalArgumentException) {
            e.message ?: ""
        }
        assertTrue(message.contains(fragment), "'$fragment' not in '$message'")
    }

    private fun assertFooterValid(bundle: ByteArray) {
        val digest = MessageDigest.getInstance("SHA-1")
        digest.update(bundle, 0, bundle.size - 20)
        val expected = digest.digest()
        for (i in 0 until 20) {
            assertEquals(expected[i], bundle[bundle.size - 20 + i])
        }
    }

    private companion object {
        const val PROPERTY = "installationTier"
        const val TIER_ID = 0
        const val VERIFIED_ID = 1
        const val VERSION = 8
        const val SMALL_HEADER = 12

        fun b(vararg values: Int): ByteArray =
            ByteArray(values.size) { values[it].toByte() }

        fun intLE(value: Int): ByteArray = b(value, value shr 8, value shr 16, value shr 24)

        fun littleEndianPut(bytes: ByteArray, offset: Int, value: Int) {
            intLE(value).copyInto(bytes, offset)
        }

        /** Absolute body positions of the synthetic bundle, filled in by the builder. */
        lateinit var LAYOUT: Layout

        class Layout(val starts: List<Int>)

        /**
         * Assembles a minimal Hermes bytecode 98 file: header, [bodies] as small-header
         * functions, and a string table ('installationTier', 'VERIFIED' by default).
         */
        fun syntheticBundle(
            bodies: List<ByteArray>,
            strings: List<String> = listOf(PROPERTY, "VERIFIED"),
        ): ByteArray {
            val functionTable = 128 // header struct (115B) padded to a 32-byte boundary
            var position = alignUp(functionTable + bodies.size * SMALL_HEADER, 4)
            val stringKinds = position.also { position = alignUp(it + 4, 4) }
            val smallStringTable = position.also { position = alignUp(it + strings.size * 4, 4) }
            val stringStorage = position
            val storage = StringBuilder()
            val entries = strings.map { string ->
                val offset = storage.length
                storage.append(string)
                // ms-packed bitfields: isUTF16 bit 0, offset bits 1-23, length bits 24-31.
                ((offset and 0x7F_FFFF) shl 1) or ((string.length and 0xFF) shl 24)
            }
            val storageBytes = storage.toString().toByteArray(Charsets.ISO_8859_1)

            // Function code lives after all metadata sections, like the real file layout.
            val starts = mutableListOf<Int>()
            var codeCursor = alignUp(stringStorage + storageBytes.size, 4)
            for (body in bodies) {
                starts += codeCursor
                codeCursor += body.size
            }
            LAYOUT = Layout(starts)

            val fileSize = codeCursor + 20
            val header = ByteArray(115)
            b(0xC6, 0x1F, 0xBC, 0x03, 0xC1, 0x03, 0x19, 0x1F).copyInto(header, 0)
            intLE(98).copyInto(header, VERSION)
            intLE(fileSize).copyInto(header, 32)
            intLE(bodies.size).copyInto(header, 40) // functionCount
            intLE(1).copyInto(header, 44) // stringKindCount: one run-length entry
            intLE(0).copyInto(header, 48) // identifierCount
            intLE(strings.size).copyInto(header, 52) // stringCount
            intLE(0).copyInto(header, 56) // overflowStringCount
            intLE(storageBytes.size).copyInto(header, 60) // stringStorageSize

            val bundle = ByteArray(fileSize)
            header.copyInto(bundle, 0)
            bodies.forEachIndexed { index, body ->
                val headerStart = functionTable + index * SMALL_HEADER
                // word0: code offset (25 bits); word1: bytecode size (14 bits)
                intLE(starts[index] and 0x01FF_FFFF).copyInto(bundle, headerStart)
                intLE(body.size and 0x0000_3FFF).copyInto(bundle, headerStart + 4)
                body.copyInto(bundle, starts[index])
            }
            intLE(strings.size).copyInto(bundle, stringKinds) // count, kind 0
            entries.forEachIndexed { index, entry ->
                intLE(entry).copyInto(bundle, smallStringTable + index * 4)
            }
            storageBytes.copyInto(bundle, stringStorage)

            val digest = MessageDigest.getInstance("SHA-1")
            digest.update(bundle, 0, fileSize - 20)
            digest.digest().copyInto(bundle, fileSize - 20)
            return bundle
        }

        fun alignUp(value: Int, alignment: Int): Int =
            if (value % alignment == 0) value else value + alignment - value % alignment
    }
}