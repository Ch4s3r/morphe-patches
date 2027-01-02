package app.ch4s3r.patches.napper

import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class HermesPremiumUnlockTest {
    /** The real `getEffectiveNapperEntitlementInfo` bytecode from Napper 6.123.0's bundle. */
    private val entitlementFunction = (
        "890501450205008ff99600b339023d03480603011300450705008ff9860406021008046b0206" +
            "02480303011300860603021008066b03030188030603880204021c000203340300b31a004502" +
            "05038ef9b35d02450405038ef990026195d45004023b06030244040604a0450205038ef96e06" +
            "04060290026195100402b30906450405038ef9d422040202022f0300008fec01005202040045" +
            "0405008ff95202040152020002af233b020305af1d02042f030000565d0800450505008ff952" +
            "0405015204000210020445040205008eb107043b0203057602"
    ).hexBytes()

    /** The real sibling `getNapperEntitlementInfo` bytecode from the same bundle. */
    private val siblingFunction = (
        "890301450203008ff99600b339023d04480604011300450703008ff9860506021008056b0206" +
            "02480404011300860604021008066b04040188040604880205021c000204b31a004502" +
            "03038ef9b36002450403038ef990026195d45304023402003b06020244050604a04504" +
            "03038ef96e0605060490046195100504b30906450503038ef9d422050402042f030000" +
            "8fec010052040500450503008ff9520405015204000276043b020205760202022f030000" +
            "565d0800450303008ff952020301520200027602"
    ).hexBytes()

    private val header = byteArrayOf(
        0xC6.toByte(), 0x1F, 0xBC.toByte(), 0x03, 0xC1.toByte(), 0x03, 0x19, 0x1F, // magic
        0x63, 0x00, 0x00, 0x00, // bytecode version 99
    ) + ByteArray(24) // file checksum field (not verified) + file size field (filled in below)

    private fun syntheticBundle(vararg members: ByteArray): ByteArray {
        val bundle = header + members.flatMap { it.toList() }.toByteArray() + ByteArray(FOOTER_LENGTH)
        littleEndianFileSize(bundle.size).copyInto(bundle, FILE_SIZE_OFFSET)
        return bundle
    }

    private fun littleEndianFileSize(size: Int) = ByteArray(4) { (size shr (8 * it) and 0xFF).toByte() }

    private fun sha1Footer(bundle: ByteArray): ByteArray {
        val digest = MessageDigest.getInstance("SHA-1")
        digest.update(bundle, 0, bundle.size - FOOTER_LENGTH)
        return digest.digest()
    }

    @Test
    fun `flips the isValid seed and retargets the expiration comparison`() {
        val bundle = syntheticBundle(ByteArray(32) { 0x2A }, entitlementFunction, ByteArray(48) { 0x51 })

        val patched = patchNapperHermesBundle(bundle)

        val functionStart = header.size + 32
        val seedIndex = functionStart + 9
        val greaterIndex = functionStart + 0x40
        assertEquals(0x96.toByte(), bundle[seedIndex])
        assertEquals(0x95.toByte(), patched[seedIndex])
        // Greater r0, r2, r3 -> Greater r8, r2, r3 (destination register only).
        assertEquals(0x1c.toByte(), bundle[greaterIndex])
        assertEquals(0x00.toByte(), bundle[greaterIndex + 1])
        assertEquals(0x08.toByte(), patched[greaterIndex + 1])
        assertEquals(bundle.size, patched.size)
        val expectedChanges = setOf(seedIndex, greaterIndex + 1)
        for (index in bundle.indices) {
            if (index !in expectedChanges && index < bundle.size - FOOTER_LENGTH) {
                assertEquals(bundle[index], patched[index], "byte $index changed")
            }
        }
    }

    @Test
    fun `also patches the sibling entitlement function when present`() {
        val bundle = syntheticBundle(siblingFunction, ByteArray(16) { 0x2A }, entitlementFunction)

        val patched = patchNapperHermesBundle(bundle)

        val siblingStart = header.size
        val primaryStart = siblingStart + siblingFunction.size + 16
        for ((start, name) in listOf(siblingStart to "sibling", primaryStart to "primary")) {
            assertEquals(0x95.toByte(), patched[start + 9], "$name seed")
            assertEquals(0x08.toByte(), patched[start + 0x41], "$name greater destination")
        }
    }

    @Test
    fun `patches every occurrence of both functions in one pass`() {
        val bundle = syntheticBundle(entitlementFunction, siblingFunction)

        val patched = patchNapperHermesBundle(bundle)

        assertEquals(0x95.toByte(), patched[header.size + 9])
        assertEquals(0x08.toByte(), patched[header.size + 0x41])
        assertEquals(0x95.toByte(), patched[header.size + entitlementFunction.size + 9])
        assertEquals(0x08.toByte(), patched[header.size + entitlementFunction.size + 0x41])
    }

    @Test
    fun `repairs the Hermes file checksum footer`() {
        val bundle = syntheticBundle(entitlementFunction)

        val patched = patchNapperHermesBundle(bundle)

        assertContentEquals(sha1Footer(patched), patched.copyOfRange(patched.size - FOOTER_LENGTH, patched.size))
    }

    @Test
    fun `throws when the bundle is not Hermes bytecode`() {
        val notHermes = syntheticBundle(entitlementFunction).also { it[0] = 0x00 }

        assertFailsWith<IllegalArgumentException> { patchNapperHermesBundle(notHermes) }
    }

    @Test
    fun `throws when the entitlement function is missing`() {
        val bundle = syntheticBundle(ByteArray(256) { 0x2A })

        assertFailsWith<IllegalArgumentException> { patchNapperHermesBundle(bundle) }
    }

    @Test
    fun `throws when the entitlement function matches more than once`() {
        val bundle = syntheticBundle(entitlementFunction, entitlementFunction)

        assertFailsWith<IllegalArgumentException> { patchNapperHermesBundle(bundle) }
    }

    @Test
    fun `throws when the sibling matches more than once`() {
        val bundle = syntheticBundle(entitlementFunction, siblingFunction, siblingFunction)

        assertFailsWith<IllegalArgumentException> { patchNapperHermesBundle(bundle) }
    }

    private fun String.hexBytes() = chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private companion object {
        const val FOOTER_LENGTH = 20
        const val FILE_SIZE_OFFSET = 0x20
    }
}