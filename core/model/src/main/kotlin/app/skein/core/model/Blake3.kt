// BLAKE3-256, pure Kotlin/JVM — zero-allocation register-based compression
// (skein-gg11.17).
//
// Why a hand-rolled implementation rather than a dependency: `:core:model`
// is the one module every process (`:app`, `:inference-service`,
// `:embedder-service`, `:testing`) can depend on, it must stay pure
// Kotlin/JVM (see the module's `app.skein.guard.isolation` plugin), and
// the project pins every artifact in `gradle/verification-metadata.xml`
// with no network fetch during a build.
//
// Scope: unkeyed hashing with the default 32-byte output only, pinned by
// the official BLAKE3 test vectors in `Blake3Test`.

package app.skein.core.model

/**
 * BLAKE3-256 over byte arrays, [java.nio.ByteBuffer]s, and streaming chunks.
 *
 * Keeps all 16 compression state words and 16 message words in local `Int`
 * registers with unrolled rounds and flat reusable buffers so hashing multi-GB
 * model files allocates zero heap objects per block/chunk.
 */
public object Blake3 {
    private const val BLOCK_LEN: Int = 64
    private const val CHUNK_LEN: Int = 1024

    private const val CHUNK_START: Int = 1
    private const val CHUNK_END: Int = 1 shl 1
    private const val PARENT: Int = 1 shl 2
    private const val ROOT: Int = 1 shl 3

    private const val IV0: Int = 0x6A09E667
    private const val IV1: Int = 0xBB67AE85L.toInt()
    private const val IV2: Int = 0x3C6EF372
    private const val IV3: Int = 0xA54FF53AL.toInt()
    private const val IV4: Int = 0x510E527F
    private const val IV5: Int = 0x9B05688CL.toInt()
    private const val IV6: Int = 0x1F83D9AB
    private const val IV7: Int = 0x5BE0CD19

    /** 1 MiB copies out of a mapped region — see [hexDigest]. */
    private const val HEX_DIGEST_CHUNK: Int = 1024 * 1024

    /** 32-byte BLAKE3 digest of [input]. */
    public fun hash(input: ByteArray): ByteArray = Hasher().update(input).digest()

    /** Lowercase hex of [hash] — 64 characters. */
    public fun hex(input: ByteArray): String = toHex(hash(input))

    /** Lowercase hex BLAKE3-256 of [input]'s UTF-8 bytes. */
    public fun hexUtf8(input: String): String = hex(input.toByteArray(Charsets.UTF_8))

    /** Lowercase hex encoding of [bytes]. */
    public fun toHex(bytes: ByteArray): String = Hex.encode(bytes)

    /**
     * Lowercase hex BLAKE3-256 over every REMAINING byte of [buffer], without
     * disturbing its position.
     */
    public fun hexDigest(buffer: java.nio.ByteBuffer): String {
        val hasher = Hasher()
        val view = buffer.duplicate()
        val scratch = ByteArray(minOf(view.remaining().coerceAtLeast(1), HEX_DIGEST_CHUNK))
        while (view.hasRemaining()) {
            val n = minOf(scratch.size, view.remaining())
            view.get(scratch, 0, n)
            hasher.update(scratch, 0, n)
        }
        return toHex(hasher.digest())
    }

    // ------------------------------------------------------------------
    // Zero-allocation register-based compression core
    // ------------------------------------------------------------------

    private fun readLeInt(
        bytes: ByteArray,
        offset: Int,
    ): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)

    /**
     * Compresses 16 message words (`m0..m15`) with chaining value at
     * `cv[cvOff..cvOff+7]` and writes the resulting 8 chaining-value words
     * to `out[outOff..outOff+7]` (supports `out === cv && outOff == cvOff`).
     */
    @Suppress("LongParameterList", "LongMethod")
    private fun compressWordsToCv(
        cv: IntArray,
        cvOff: Int,
        m0: Int,
        m1: Int,
        m2: Int,
        m3: Int,
        m4: Int,
        m5: Int,
        m6: Int,
        m7: Int,
        m8: Int,
        m9: Int,
        m10: Int,
        m11: Int,
        m12: Int,
        m13: Int,
        m14: Int,
        m15: Int,
        counter: Long,
        blockLen: Int,
        flags: Int,
        out: IntArray,
        outOff: Int,
    ) {
        var s0 = cv[cvOff]
        var s1 = cv[cvOff + 1]
        var s2 = cv[cvOff + 2]
        var s3 = cv[cvOff + 3]
        var s4 = cv[cvOff + 4]
        var s5 = cv[cvOff + 5]
        var s6 = cv[cvOff + 6]
        var s7 = cv[cvOff + 7]
        var s8 = IV0
        var s9 = IV1
        var s10 = IV2
        var s11 = IV3
        var s12 = counter.toInt()
        var s13 = (counter ushr 32).toInt()
        var s14 = blockLen
        var s15 = flags

        // Round 0: 0,1,2,3,4,5,6,7,8,9,10,11,12,13,14,15
        s0 = s0 + s4 + m0
        s12 = Integer.rotateRight(s12 xor s0, 16)
        s8 += s12
        s4 = Integer.rotateRight(s4 xor s8, 12)
        s0 = s0 + s4 + m1
        s12 = Integer.rotateRight(s12 xor s0, 8)
        s8 += s12
        s4 = Integer.rotateRight(s4 xor s8, 7)
        s1 = s1 + s5 + m2
        s13 = Integer.rotateRight(s13 xor s1, 16)
        s9 += s13
        s5 = Integer.rotateRight(s5 xor s9, 12)
        s1 = s1 + s5 + m3
        s13 = Integer.rotateRight(s13 xor s1, 8)
        s9 += s13
        s5 = Integer.rotateRight(s5 xor s9, 7)
        s2 = s2 + s6 + m4
        s14 = Integer.rotateRight(s14 xor s2, 16)
        s10 += s14
        s6 =
            Integer.rotateRight(s6 xor s10, 12)
        s2 = s2 + s6 + m5
        s14 = Integer.rotateRight(s14 xor s2, 8)
        s10 += s14
        s6 = Integer.rotateRight(s6 xor s10, 7)
        s3 = s3 + s7 + m6
        s15 = Integer.rotateRight(s15 xor s3, 16)
        s11 += s15
        s7 =
            Integer.rotateRight(s7 xor s11, 12)
        s3 = s3 + s7 + m7
        s15 = Integer.rotateRight(s15 xor s3, 8)
        s11 += s15
        s7 = Integer.rotateRight(s7 xor s11, 7)
        s0 = s0 + s5 + m8
        s15 = Integer.rotateRight(s15 xor s0, 16)
        s10 += s15
        s5 =
            Integer.rotateRight(s5 xor s10, 12)
        s0 = s0 + s5 + m9
        s15 = Integer.rotateRight(s15 xor s0, 8)
        s10 += s15
        s5 = Integer.rotateRight(s5 xor s10, 7)
        s1 = s1 + s6 + m10
        s12 = Integer.rotateRight(s12 xor s1, 16)
        s11 += s12
        s6 =
            Integer.rotateRight(s6 xor s11, 12)
        s1 = s1 + s6 + m11
        s12 = Integer.rotateRight(s12 xor s1, 8)
        s11 += s12
        s6 =
            Integer.rotateRight(s6 xor s11, 7)
        s2 = s2 + s7 + m12
        s13 = Integer.rotateRight(s13 xor s2, 16)
        s8 += s13
        s7 =
            Integer.rotateRight(s7 xor s8, 12)
        s2 = s2 + s7 + m13
        s13 = Integer.rotateRight(s13 xor s2, 8)
        s8 += s13
        s7 = Integer.rotateRight(s7 xor s8, 7)
        s3 = s3 + s4 + m14
        s14 = Integer.rotateRight(s14 xor s3, 16)
        s9 += s14
        s4 =
            Integer.rotateRight(s4 xor s9, 12)
        s3 = s3 + s4 + m15
        s14 = Integer.rotateRight(s14 xor s3, 8)
        s9 += s14
        s4 = Integer.rotateRight(s4 xor s9, 7)

        // Round 1: 2,6,3,10,7,0,4,13,1,11,12,5,9,14,15,8
        s0 = s0 + s4 + m2
        s12 = Integer.rotateRight(s12 xor s0, 16)
        s8 += s12
        s4 = Integer.rotateRight(s4 xor s8, 12)
        s0 = s0 + s4 + m6
        s12 = Integer.rotateRight(s12 xor s0, 8)
        s8 += s12
        s4 = Integer.rotateRight(s4 xor s8, 7)
        s1 = s1 + s5 + m3
        s13 = Integer.rotateRight(s13 xor s1, 16)
        s9 += s13
        s5 = Integer.rotateRight(s5 xor s9, 12)
        s1 = s1 + s5 + m10
        s13 = Integer.rotateRight(s13 xor s1, 8)
        s9 += s13
        s5 = Integer.rotateRight(s5 xor s9, 7)
        s2 = s2 + s6 + m7
        s14 = Integer.rotateRight(s14 xor s2, 16)
        s10 += s14
        s6 =
            Integer.rotateRight(s6 xor s10, 12)
        s2 = s2 + s6 + m0
        s14 = Integer.rotateRight(s14 xor s2, 8)
        s10 += s14
        s6 = Integer.rotateRight(s6 xor s10, 7)
        s3 = s3 + s7 + m4
        s15 = Integer.rotateRight(s15 xor s3, 16)
        s11 += s15
        s7 =
            Integer.rotateRight(s7 xor s11, 12)
        s3 = s3 + s7 + m13
        s15 = Integer.rotateRight(s15 xor s3, 8)
        s11 += s15
        s7 =
            Integer.rotateRight(s7 xor s11, 7)
        s0 = s0 + s5 + m1
        s15 = Integer.rotateRight(s15 xor s0, 16)
        s10 += s15
        s5 =
            Integer.rotateRight(s5 xor s10, 12)
        s0 = s0 + s5 + m11
        s15 = Integer.rotateRight(s15 xor s0, 8)
        s10 += s15
        s5 =
            Integer.rotateRight(s5 xor s10, 7)
        s1 = s1 + s6 + m12
        s12 = Integer.rotateRight(s12 xor s1, 16)
        s11 += s12
        s6 =
            Integer.rotateRight(s6 xor s11, 12)
        s1 = s1 + s6 + m5
        s12 = Integer.rotateRight(s12 xor s1, 8)
        s11 += s12
        s6 = Integer.rotateRight(s6 xor s11, 7)
        s2 = s2 + s7 + m9
        s13 = Integer.rotateRight(s13 xor s2, 16)
        s8 += s13
        s7 = Integer.rotateRight(s7 xor s8, 12)
        s2 = s2 + s7 + m14
        s13 = Integer.rotateRight(s13 xor s2, 8)
        s8 += s13
        s7 = Integer.rotateRight(s7 xor s8, 7)
        s3 = s3 + s4 + m15
        s14 = Integer.rotateRight(s14 xor s3, 16)
        s9 += s14
        s4 =
            Integer.rotateRight(s4 xor s9, 12)
        s3 = s3 + s4 + m8
        s14 = Integer.rotateRight(s14 xor s3, 8)
        s9 += s14
        s4 = Integer.rotateRight(s4 xor s9, 7)

        // Round 2: 3,4,10,12,13,2,7,14,6,5,9,0,11,15,8,1
        s0 = s0 + s4 + m3
        s12 = Integer.rotateRight(s12 xor s0, 16)
        s8 += s12
        s4 = Integer.rotateRight(s4 xor s8, 12)
        s0 = s0 + s4 + m4
        s12 = Integer.rotateRight(s12 xor s0, 8)
        s8 += s12
        s4 = Integer.rotateRight(s4 xor s8, 7)
        s1 = s1 + s5 + m10
        s13 = Integer.rotateRight(s13 xor s1, 16)
        s9 += s13
        s5 =
            Integer.rotateRight(s5 xor s9, 12)
        s1 = s1 + s5 + m12
        s13 = Integer.rotateRight(s13 xor s1, 8)
        s9 += s13
        s5 = Integer.rotateRight(s5 xor s9, 7)
        s2 = s2 + s6 + m13
        s14 = Integer.rotateRight(s14 xor s2, 16)
        s10 += s14
        s6 =
            Integer.rotateRight(s6 xor s10, 12)
        s2 = s2 + s6 + m2
        s14 = Integer.rotateRight(s14 xor s2, 8)
        s10 += s14
        s6 = Integer.rotateRight(s6 xor s10, 7)
        s3 = s3 + s7 + m7
        s15 = Integer.rotateRight(s15 xor s3, 16)
        s11 += s15
        s7 =
            Integer.rotateRight(s7 xor s11, 12)
        s3 = s3 + s7 + m14
        s15 = Integer.rotateRight(s15 xor s3, 8)
        s11 += s15
        s7 =
            Integer.rotateRight(s7 xor s11, 7)
        s0 = s0 + s5 + m6
        s15 = Integer.rotateRight(s15 xor s0, 16)
        s10 += s15
        s5 =
            Integer.rotateRight(s5 xor s10, 12)
        s0 = s0 + s5 + m5
        s15 = Integer.rotateRight(s15 xor s0, 8)
        s10 += s15
        s5 = Integer.rotateRight(s5 xor s10, 7)
        s1 = s1 + s6 + m9
        s12 = Integer.rotateRight(s12 xor s1, 16)
        s11 += s12
        s6 =
            Integer.rotateRight(s6 xor s11, 12)
        s1 = s1 + s6 + m0
        s12 = Integer.rotateRight(s12 xor s1, 8)
        s11 += s12
        s6 = Integer.rotateRight(s6 xor s11, 7)
        s2 = s2 + s7 + m11
        s13 = Integer.rotateRight(s13 xor s2, 16)
        s8 += s13
        s7 =
            Integer.rotateRight(s7 xor s8, 12)
        s2 = s2 + s7 + m15
        s13 = Integer.rotateRight(s13 xor s2, 8)
        s8 += s13
        s7 = Integer.rotateRight(s7 xor s8, 7)
        s3 = s3 + s4 + m8
        s14 = Integer.rotateRight(s14 xor s3, 16)
        s9 += s14
        s4 = Integer.rotateRight(s4 xor s9, 12)
        s3 = s3 + s4 + m1
        s14 = Integer.rotateRight(s14 xor s3, 8)
        s9 += s14
        s4 = Integer.rotateRight(s4 xor s9, 7)

        // Round 3: 10,7,12,9,14,3,13,15,4,0,11,2,5,8,1,6
        s0 = s0 + s4 + m10
        s12 = Integer.rotateRight(s12 xor s0, 16)
        s8 += s12
        s4 =
            Integer.rotateRight(s4 xor s8, 12)
        s0 = s0 + s4 + m7
        s12 = Integer.rotateRight(s12 xor s0, 8)
        s8 += s12
        s4 = Integer.rotateRight(s4 xor s8, 7)
        s1 = s1 + s5 + m12
        s13 = Integer.rotateRight(s13 xor s1, 16)
        s9 += s13
        s5 =
            Integer.rotateRight(s5 xor s9, 12)
        s1 = s1 + s5 + m9
        s13 = Integer.rotateRight(s13 xor s1, 8)
        s9 += s13
        s5 = Integer.rotateRight(s5 xor s9, 7)
        s2 = s2 + s6 + m14
        s14 = Integer.rotateRight(s14 xor s2, 16)
        s10 += s14
        s6 =
            Integer.rotateRight(s6 xor s10, 12)
        s2 = s2 + s6 + m3
        s14 = Integer.rotateRight(s14 xor s2, 8)
        s10 += s14
        s6 = Integer.rotateRight(s6 xor s10, 7)
        s3 = s3 + s7 + m13
        s15 = Integer.rotateRight(s15 xor s3, 16)
        s11 += s15
        s7 =
            Integer.rotateRight(s7 xor s11, 12)
        s3 = s3 + s7 + m15
        s15 = Integer.rotateRight(s15 xor s3, 8)
        s11 += s15
        s7 =
            Integer.rotateRight(s7 xor s11, 7)
        s0 = s0 + s5 + m4
        s15 = Integer.rotateRight(s15 xor s0, 16)
        s10 += s15
        s5 =
            Integer.rotateRight(s5 xor s10, 12)
        s0 = s0 + s5 + m0
        s15 = Integer.rotateRight(s15 xor s0, 8)
        s10 += s15
        s5 = Integer.rotateRight(s5 xor s10, 7)
        s1 = s1 + s6 + m11
        s12 = Integer.rotateRight(s12 xor s1, 16)
        s11 += s12
        s6 =
            Integer.rotateRight(s6 xor s11, 12)
        s1 = s1 + s6 + m2
        s12 = Integer.rotateRight(s12 xor s1, 8)
        s11 += s12
        s6 = Integer.rotateRight(s6 xor s11, 7)
        s2 = s2 + s7 + m5
        s13 = Integer.rotateRight(s13 xor s2, 16)
        s8 += s13
        s7 = Integer.rotateRight(s7 xor s8, 12)
        s2 = s2 + s7 + m8
        s13 = Integer.rotateRight(s13 xor s2, 8)
        s8 += s13
        s7 = Integer.rotateRight(s7 xor s8, 7)
        s3 = s3 + s4 + m1
        s14 = Integer.rotateRight(s14 xor s3, 16)
        s9 += s14
        s4 = Integer.rotateRight(s4 xor s9, 12)
        s3 = s3 + s4 + m6
        s14 = Integer.rotateRight(s14 xor s3, 8)
        s9 += s14
        s4 = Integer.rotateRight(s4 xor s9, 7)

        // Round 4: 12,13,9,11,15,10,14,8,7,2,5,3,0,1,6,4
        s0 = s0 + s4 + m12
        s12 = Integer.rotateRight(s12 xor s0, 16)
        s8 += s12
        s4 =
            Integer.rotateRight(s4 xor s8, 12)
        s0 = s0 + s4 + m13
        s12 = Integer.rotateRight(s12 xor s0, 8)
        s8 += s12
        s4 = Integer.rotateRight(s4 xor s8, 7)
        s1 = s1 + s5 + m9
        s13 = Integer.rotateRight(s13 xor s1, 16)
        s9 += s13
        s5 = Integer.rotateRight(s5 xor s9, 12)
        s1 = s1 + s5 + m11
        s13 = Integer.rotateRight(s13 xor s1, 8)
        s9 += s13
        s5 = Integer.rotateRight(s5 xor s9, 7)
        s2 = s2 + s6 + m15
        s14 = Integer.rotateRight(s14 xor s2, 16)
        s10 += s14
        s6 =
            Integer.rotateRight(s6 xor s10, 12)
        s2 = s2 + s6 + m10
        s14 = Integer.rotateRight(s14 xor s2, 8)
        s10 += s14
        s6 =
            Integer.rotateRight(s6 xor s10, 7)
        s3 = s3 + s7 + m14
        s15 = Integer.rotateRight(s15 xor s3, 16)
        s11 += s15
        s7 =
            Integer.rotateRight(s7 xor s11, 12)
        s3 = s3 + s7 + m8
        s15 = Integer.rotateRight(s15 xor s3, 8)
        s11 += s15
        s7 = Integer.rotateRight(s7 xor s11, 7)
        s0 = s0 + s5 + m7
        s15 = Integer.rotateRight(s15 xor s0, 16)
        s10 += s15
        s5 =
            Integer.rotateRight(s5 xor s10, 12)
        s0 = s0 + s5 + m2
        s15 = Integer.rotateRight(s15 xor s0, 8)
        s10 += s15
        s5 = Integer.rotateRight(s5 xor s10, 7)
        s1 = s1 + s6 + m5
        s12 = Integer.rotateRight(s12 xor s1, 16)
        s11 += s12
        s6 =
            Integer.rotateRight(s6 xor s11, 12)
        s1 = s1 + s6 + m3
        s12 = Integer.rotateRight(s12 xor s1, 8)
        s11 += s12
        s6 = Integer.rotateRight(s6 xor s11, 7)
        s2 = s2 + s7 + m0
        s13 = Integer.rotateRight(s13 xor s2, 16)
        s8 += s13
        s7 = Integer.rotateRight(s7 xor s8, 12)
        s2 = s2 + s7 + m1
        s13 = Integer.rotateRight(s13 xor s2, 8)
        s8 += s13
        s7 = Integer.rotateRight(s7 xor s8, 7)
        s3 = s3 + s4 + m6
        s14 = Integer.rotateRight(s14 xor s3, 16)
        s9 += s14
        s4 = Integer.rotateRight(s4 xor s9, 12)
        s3 = s3 + s4 + m4
        s14 = Integer.rotateRight(s14 xor s3, 8)
        s9 += s14
        s4 = Integer.rotateRight(s4 xor s9, 7)

        // Round 5: 9,14,11,5,8,12,15,1,13,3,0,10,2,6,4,7
        s0 = s0 + s4 + m9
        s12 = Integer.rotateRight(s12 xor s0, 16)
        s8 += s12
        s4 = Integer.rotateRight(s4 xor s8, 12)
        s0 = s0 + s4 + m14
        s12 = Integer.rotateRight(s12 xor s0, 8)
        s8 += s12
        s4 = Integer.rotateRight(s4 xor s8, 7)
        s1 = s1 + s5 + m11
        s13 = Integer.rotateRight(s13 xor s1, 16)
        s9 += s13
        s5 =
            Integer.rotateRight(s5 xor s9, 12)
        s1 = s1 + s5 + m5
        s13 = Integer.rotateRight(s13 xor s1, 8)
        s9 += s13
        s5 = Integer.rotateRight(s5 xor s9, 7)
        s2 = s2 + s6 + m8
        s14 = Integer.rotateRight(s14 xor s2, 16)
        s10 += s14
        s6 =
            Integer.rotateRight(s6 xor s10, 12)
        s2 = s2 + s6 + m12
        s14 = Integer.rotateRight(s14 xor s2, 8)
        s10 += s14
        s6 =
            Integer.rotateRight(s6 xor s10, 7)
        s3 = s3 + s7 + m15
        s15 = Integer.rotateRight(s15 xor s3, 16)
        s11 += s15
        s7 =
            Integer.rotateRight(s7 xor s11, 12)
        s3 = s3 + s7 + m1
        s15 = Integer.rotateRight(s15 xor s3, 8)
        s11 += s15
        s7 = Integer.rotateRight(s7 xor s11, 7)
        s0 = s0 + s5 + m13
        s15 = Integer.rotateRight(s15 xor s0, 16)
        s10 += s15
        s5 =
            Integer.rotateRight(s5 xor s10, 12)
        s0 = s0 + s5 + m3
        s15 = Integer.rotateRight(s15 xor s0, 8)
        s10 += s15
        s5 = Integer.rotateRight(s5 xor s10, 7)
        s1 = s1 + s6 + m0
        s12 = Integer.rotateRight(s12 xor s1, 16)
        s11 += s12
        s6 =
            Integer.rotateRight(s6 xor s11, 12)
        s1 = s1 + s6 + m10
        s12 = Integer.rotateRight(s12 xor s1, 8)
        s11 += s12
        s6 =
            Integer.rotateRight(s6 xor s11, 7)
        s2 = s2 + s7 + m2
        s13 = Integer.rotateRight(s13 xor s2, 16)
        s8 += s13
        s7 = Integer.rotateRight(s7 xor s8, 12)
        s2 = s2 + s7 + m6
        s13 = Integer.rotateRight(s13 xor s2, 8)
        s8 += s13
        s7 = Integer.rotateRight(s7 xor s8, 7)
        s3 = s3 + s4 + m4
        s14 = Integer.rotateRight(s14 xor s3, 16)
        s9 += s14
        s4 = Integer.rotateRight(s4 xor s9, 12)
        s3 = s3 + s4 + m7
        s14 = Integer.rotateRight(s14 xor s3, 8)
        s9 += s14
        s4 = Integer.rotateRight(s4 xor s9, 7)

        // Round 6: 11,15,5,0,1,9,8,6,14,10,2,12,3,4,7,13
        s0 = s0 + s4 + m11
        s12 = Integer.rotateRight(s12 xor s0, 16)
        s8 += s12
        s4 =
            Integer.rotateRight(s4 xor s8, 12)
        s0 = s0 + s4 + m15
        s12 = Integer.rotateRight(s12 xor s0, 8)
        s8 += s12
        s4 = Integer.rotateRight(s4 xor s8, 7)
        s1 = s1 + s5 + m5
        s13 = Integer.rotateRight(s13 xor s1, 16)
        s9 += s13
        s5 = Integer.rotateRight(s5 xor s9, 12)
        s1 = s1 + s5 + m0
        s13 = Integer.rotateRight(s13 xor s1, 8)
        s9 += s13
        s5 = Integer.rotateRight(s5 xor s9, 7)
        s2 = s2 + s6 + m1
        s14 = Integer.rotateRight(s14 xor s2, 16)
        s10 += s14
        s6 =
            Integer.rotateRight(s6 xor s10, 12)
        s2 = s2 + s6 + m9
        s14 = Integer.rotateRight(s14 xor s2, 8)
        s10 += s14
        s6 = Integer.rotateRight(s6 xor s10, 7)
        s3 = s3 + s7 + m8
        s15 = Integer.rotateRight(s15 xor s3, 16)
        s11 += s15
        s7 =
            Integer.rotateRight(s7 xor s11, 12)
        s3 = s3 + s7 + m6
        s15 = Integer.rotateRight(s15 xor s3, 8)
        s11 += s15
        s7 = Integer.rotateRight(s7 xor s11, 7)
        s0 = s0 + s5 + m14
        s15 = Integer.rotateRight(s15 xor s0, 16)
        s10 += s15
        s5 =
            Integer.rotateRight(s5 xor s10, 12)
        s0 = s0 + s5 + m10
        s15 = Integer.rotateRight(s15 xor s0, 8)
        s10 += s15
        s5 =
            Integer.rotateRight(s5 xor s10, 7)
        s1 = s1 + s6 + m2
        s12 = Integer.rotateRight(s12 xor s1, 16)
        s11 += s12
        s6 =
            Integer.rotateRight(s6 xor s11, 12)
        s1 = s1 + s6 + m12
        s12 = Integer.rotateRight(s12 xor s1, 8)
        s11 += s12
        s6 =
            Integer.rotateRight(s6 xor s11, 7)
        s2 = s2 + s7 + m3
        s13 = Integer.rotateRight(s13 xor s2, 16)
        s8 += s13
        s7 = Integer.rotateRight(s7 xor s8, 12)
        s2 = s2 + s7 + m4
        s13 = Integer.rotateRight(s13 xor s2, 8)
        s8 += s13
        s7 = Integer.rotateRight(s7 xor s8, 7)
        s3 = s3 + s4 + m7
        s14 = Integer.rotateRight(s14 xor s3, 16)
        s9 += s14
        s4 = Integer.rotateRight(s4 xor s9, 12)
        s3 = s3 + s4 + m13
        s14 = Integer.rotateRight(s14 xor s3, 8)
        s9 += s14
        s4 = Integer.rotateRight(s4 xor s9, 7)

        out[outOff] = s0 xor s8
        out[outOff + 1] = s1 xor s9
        out[outOff + 2] = s2 xor s10
        out[outOff + 3] = s3 xor s11
        out[outOff + 4] = s4 xor s12
        out[outOff + 5] = s5 xor s13
        out[outOff + 6] = s6 xor s14
        out[outOff + 7] = s7 xor s15
    }

    private fun compressBlockBytes(
        cv: IntArray,
        cvOff: Int,
        block: ByteArray,
        blockOff: Int,
        counter: Long,
        blockLen: Int,
        flags: Int,
        out: IntArray,
        outOff: Int,
    ) {
        compressWordsToCv(
            cv = cv,
            cvOff = cvOff,
            m0 = readLeInt(block, blockOff),
            m1 = readLeInt(block, blockOff + 4),
            m2 = readLeInt(block, blockOff + 8),
            m3 = readLeInt(block, blockOff + 12),
            m4 = readLeInt(block, blockOff + 16),
            m5 = readLeInt(block, blockOff + 20),
            m6 = readLeInt(block, blockOff + 24),
            m7 = readLeInt(block, blockOff + 28),
            m8 = readLeInt(block, blockOff + 32),
            m9 = readLeInt(block, blockOff + 36),
            m10 = readLeInt(block, blockOff + 40),
            m11 = readLeInt(block, blockOff + 44),
            m12 = readLeInt(block, blockOff + 48),
            m13 = readLeInt(block, blockOff + 52),
            m14 = readLeInt(block, blockOff + 56),
            m15 = readLeInt(block, blockOff + 60),
            counter = counter,
            blockLen = blockLen,
            flags = flags,
            out = out,
            outOff = outOff,
        )
    }

    private val IV: IntArray = intArrayOf(IV0, IV1, IV2, IV3, IV4, IV5, IV6, IV7)

    private fun compressParent(
        left: IntArray,
        leftOff: Int,
        right: IntArray,
        rightOff: Int,
        flags: Int,
        out: IntArray,
        outOff: Int,
    ) {
        compressWordsToCv(
            cv = IV,
            cvOff = 0,
            m0 = left[leftOff],
            m1 = left[leftOff + 1],
            m2 = left[leftOff + 2],
            m3 = left[leftOff + 3],
            m4 = left[leftOff + 4],
            m5 = left[leftOff + 5],
            m6 = left[leftOff + 6],
            m7 = left[leftOff + 7],
            m8 = right[rightOff],
            m9 = right[rightOff + 1],
            m10 = right[rightOff + 2],
            m11 = right[rightOff + 3],
            m12 = right[rightOff + 4],
            m13 = right[rightOff + 5],
            m14 = right[rightOff + 6],
            m15 = right[rightOff + 7],
            counter = 0L,
            blockLen = BLOCK_LEN,
            flags = flags,
            out = out,
            outOff = outOff,
        )
    }

    /** Compresses a complete 1024-byte chunk directly from [input] at [offset] into `out[outOff..outOff+7]`. */
    private fun compressFullChunk(
        input: ByteArray,
        offset: Int,
        chunkCounter: Long,
        out: IntArray,
        outOff: Int,
    ) {
        // Block 0 (CHUNK_START)
        compressBlockBytes(IV, 0, input, offset, chunkCounter, BLOCK_LEN, CHUNK_START, out, outOff)
        // Blocks 1..14
        var pos = offset + BLOCK_LEN
        for (blockIdx in 1 until 15) {
            compressBlockBytes(out, outOff, input, pos, chunkCounter, BLOCK_LEN, 0, out, outOff)
            pos += BLOCK_LEN
        }
        // Block 15 (CHUNK_END)
        compressBlockBytes(out, outOff, input, pos, chunkCounter, BLOCK_LEN, CHUNK_END, out, outOff)
    }

    private fun wordsToBytes(words: IntArray): ByteArray {
        val out = ByteArray(32)
        for (i in 0 until 8) {
            val w = words[i]
            out[i * 4] = (w and 0xFF).toByte()
            out[i * 4 + 1] = ((w ushr 8) and 0xFF).toByte()
            out[i * 4 + 2] = ((w ushr 16) and 0xFF).toByte()
            out[i * 4 + 3] = ((w ushr 24) and 0xFF).toByte()
        }
        return out
    }

    /**
     * Incremental BLAKE3-256. Feed bytes with [update] in any number of
     * pieces, then take the digest with [digest] / [hex]; the result depends
     * only on the concatenated bytes, never on how they were split.
     *
     * Zero allocations during [update]; not thread-safe.
     */
    public class Hasher {
        private val chunkCv: IntArray = IV.copyOf()
        private var chunkCounter: Long = 0L
        private val block: ByteArray = ByteArray(BLOCK_LEN)
        private var blockLen: Int = 0
        private var blocksCompressed: Int = 0

        // Flat chaining-value stack: 54 entries × 8 Int words.
        private val cvStack: IntArray = IntArray(54 * 8)
        private var cvStackLen: Int = 0
        private val scratchCv: IntArray = IntArray(8)

        private fun chunkLength(): Int = BLOCK_LEN * blocksCompressed + blockLen

        private fun resetChunk(newCounter: Long) {
            IV.copyInto(chunkCv)
            chunkCounter = newCounter
            blockLen = 0
            blocksCompressed = 0
        }

        private fun startFlag(): Int = if (blocksCompressed == 0) CHUNK_START else 0

        public fun update(input: ByteArray): Hasher = update(input, 0, input.size)

        public fun update(
            input: ByteArray,
            from: Int,
            count: Int,
        ): Hasher {
            var offset = from
            var remaining = count
            while (remaining > 0) {
                val curLen = chunkLength()
                if (curLen == CHUNK_LEN) {
                    // Finalize the full buffered chunk (blockLen == BLOCK_LEN, blocksCompressed == 15).
                    compressBlockBytes(
                        chunkCv,
                        0,
                        block,
                        0,
                        chunkCounter,
                        BLOCK_LEN,
                        CHUNK_END,
                        scratchCv,
                        0,
                    )
                    val totalChunks = chunkCounter + 1L
                    addChunkChainingValue(scratchCv, totalChunks)
                    resetChunk(totalChunks)
                }

                // Fast path: full 1 KiB chunks directly from input without copying.
                // Stop before consuming the very last chunk of a single-chunk input until more bytes arrive,
                // i.e. strictly `remaining > CHUNK_LEN` leaves the last chunk in `chunk` for ROOT finalization.
                if (chunkLength() == 0 && remaining > CHUNK_LEN) {
                    while (remaining > CHUNK_LEN) {
                        compressFullChunk(input, offset, chunkCounter, scratchCv, 0)
                        val totalChunks = chunkCounter + 1L
                        addChunkChainingValue(scratchCv, totalChunks)
                        chunkCounter = totalChunks
                        offset += CHUNK_LEN
                        remaining -= CHUNK_LEN
                    }
                    // Ensure chunkCv is IV for the trailing partial/final chunk.
                    IV.copyInto(chunkCv)
                    blockLen = 0
                    blocksCompressed = 0
                    continue
                }

                val take = minOf(CHUNK_LEN - chunkLength(), remaining)
                var chunkRem = take
                while (chunkRem > 0) {
                    if (blockLen == BLOCK_LEN) {
                        compressBlockBytes(
                            chunkCv,
                            0,
                            block,
                            0,
                            chunkCounter,
                            BLOCK_LEN,
                            startFlag(),
                            chunkCv,
                            0,
                        )
                        blocksCompressed++
                        blockLen = 0
                    }
                    // Full-block fast path directly from input when block buffer is empty and more bytes remain in this chunk.
                    if (blockLen == 0 && chunkRem > BLOCK_LEN) {
                        compressBlockBytes(
                            chunkCv,
                            0,
                            input,
                            offset,
                            chunkCounter,
                            BLOCK_LEN,
                            startFlag(),
                            chunkCv,
                            0,
                        )
                        blocksCompressed++
                        offset += BLOCK_LEN
                        chunkRem -= BLOCK_LEN
                    } else {
                        val copyLen = minOf(BLOCK_LEN - blockLen, chunkRem)
                        input.copyInto(block, blockLen, offset, offset + copyLen)
                        blockLen += copyLen
                        offset += copyLen
                        chunkRem -= copyLen
                    }
                }
                remaining -= take
            }
            return this
        }

        /** The 32-byte digest of everything fed so far (non-destructive). */
        public fun digest(): ByteArray {
            val paddedBlock = ByteArray(BLOCK_LEN)
            if (blockLen > 0) block.copyInto(paddedBlock, 0, 0, blockLen)
            val resultWords = IntArray(8)
            val finalFlags = startFlag() or CHUNK_END
            if (cvStackLen == 0) {
                compressBlockBytes(
                    chunkCv,
                    0,
                    paddedBlock,
                    0,
                    chunkCounter,
                    blockLen,
                    finalFlags or ROOT,
                    resultWords,
                    0,
                )
                return wordsToBytes(resultWords)
            }
            compressBlockBytes(
                chunkCv,
                0,
                paddedBlock,
                0,
                chunkCounter,
                blockLen,
                finalFlags,
                resultWords,
                0,
            )
            var remaining = cvStackLen
            while (remaining > 1) {
                remaining--
                compressParent(cvStack, remaining * 8, resultWords, 0, PARENT, resultWords, 0)
            }
            compressParent(cvStack, 0, resultWords, 0, PARENT or ROOT, resultWords, 0)
            return wordsToBytes(resultWords)
        }

        /** Lowercase hex of [digest] — 64 characters. */
        public fun hex(): String = toHex(digest())

        private fun addChunkChainingValue(
            newCv: IntArray,
            totalChunks: Long,
        ) {
            newCv.copyInto(scratchCv, 0, 0, 8)
            var total = totalChunks
            while (total and 1L == 0L) {
                cvStackLen--
                compressParent(cvStack, cvStackLen * 8, scratchCv, 0, PARENT, scratchCv, 0)
                total = total shr 1
            }
            scratchCv.copyInto(cvStack, cvStackLen * 8, 0, 8)
            cvStackLen++
        }
    }
}
