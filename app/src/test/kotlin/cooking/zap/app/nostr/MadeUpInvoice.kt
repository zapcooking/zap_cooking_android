package cooking.zap.app.nostr

/** Builds Lightning invoices for tests, with a checksum that is right and a signature that is not. */
internal object MadeUpInvoice {
    private const val CHARSET = "qpzry9x8gf2tvdw0s3jn54khce6mua7l"
    private val GENERATOR = intArrayOf(0x3b6a57b2, 0x26508e6d, 0x1ea119fa, 0x3d4233dd, 0x2a1462b3)

    /** [amount] is the amount part as written in an invoice, such as `210n`. Empty for none. */
    fun make(amount: String, network: String = "lnbc", hash: Char = 'q'): String {
        val hrp = network + amount
        val timestamp = System.currentTimeMillis() / 1000 - 60
        val data = (6 downTo 0).map { ((timestamp shr (it * 5)) and 31).toInt() } +
            listOf(1, 1, 20) + List(52) { CHARSET.indexOf(hash) } + // payment hash
            List(104) { 0 } // signature
        return hrp + "1" + (data + checksum(hrp, data)).map { CHARSET[it] }.joinToString("")
    }

    private fun checksum(hrp: String, data: List<Int>): List<Int> {
        val letters = hrp.map { it.code }
        var check = 1
        for (value in letters.map { it shr 5 } + 0 + letters.map { it and 31 } + data + List(6) { 0 }) {
            val top = check ushr 25
            check = ((check and 0x1ffffff) shl 5) xor value
            for (i in 0 until 5) if ((top shr i) and 1 == 1) check = check xor GENERATOR[i]
        }
        check = check xor 1
        return (0 until 6).map { (check shr (5 * (5 - it))) and 31 }
    }

    /** 21 sats, the amount asked for in these tests. */
    val exact = make("210n", hash = 'z')

    /** Names an amount that can be read, but not 21 sats. */
    val otherAmounts: Map<String, String> = mapOf(
        "larger" to make("21m"),
        "a sat less" to make("200n"),
        "a millisat more" to make("210010p"),
        "half a sat more" to make("215n"),
        "a millisat less" to make("209990p"),
    )

    /** Names no amount, or can't be read as an invoice. */
    val unreadable: Map<String, String> = buildMap {
        val other = make("210n")
        put("no amount", make(""))
        put("nothing", make("0n"))
        put("not a whole millisat", make("210001p"))
        put("more digits than fit", make("99999999999999999999"))
        put("too large once multiplied", make("92233720368547758"))
        put("more than every bitcoin", make("21000001"))
        put("empty", "")
        put("plain text", "not an invoice")
        put("an address", "cook@example.com")
        put("an LNURL", "lnurl1dp68gurn8ghj7um9wfmxjcm99e3k7mf0v9cxj0m385ekvcenxc6r2c35xvukxefcv5mkvv34x5ekzd3ev56nyd3hxqurzepexejxxepnxscrvwfnv9nxzcn9xq6xyefhvgcxxcmyxymnserxfq5fns")
        put("cut short", other.dropLast(3))
        put("a letter changed", other.dropLast(20) + "z" + other.takeLast(19))
        put("a letter that isn't used", other.dropLast(1) + "b")
        put("both cases", "LNBC" + exact.drop(4))
        put("a look-alike letter", make("210n", hash = 'k').uppercase().replace('K', '\u212A'))
        put("other alphabets", "lnb\uD83C\uDF72210n1" + other.takeLast(170))
        // Text that isn't an invoice's prefix, though it holds one. The checksum added to each is right.
        val larger = make("21m")
        for (prefix in listOf(
            "xxlnbc210n", " lnbc210n", "lnbc210n\n", "lnurl210n", "ln210n", "lnbc9x210n", "lnbc 210n", "lnbc210nn",
            "https://pay.example.com/?x=lnbc210n", "lightning:lightning:lnbc210n",
            "bitcoin:bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4?amount=0.5&message=lnbc210n",
            "$larger?x=lnbc210n", "$larger lnbc210n",
        )) put("prefix ${prefix.takeLast(40)}", make("", network = prefix))
    }

    /** What a server may answer to a request for 21 sats, none of which may be paid. */
    val refused: Map<String, String> = otherAmounts + unreadable
}
