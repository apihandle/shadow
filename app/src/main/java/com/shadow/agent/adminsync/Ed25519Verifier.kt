package com.shadow.agent.adminsync

import java.math.BigInteger
import java.security.MessageDigest

/**
 * Pure-Kotlin Ed25519 verification (RFC 8032) for AdminSync.
 *
 * java.security only offers Ed25519 on API 33+, but Nova's
 * minSdk is 26 and signed admin payloads must be verified
 * BEFORE trusting them on every device — so verification cannot
 * be skipped on older phones. Extended twisted-Edwards
 * coordinates (a = -1) with [BigInteger] field arithmetic; a
 * verify is two scalar multiplications, run once per synced
 * payload on a background dispatcher. No new dependency.
 *
 * Checks beyond the equation [S]B = R + [H(R||A||M)]A:
 * S in (0, L), canonical y < p, x=0 with sign bit rejected, and
 * small-order public key / R rejected (cofactorless-verify
 * hardening).
 */
object Ed25519Verifier {

    private val P: BigInteger =
        BigInteger.ONE.shiftLeft(255)
            .subtract(BigInteger.valueOf(19))
    private val L: BigInteger =
        BigInteger.ONE.shiftLeft(252).add(
            BigInteger("27742317777372353535851937790883648493")
        )
    private val D: BigInteger = BigInteger.valueOf(-121665)
        .multiply(
            BigInteger.valueOf(121666).modInverse(P)
        ).mod(P)
    private val SQRT_MINUS_ONE: BigInteger =
        BigInteger.TWO.modPow(
            P.subtract(BigInteger.ONE).divide(BigInteger.valueOf(4)),
            P
        )

    /** Extended point (X, Y, Z, T), x = X/Z, y = Y/Z, T = XY/Z. */
    private data class Point(
        val x: BigInteger,
        val y: BigInteger,
        val z: BigInteger,
        val t: BigInteger
    )

    private val IDENTITY = Point(
        BigInteger.ZERO, BigInteger.ONE,
        BigInteger.ONE, BigInteger.ZERO
    )

    private val BASE: Point by lazy {
        // By = 4/5 mod p, Bx even (sign bit 0).
        val by = BigInteger.valueOf(4)
            .multiply(BigInteger.valueOf(5).modInverse(P)).mod(P)
        decodePoint(encodeLittleEndian(by, sign = 0))
            ?: error("Ed25519 base point decode failed")
    }

    /**
     * True when [signature] (64 bytes) is a valid Ed25519
     * signature of [message] under raw 32-byte [publicKey].
     * Never throws; malformed input is simply false.
     */
    fun verify(
        publicKey: ByteArray,
        message: ByteArray,
        signature: ByteArray
    ): Boolean = runCatching {
        if (publicKey.size != 32 || signature.size != 64) {
            return false
        }
        val rBytes = signature.copyOfRange(0, 32)
        val s = littleEndianToBigInteger(
            signature.copyOfRange(32, 64)
        )
        if (s.signum() <= 0 || s >= L) return false
        val a = decodePoint(publicKey) ?: return false
        val r = decodePoint(rBytes) ?: return false
        if (isSmallOrder(a) || isSmallOrder(r)) return false
        val hash = MessageDigest.getInstance("SHA-512").run {
            update(rBytes)
            update(publicKey)
            digest(message)
        }
        val h = littleEndianToBigInteger(hash).mod(L)
        val left = scalarMultiply(BASE, s)
        val right = add(r, scalarMultiply(a, h))
        // Projective equality: X1/Z1 == X2/Z2, Y1/Z1 == Y2/Z2.
        left.x.multiply(right.z).mod(P) ==
            right.x.multiply(left.z).mod(P) &&
            left.y.multiply(right.z).mod(P) ==
            right.y.multiply(left.z).mod(P)
    }.getOrDefault(false)

    private fun isSmallOrder(point: Point): Boolean {
        // [8]P == identity  <=>  order divides the cofactor.
        var p = point
        repeat(3) { p = double(p) }
        return p.x.signum() == 0 &&
            p.y.mod(P) == p.z.mod(P)
    }

    private fun decodePoint(bytes: ByteArray): Point? {
        if (bytes.size != 32) return null
        val sign = (bytes[31].toInt() shr 7) and 1
        val masked = bytes.copyOf()
        masked[31] = (masked[31].toInt() and 0x7f).toByte()
        val y = littleEndianToBigInteger(masked)
        if (y >= P) return null
        // x^2 = (y^2 - 1) / (d y^2 + 1)
        val y2 = y.multiply(y).mod(P)
        val numerator = y2.subtract(BigInteger.ONE).mod(P)
        val denominator = D.multiply(y2).add(BigInteger.ONE).mod(P)
        if (denominator.signum() == 0) return null
        val xx = numerator
            .multiply(denominator.modInverse(P)).mod(P)
        var x = xx.modPow(
            P.add(BigInteger.valueOf(3))
                .divide(BigInteger.valueOf(8)),
            P
        )
        if (x.multiply(x).mod(P) != xx) {
            x = x.multiply(SQRT_MINUS_ONE).mod(P)
        }
        if (x.multiply(x).mod(P) != xx) return null
        if (x.signum() == 0 && sign == 1) return null
        if (x.testBit(0) != (sign == 1)) {
            x = P.subtract(x)
        }
        return Point(x, y, BigInteger.ONE, x.multiply(y).mod(P))
    }

    private fun add(p: Point, q: Point): Point {
        val a = p.y.subtract(p.x)
            .multiply(q.y.subtract(q.x)).mod(P)
        val b = p.y.add(p.x)
            .multiply(q.y.add(q.x)).mod(P)
        val c = BigInteger.TWO.multiply(D)
            .multiply(p.t).multiply(q.t).mod(P)
        val d = BigInteger.TWO
            .multiply(p.z).multiply(q.z).mod(P)
        val e = b.subtract(a).mod(P)
        val f = d.subtract(c).mod(P)
        val g = d.add(c).mod(P)
        val h = b.add(a).mod(P)
        return Point(
            e.multiply(f).mod(P),
            g.multiply(h).mod(P),
            f.multiply(g).mod(P),
            e.multiply(h).mod(P)
        )
    }

    private fun double(p: Point): Point {
        val a = p.x.multiply(p.x).mod(P)
        val b = p.y.multiply(p.y).mod(P)
        val c = BigInteger.TWO
            .multiply(p.z).multiply(p.z).mod(P)
        val d = a.negate().mod(P)
        val e = p.x.add(p.y).let { it.multiply(it) }
            .subtract(a).subtract(b).mod(P)
        val g = d.add(b).mod(P)
        val f = g.subtract(c).mod(P)
        val h = d.subtract(b).mod(P)
        return Point(
            e.multiply(f).mod(P),
            g.multiply(h).mod(P),
            f.multiply(g).mod(P),
            e.multiply(h).mod(P)
        )
    }

    private fun scalarMultiply(
        point: Point,
        scalar: BigInteger
    ): Point {
        var result = IDENTITY
        var addend = point
        var remaining = scalar
        while (remaining.signum() > 0) {
            if (remaining.testBit(0)) {
                result = add(result, addend)
            }
            addend = double(addend)
            remaining = remaining.shiftRight(1)
        }
        return result
    }

    private fun littleEndianToBigInteger(
        bytes: ByteArray
    ): BigInteger {
        var result = BigInteger.ZERO
        for (index in bytes.indices.reversed()) {
            result = result.shiftLeft(8)
                .add(BigInteger.valueOf(
                    (bytes[index].toInt() and 0xff).toLong()
                ))
        }
        return result
    }

    private fun encodeLittleEndian(
        value: BigInteger,
        sign: Int
    ): ByteArray {
        val out = ByteArray(32)
        var remaining = value
        for (index in 0 until 32) {
            out[index] = remaining
                .and(BigInteger.valueOf(0xff)).toByte()
            remaining = remaining.shiftRight(8)
        }
        if (sign == 1) {
            out[31] = (out[31].toInt() or 0x80).toByte()
        }
        return out
    }
}
