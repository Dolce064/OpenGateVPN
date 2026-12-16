package com.payaq.opengatevpn.data.quality

/** Deliberately narrow subset of VPN Gate client profiles, not a general OVPN importer. */
object GateConfigPolicy {
    private val flags = setOf("client", "pull", "nobind", "persist-key", "persist-tun",
        "auth-nocache", "float", "remote-random", "tun-ipv6")
    private val numeric = setOf("verb", "mute", "connect-retry-max", "connect-timeout",
        "ping", "ping-restart", "ping-exit", "reneg-sec", "tun-mtu", "mssfix", "explicit-exit-notify")
    private val blocks = setOf("ca", "cert", "key", "tls-auth", "tls-crypt")
    private val protocols = setOf("tcp", "tcp-client", "udp", "tcp4", "tcp4-client", "udp4",
        "tcp6", "tcp6-client", "udp6")
    private val ciphers = setOf("AES-128-CBC", "AES-192-CBC", "AES-256-CBC",
        "AES-128-GCM", "AES-192-GCM", "AES-256-GCM", "CHACHA20-POLY1305")
    private val digests = setOf("SHA1", "SHA256", "SHA384", "SHA512", "SHA224")
    fun accepts(input: String): Boolean {
        if (input.length > 375_000 || input.any { it.code < 32 && it !in "\r\n\t" }) return false
        var block: String? = null
        val seen = mutableSetOf<String>()
        var remotes = 0
        var client = false
        var dev = false
        var blockLines = 0
        for (raw in input.removePrefix("\uFEFF").lineSequence()) {
            val line = raw.trim()
            if (block != null) {
                if (line == "</$block>") {
                    if (blockLines == 0) return false
                    block = null
                } else {
                    // Inline PEM/static key payload only, not nested config or file paths.
                    if (line.length > 4096 || (line.isNotEmpty() && !line.startsWith("#") &&
                        !line.matches(Regex("[A-Za-z0-9+/=]+")) &&
                        !line.matches(Regex("-----(BEGIN|END) (CERTIFICATE|PRIVATE KEY|RSA PRIVATE KEY|EC PRIVATE KEY|ENCRYPTED PRIVATE KEY|OpenVPN Static key V1)-----")))) return false
                    if (line.isNotEmpty()) blockLines++
                }
                continue
            }
            if (line.startsWith("# OVPN_ACCESS_SERVER_")) return false
            if (line.isEmpty() || line.startsWith("#") || line.startsWith(";")) continue
            if (raw.any { it.code > 126 }) return false
            if (line.startsWith("<")) {
                val name = line.removePrefix("<").removeSuffix(">")
                if (name !in blocks || line != "<$name>" || !seen.add(name)) return false
                block = name
                blockLines = 0
                continue
            }
            // Reject alternative quoting/escaping and control characters in directives.
            if (line.any { it == '\\' || it == '"' || it == '\'' || it.code > 126 }) return false
            val tokens = line.split(Regex("\\s+")).takeWhile { !it.startsWith("#") && !it.startsWith(";") }
            val option = tokens.first().removePrefix("--")
            val args = tokens.drop(1)
            if (option != "remote" && !seen.add(option)) return false
            val ok = when {
                option in flags -> {
                    if (option == "client") client = true
                    args.isEmpty()
                }
                option in numeric -> args.size == 1 && args[0].toIntOrNull()?.let { it in 0..86400 } == true
                else -> when (option) {
                    "dev" -> { dev = args == listOf("tun"); dev }
                    "proto" -> args.size == 1 && args[0] in protocols
                    "remote" -> {
                        remotes++
                        args.size in 2..3 && remotes <= 8 &&
                            args[0].matches(Regex("[A-Za-z0-9.:-]{1,253}")) &&
                            args[1].toIntOrNull()?.let { it in 1..65535 } == true &&
                            (args.size == 2 || args[2] in protocols)
                    }
                    "resolv-retry" -> args.size == 1 && (args[0] == "infinite" || args[0].toIntOrNull()?.let { it in 0..86400 } == true)
                    "auth-user-pass" -> args.isEmpty()
                    "cipher", "data-ciphers-fallback" -> args.size == 1 && args[0] in ciphers
                    "data-ciphers", "ncp-ciphers" -> args.size == 1 && args[0].split(':').all { it in ciphers }
                    "auth" -> args.size == 1 && args[0] in digests
                    "remote-cert-tls" -> args == listOf("server")
                    "tls-version-min" -> args.size == 1 && args[0] in setOf("1.2", "1.3")
                    "key-direction" -> args.size == 1 && args[0] in setOf("0", "1")
                    "comp-lzo" -> args.isEmpty() || args == listOf("no") || args == listOf("yes") || args == listOf("adaptive")
                    "compress" -> args.isEmpty() || args == listOf("stub") || args == listOf("stub-v2")
                    "redirect-gateway" -> args.all { it in setOf("def1", "ipv6", "bypass-dhcp", "bypass-dns") }
                    "connect-retry" -> args.size in 1..2 && args.all { it.toIntOrNull()?.let { n -> n in 0..86400 } == true }
                    "keepalive" -> args.size == 2 && args.all { it.toIntOrNull()?.let { n -> n in 1..86400 } == true }
                    else -> false
                }
            }
            if (!ok) return false
        }
        return block == null && client && dev && remotes > 0 && "ca" in seen
    }
}
