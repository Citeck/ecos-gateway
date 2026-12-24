package ru.citeck.ecos.gateway.security

import com.github.benmanes.caffeine.cache.Caffeine
import org.springframework.cloud.client.discovery.ReactiveDiscoveryClient
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.annotation.Order
import org.springframework.security.config.annotation.web.reactive.EnableWebFluxSecurity
import org.springframework.security.config.web.server.ServerHttpSecurity
import org.springframework.security.web.server.SecurityWebFilterChain
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatcher
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono
import ru.citeck.ecos.context.lib.auth.AuthRole
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.Locale

@Configuration
@EnableWebFluxSecurity
class GatewaySecurityFilter {

    @Bean
    @Order(-1000)
    fun ecosGatewaySpringSecurityFilterChain(
        http: ServerHttpSecurity,
        discoveryClient: ReactiveDiscoveryClient
    ): SecurityWebFilterChain {
        return http
            .httpBasic { it.disable() }
            .csrf { it.disable() }
            .headers { h ->
                h.frameOptions { it.disable() }
            }
            .authorizeExchange { exchanges ->
                exchanges
                    // Deny proxied backend /api/ecos/webapi requests and any non-exact local variants
                    // before permitAll(), /*/api/**, and RegisteredWebAppMatcher.
                    .matchers(InternalWebApiDenyMatcher()).denyAll()
                    .pathMatchers(
                        // Exact local /api/ecos/webapi is required for direct internal service-to-service
                        // WebAPI calls to ecos-gateway itself (authenticated in EcosWebExecutorsService);
                        // external /gateway/api/ecos/webapi is blocked at nginx.
                        "/api/ecos/webapi",
                        "/pub/**",
                        "/*/pub/**",
                        "/management/health",
                        "/management/info",
                        // Open metrics, because at current installations we always behind reverse proxy
                        "/management/prometheus"
                    ).permitAll()
                    .pathMatchers(
                        "/api/**",
                        "/*/api/**",
                        "/*/alfresco/**",
                        "/*/share/**"
                    ).hasAnyAuthority(AuthRole.USER)
                    .pathMatchers(
                        "/management",
                        "/management/**",
                        "/*/management",
                        "/*/management/**"
                    ).hasAnyAuthority(AuthRole.ADMIN, AuthRole.SYSTEM)
                    // allow to call custom endpoints in registered applications
                    .matchers(RegisteredWebAppMatcher(discoveryClient)).hasAnyAuthority(AuthRole.USER)
                    .anyExchange().denyAll()
            }
            .build()
    }

    /**
     * Matcher for custom endpoints in registered services.
     */
    private class RegisteredWebAppMatcher(val discoveryClient: ReactiveDiscoveryClient) : ServerWebExchangeMatcher {

        private val appsCache = Caffeine.newBuilder()
            .maximumSize(500)
            .build<String, Mono<Boolean>> {
                discoveryClient.services.hasElement(it)
            }

        override fun matches(exchange: ServerWebExchange): Mono<ServerWebExchangeMatcher.MatchResult> {
            val path = exchange.request.path.pathWithinApplication()
            return if (path.elements().size < 4) {
                ServerWebExchangeMatcher.MatchResult.notMatch()
            } else {
                val appName = path.subPath(1, 2).value()
                if (appName.length > 50) {
                    return ServerWebExchangeMatcher.MatchResult.notMatch()
                }
                appsCache.get(appName).flatMap { res ->
                    if (res) {
                        ServerWebExchangeMatcher.MatchResult.match()
                    } else {
                        ServerWebExchangeMatcher.MatchResult.notMatch()
                    }
                }
            }
        }
    }

    /**
     * Denies all proxied backend requests targeting `/api/ecos/webapi` (including subpaths,
     * multi-segment prefixes, duplicate slashes, matrix parameters, dot segments, case variants,
     * backslashes, and percent-encoded variants), as well as any subpath or non-exact variant
     * of gateway's own `/api/ecos/webapi`.
     *
     * Only an exact, canonical `/api/ecos/webapi` request (used for direct internal
     * service-to-service WebAPI calls to ecos-gateway itself) is allowed to pass through to
     * the explicit `permitAll()` rule.
     */
    internal class InternalWebApiDenyMatcher : ServerWebExchangeMatcher {

        companion object {
            private const val EXACT_LOCAL_WEBAPI_PATH = "/api/ecos/webapi"
            private const val MAX_DECODE_PASSES = 3
        }

        override fun matches(exchange: ServerWebExchange): Mono<ServerWebExchangeMatcher.MatchResult> {
            val requestPath = exchange.request.path
            val pathWithinApp = requestPath.pathWithinApplication().value()
            val contextPath = requestPath.contextPath().value()
            val rawPath = exchange.request.uri.rawPath

            return if (isBlockedWebApiPath(pathWithinApp, rawPath, contextPath)) {
                ServerWebExchangeMatcher.MatchResult.match()
            } else {
                ServerWebExchangeMatcher.MatchResult.notMatch()
            }
        }

        internal fun isBlockedWebApiPath(
            pathWithinApp: String,
            rawPath: String? = null,
            contextPath: String = ""
        ): Boolean {
            val expectedRawPath = if (contextPath.isEmpty()) {
                EXACT_LOCAL_WEBAPI_PATH
            } else {
                contextPath + EXACT_LOCAL_WEBAPI_PATH
            }
            if (pathWithinApp == EXACT_LOCAL_WEBAPI_PATH &&
                (rawPath == null || rawPath == expectedRawPath)
            ) {
                return false
            }

            if (containsWebApiPath(pathWithinApp)) {
                return true
            }
            if (rawPath != null && rawPath != pathWithinApp && containsWebApiPath(rawPath)) {
                return true
            }
            return false
        }

        private fun containsWebApiPath(path: String): Boolean {
            if ('%' !in path && !path.contains("webapi", ignoreCase = true)) {
                return false
            }

            var current = path
            for (pass in 0..MAX_DECODE_PASSES) {
                if (matchesWebApiSegments(current)) {
                    return true
                }
                if (pass == MAX_DECODE_PASSES || '%' !in current) {
                    break
                }
                val decoded = percentDecodeOnce(current)
                if (decoded == current) {
                    break
                }
                current = decoded
            }
            return false
        }

        private fun matchesWebApiSegments(path: String): Boolean {
            if (!path.contains("webapi", ignoreCase = true)) {
                return false
            }

            val rawTokens = splitPathTokens(path)
            if (rawTokens.size < 3) {
                return false
            }

            // Pass 1: strip matrix parameters first, drop empty segments, check raw and dot-normalized sequences.
            val strippedSegments = ArrayList<String>(rawTokens.size)
            for (token in rawTokens) {
                val cleaned = stripMatrixParams(token)
                if (cleaned.isNotEmpty()) {
                    strippedSegments.add(cleaned.lowercase(Locale.ROOT))
                }
            }
            if (hasWebApiSequence(strippedSegments) || hasWebApiSequence(resolveDotSegments(strippedSegments))) {
                return true
            }

            // Pass 2: resolve dot segments on raw tokens first (handles `/api/;a=1/../ecos/webapi`),
            // then strip matrix parameters and drop empty segments.
            val dotResolvedRaw = resolveDotSegments(rawTokens)
            val resolvedStripped = ArrayList<String>(dotResolvedRaw.size)
            for (token in dotResolvedRaw) {
                val cleaned = stripMatrixParams(token)
                if (cleaned.isNotEmpty()) {
                    resolvedStripped.add(cleaned.lowercase(Locale.ROOT))
                }
            }
            return hasWebApiSequence(resolvedStripped)
        }

        private fun splitPathTokens(path: String): List<String> {
            val tokens = ArrayList<String>()
            var start = 0
            for (i in path.indices) {
                val ch = path[i]
                if (ch == '/' || ch == '\\') {
                    if (i > start) {
                        tokens.add(path.substring(start, i))
                    }
                    start = i + 1
                }
            }
            if (start < path.length) {
                tokens.add(path.substring(start))
            }
            return tokens
        }

        private fun stripMatrixParams(segment: String): String {
            val semicolonIdx = segment.indexOf(';')
            return if (semicolonIdx >= 0) segment.substring(0, semicolonIdx) else segment
        }

        private fun resolveDotSegments(segments: List<String>): List<String> {
            val stack = ArrayList<String>(segments.size)
            for (segment in segments) {
                when (segment) {
                    "." -> continue
                    ".." -> {
                        if (stack.isNotEmpty()) {
                            stack.removeAt(stack.size - 1)
                        }
                    }
                    else -> stack.add(segment)
                }
            }
            return stack
        }

        private fun hasWebApiSequence(segments: List<String>): Boolean {
            if (segments.size < 3) {
                return false
            }
            for (i in 0..segments.size - 3) {
                if (segments[i] == "api" &&
                    segments[i + 1] == "ecos" &&
                    segments[i + 2] == "webapi"
                ) {
                    return true
                }
            }
            return false
        }

        private fun percentDecodeOnce(input: String): String {
            if ('%' !in input) {
                return input
            }
            val len = input.length
            val out = StringBuilder(len)
            val bytes = ByteArrayOutputStream()
            var i = 0
            while (i < len) {
                val c = input[i]
                if (c == '%' && i + 2 < len) {
                    val hi = hexDigit(input[i + 1])
                    val lo = hexDigit(input[i + 2])
                    if (hi >= 0 && lo >= 0) {
                        bytes.write((hi shl 4) or lo)
                        i += 3
                        continue
                    }
                }
                if (bytes.size() > 0) {
                    out.append(bytes.toString(StandardCharsets.UTF_8))
                    bytes.reset()
                }
                out.append(c)
                i++
            }
            if (bytes.size() > 0) {
                out.append(bytes.toString(StandardCharsets.UTF_8))
            }
            return out.toString()
        }

        private fun hexDigit(c: Char): Int = when (c) {
            in '0'..'9' -> c - '0'
            in 'a'..'f' -> c - 'a' + 10
            in 'A'..'F' -> c - 'A' + 10
            else -> -1
        }
    }
}
