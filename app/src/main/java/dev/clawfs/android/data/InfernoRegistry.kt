package dev.clawfs.android.data

import dev.clawfs.android.styx.StyxClient
import dev.clawfs.android.styx.StyxException

data class HostPort(
    val host: String,
    val port: Int
) {
    override fun toString(): String = "$host:$port"
}

data class RegistryService(
    val dialAddress: String,
    val attributes: Map<String, String>,
    val resolvedEndpoint: HostPort?
) {
    val resource: String get() = attributes["resource"] ?: ""
    val proto: String get() = attributes["proto"] ?: ""
    val description: String get() = attributes["description"] ?: ""
    val auth: String get() = attributes["auth"] ?: ""
}

/**
 * Client and parser for the Inferno `ndb/registry` Styx filesystem (`registry(4)`),
 * typically hosted on port 6675.
 */
object InfernoRegistry {
    const val DEFAULT_HOST = "192.168.0.201"
    const val DEFAULT_PORT = 6675

    /**
     * Connects to the Inferno registry over Styx/9P2000, reads `/index`, and returns
     * all registered services.
     */
    suspend fun listServices(
        registryHost: String = DEFAULT_HOST,
        registryPort: Int = DEFAULT_PORT,
        uname: String = "android",
        connectTimeoutMs: Int = 8000
    ): List<RegistryService> {
        val client = StyxClient.connect(
            host = registryHost,
            port = registryPort,
            uname = uname,
            aname = "",
            connectTimeoutMs = connectTimeoutMs
        )
        return client.use { styx ->
            val indexText = styx.readFileText("/index")
            parseIndex(indexText, fallbackHost = registryHost)
        }
    }

    /**
     * Discovers the `resource claw` service endpoint from the Inferno registry on
     * [registryHost]:[registryPort].
     */
    suspend fun discoverClawFs(
        registryHost: String = DEFAULT_HOST,
        registryPort: Int = DEFAULT_PORT,
        uname: String = "android",
        connectTimeoutMs: Int = 8000
    ): Pair<RegistryService, List<RegistryService>> {
        val services = listServices(registryHost, registryPort, uname, connectTimeoutMs)
        val claw = findClawService(services)
            ?: throw StyxException(
                "No 'resource claw' entry found in registry at $registryHost:$registryPort " +
                    "(${services.size} services listed)"
            )
        if (claw.resolvedEndpoint == null) {
            throw StyxException("Could not parse dial address for clawfs: ${claw.dialAddress}")
        }
        return claw to services
    }

    fun findClawService(services: List<RegistryService>): RegistryService? {
        val matches = services.filter { it.resource == "claw" && it.resolvedEndpoint != null }
        if (matches.isEmpty()) return null
        return matches.firstOrNull { it.proto.equals("styx", ignoreCase = true) } ?: matches.first()
    }

    fun parseIndex(indexText: String, fallbackHost: String = DEFAULT_HOST): List<RegistryService> {
        val result = mutableListOf<RegistryService>()
        for (rawLine in indexText.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val tokens = unquoteInfernoLine(line)
            if (tokens.isEmpty()) continue
            val dialAddr = tokens[0]
            val attrs = LinkedHashMap<String, String>()
            var i = 1
            while (i + 1 < tokens.size) {
                attrs[tokens[i]] = tokens[i + 1]
                i += 2
            }
            result.add(
                RegistryService(
                    dialAddress = dialAddr,
                    attributes = attrs,
                    resolvedEndpoint = parseDialAddress(dialAddr, fallbackHost)
                )
            )
        }
        return result
    }

    /**
     * Parses an Inferno dial string such as `tcp!192.168.0.201!6673`, `tcp!*!6673`,
     * `net!host!port`, or a plain `host:port` override.
     */
    fun parseDialAddress(address: String, fallbackHost: String = DEFAULT_HOST): HostPort? {
        val trimmed = address.trim()
        if (trimmed.isEmpty()) return null

        if ('!' in trimmed) {
            val parts = trimmed.split('!')
            val rawHost: String
            val rawPort: String
            when (parts.size) {
                3 -> {
                    rawHost = parts[1].trim()
                    rawPort = parts[2].trim()
                }
                2 -> {
                    rawHost = parts[0].trim()
                    rawPort = parts[1].trim()
                }
                else -> return null
            }
            val port = rawPort.toIntOrNull() ?: return null
            if (port !in 1..65535) return null
            val host = if (rawHost.isEmpty() || rawHost == "*" || rawHost == "0.0.0.0") {
                fallbackHost
            } else {
                rawHost
            }
            return HostPort(host, port)
        }

        // Plain host:port syntax for manual override convenience
        val lastColon = trimmed.lastIndexOf(':')
        if (lastColon > 0 && lastColon < trimmed.length - 1) {
            val host = trimmed.substring(0, lastColon).trim().removeSurrounding("[", "]")
            val port = trimmed.substring(lastColon + 1).trim().toIntOrNull() ?: return null
            if (host.isNotEmpty() && port in 1..65535) {
                return HostPort(host, port)
            }
        }
        return null
    }

    /**
     * Implements Inferno `str->unquoted` tokenization rules:
     * whitespace-delimited tokens where `'...'` preserves whitespace and `''` inside
     * single quotes represents a literal single quote.
     */
    fun unquoteInfernoLine(line: String): List<String> {
        val tokens = mutableListOf<String>()
        val current = StringBuilder()
        var inToken = false
        var inQuote = false
        var i = 0
        while (i < line.length) {
            val ch = line[i]
            if (inQuote) {
                if (ch == '\'') {
                    if (i + 1 < line.length && line[i + 1] == '\'') {
                        current.append('\'')
                        i += 2
                        continue
                    } else {
                        inQuote = false
                    }
                } else {
                    current.append(ch)
                }
            } else {
                when {
                    ch == '\'' -> {
                        inQuote = true
                        inToken = true
                    }
                    ch == ' ' || ch == '\t' || ch == '\r' || ch == '\n' -> {
                        if (inToken) {
                            tokens.add(current.toString())
                            current.setLength(0)
                            inToken = false
                        }
                    }
                    else -> {
                        current.append(ch)
                        inToken = true
                    }
                }
            }
            i++
        }
        if (inToken) {
            tokens.add(current.toString())
        }
        return tokens
    }
}
