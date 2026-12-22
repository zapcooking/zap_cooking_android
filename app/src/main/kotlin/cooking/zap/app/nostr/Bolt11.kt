package cooking.zap.app.nostr

object Bolt11 {
    private val bech32Charset = "qpzry9x8gf2tvdw0s3jn54khce6mua7l"
    /** All of an invoice's prefix: `ln`, the network, then the amount if it names one. */
    private val prefixRegex = Regex("""ln(?:bcrt|bc|tbs|tb|sb)(?:([0-9]+)([munp]?))?""")

    /** No invoice can be for more than every bitcoin there will ever be. */
    const val MAX_SATS = 2_100_000_000_000_000L

    data class DecodedInvoice(
        /** The exact amount. Null when the invoice names none. */
        val amountMsats: Long?,
        val paymentHash: String?,
        val description: String?,
        val expiry: Long,
        val timestamp: Long
    ) {
        val amountSats: Long? = amountMsats?.let { it / 1000 }

        fun isExpired(): Boolean {
            val now = System.currentTimeMillis() / 1000
            return now > timestamp + expiry
        }
    }

    fun decode(invoice: String): DecodedInvoice? {
        val lower = invoice.lowercase().removePrefix("lightning:")
        val pos = lower.lastIndexOf('1')
        if (pos < 1) return null

        val hrp = lower.substring(0, pos)
        val dataStr = lower.substring(pos + 1)
        if (dataStr.length < 7 + 104) return null // timestamp(7) + signature(104) minimum

        // Decode bech32 data characters to 5-bit values
        val data5 = IntArray(dataStr.length)
        for (i in dataStr.indices) {
            val idx = bech32Charset.indexOf(dataStr[i])
            if (idx < 0) return null
            data5[i] = idx
        }

        // Remove 6-char bech32 checksum from end
        val dataLen = data5.size - 6
        if (dataLen < 7 + 104) return null

        // The whole prefix has to be an invoice's, from its first character to its last
        val prefix = prefixRegex.matchEntire(hrp) ?: return null
        val amountMsats = if (prefix.groups[1] == null) null else {
            parseAmount(prefix.groupValues[1], prefix.groupValues[2]) ?: return null
        }

        // Timestamp: first 7 x 5-bit values = 35-bit big-endian unix timestamp
        var timestamp = 0L
        for (i in 0 until 7) {
            timestamp = (timestamp shl 5) or data5[i].toLong()
        }

        // Parse tagged fields (between timestamp and signature)
        val sigStart = dataLen - 104
        var offset = 7
        var paymentHash: String? = null
        var description: String? = null
        var expiry = 3600L // default 1 hour

        while (offset < sigStart) {
            if (offset + 3 > sigStart) break
            val tag = data5[offset]
            val dataLength = (data5[offset + 1] shl 5) or data5[offset + 2]
            offset += 3

            if (offset + dataLength > sigStart) break

            when (tag) {
                1 -> { // payment hash: 52 x 5-bit = 260 bits = 32 bytes + 4 padding bits
                    if (dataLength == 52) {
                        paymentHash = convert5to8(data5, offset, dataLength)?.toHex()
                    }
                }
                13 -> { // description: variable length UTF-8
                    val bytes = convert5to8(data5, offset, dataLength)
                    if (bytes != null) {
                        description = String(bytes, Charsets.UTF_8)
                    }
                }
                6 -> { // expiry: variable length integer
                    var exp = 0L
                    for (i in 0 until dataLength) {
                        exp = (exp shl 5) or data5[offset + i].toLong()
                    }
                    expiry = exp
                }
            }
            offset += dataLength
        }

        return DecodedInvoice(
            amountMsats = amountMsats,
            paymentHash = paymentHash,
            description = description,
            expiry = expiry,
            timestamp = timestamp
        )
    }

    /** The amount in millisats, or null when it isn't one an invoice can be for. */
    private fun parseAmount(digits: String, unit: String): Long? {
        val amount = digits.toLongOrNull() ?: return null
        val max = MAX_SATS * 1000
        // Ten of these make a millisat, the smallest amount there is.
        if (unit == "p") return if (amount % 10 == 0L) (amount / 10).takeIf { it <= max } else null
        val msatsPerUnit = when (unit) {
            "m" -> 100_000_000L
            "u" -> 100_000L
            "n" -> 100L
            else -> 100_000_000_000L
        }
        // Compared before multiplying, so the multiplication can't overflow.
        return if (amount <= max / msatsPerUnit) amount * msatsPerUnit else null
    }

    /** Convert 5-bit values to 8-bit byte array (bech32 to bytes) */
    private fun convert5to8(data: IntArray, offset: Int, length: Int): ByteArray? {
        var acc = 0
        var bits = 0
        val result = mutableListOf<Byte>()
        for (i in 0 until length) {
            acc = (acc shl 5) or data[offset + i]
            bits += 5
            while (bits >= 8) {
                bits -= 8
                result.add(((acc shr bits) and 0xFF).toByte())
            }
        }
        return result.toByteArray()
    }
}
