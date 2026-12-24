package ru.citeck.ecos.gateway.security

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.springframework.cloud.client.discovery.ReactiveDiscoveryClient
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.ReactiveSecurityContextHolder
import org.springframework.security.core.userdetails.User
import org.springframework.security.web.server.SecurityWebFilterChain
import org.springframework.security.web.server.WebFilterChainProxy
import org.springframework.security.web.server.firewall.ServerWebExchangeFirewall
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.web.reactive.config.EnableWebFlux
import org.springframework.web.reactive.function.server.RequestPredicates
import org.springframework.web.reactive.function.server.RouterFunction
import org.springframework.web.reactive.function.server.RouterFunctions
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.server.WebFilter
import org.springframework.web.server.WebHandler
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import ru.citeck.ecos.context.lib.auth.AuthRole
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class GatewaySecurityFilterTest {

    companion object {
        private const val TEST_AUTHORITIES_HEADER = "X-Test-Authorities"
    }

    private lateinit var context: AnnotationConfigApplicationContext
    private lateinit var appWebTestClient: WebTestClient
    private lateinit var directChainWebTestClient: WebTestClient
    private val downstreamHits = AtomicInteger(0)

    @Configuration
    @EnableWebFlux
    class TestWebFluxConfig {

        @Bean
        fun discoveryClient(): ReactiveDiscoveryClient {
            val client = mock<ReactiveDiscoveryClient>()
            whenever(client.services).thenReturn(Flux.just("emodel", "eproc", "uiserv"))
            return client
        }

        @Bean
        fun downstreamHitCounter(): AtomicInteger = AtomicInteger(0)

        @Bean
        @Order(Ordered.HIGHEST_PRECEDENCE)
        fun testAuthWebFilter(): WebFilter = WebFilter { exchange, chain ->
            val rawHeader = exchange.request.headers.getFirst(TEST_AUTHORITIES_HEADER)
            if (rawHeader.isNullOrBlank()) {
                chain.filter(exchange)
            } else {
                val authorities = rawHeader.split(",")
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .map { SimpleGrantedAuthority(it) }
                val principal = User("testuser", "", authorities)
                val auth = UsernamePasswordAuthenticationToken(principal, "", authorities)
                chain.filter(exchange)
                    .contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth))
            }
        }

        @Bean
        fun catchAllRouter(downstreamHitCounter: AtomicInteger): RouterFunction<ServerResponse> {
            return RouterFunctions.route(RequestPredicates.all()) {
                downstreamHitCounter.incrementAndGet()
                ServerResponse.ok().bodyValue("DOWNSTREAM_REACHED")
            }
        }
    }

    @BeforeAll
    fun setUpContext() {
        context = AnnotationConfigApplicationContext().apply {
            register(TestWebFluxConfig::class.java, GatewaySecurityFilter::class.java)
            refresh()
        }

        appWebTestClient = WebTestClient.bindToApplicationContext(context).build()

        val securityChain = context.getBean(SecurityWebFilterChain::class.java)
        val authFilter = context.getBean("testAuthWebFilter", WebFilter::class.java)
        val noFirewallProxy = WebFilterChainProxy(listOf(securityChain)).apply {
            setFirewall(ServerWebExchangeFirewall.INSECURE_NOOP)
        }
        val downstreamHandler = WebHandler { exchange ->
            downstreamHits.incrementAndGet()
            exchange.response.statusCode = HttpStatus.OK
            val buffer = exchange.response.bufferFactory().wrap("DOWNSTREAM_REACHED".toByteArray())
            exchange.response.writeWith(Mono.just(buffer))
        }
        directChainWebTestClient = WebTestClient.bindToWebHandler(downstreamHandler)
            .webFilter(authFilter, noFirewallProxy)
            .build()
    }

    @AfterAll
    fun tearDownContext() {
        context.close()
    }

    @BeforeEach
    fun resetCounters() {
        context.getBean("downstreamHitCounter", AtomicInteger::class.java).set(0)
        downstreamHits.set(0)
    }

    private fun appDownstreamHits(): Int {
        return context.getBean("downstreamHitCounter", AtomicInteger::class.java).get()
    }

    private fun executeRequest(
        client: WebTestClient,
        method: HttpMethod,
        rawPath: String,
        authorities: String? = null
    ): WebTestClient.ResponseSpec {
        val spec = client.method(method)
            .uri(URI.create("http://localhost$rawPath"))
        if (authorities != null) {
            spec.header(TEST_AUTHORITIES_HEADER, authorities)
        }
        return spec.exchange()
    }

    @ParameterizedTest(name = "proxied/bypass webapi path {0} must be denied for anonymous, ROLE_USER, ROLE_ADMIN, ROLE_SYSTEM")
    @ValueSource(
        strings = [
            "/emodel/api/ecos/webapi",
            "/emodel/api/ecos/webapi/",
            "/emodel/api/ecos/webapi/foo",
            "/emodel/api/ecos/webapi/foo/bar",
            "/EMODEL/API/ECOS/WEBAPI",
            "/emodel/Api/Ecos/WebApi",
            "//emodel/api/ecos/webapi",
            "/emodel//api//ecos//webapi",
            "///emodel///api///ecos///webapi///",
            "/emodel/api;foo=bar/ecos/webapi",
            "/emodel/api/ecos/webapi;foo=bar",
            "/emodel;x=1/api;a=1/ecos;b=2/webapi;c=3/sub",
            "/emodel/api/;a=1/ecos/webapi",
            "/emodel/api/;a=1/../ecos/webapi",
            "/emodel/foo/../api/ecos/webapi",
            "/emodel/api/foo/../ecos/webapi",
            "/emodel/api/./ecos/./webapi",
            "/emodel/api/..;a=1/api/ecos/webapi",
            "/emodel/api/.;a=1/ecos/webapi",
            "/emodel/pub/../api/ecos/webapi",
            "/emodel/pub/api/ecos/webapi",
            "/emodel/b/api/ecos/webapi",
            "/gateway/api/ecos/webapi",
            "/a/b/api/ecos/webapi",
            "/a/b/c/api/ecos/webapi/sub",
            "/emodel/%61pi/ecos/webapi",
            "/emodel/api%2fecos%2fwebapi",
            "/emodel/api/ecos/web%61pi",
            "/emodel/%2561pi/ecos/webapi",
            "/emodel/foo/%2e%2e/api/ecos/webapi",
            "/emodel/api/foo/%2e%2e/ecos/webapi",
            "/emodel/api%3ba=1/ecos/webapi",
            "/api/ecos/webapi/",
            "/api/ecos/webapi/foo",
            "/API/ECOS/WEBAPI",
            "//api/ecos/webapi",
            "/api//ecos//webapi",
            "/api;foo=bar/ecos/webapi",
            "/api/ecos/webapi;foo=bar",
            "/foo/../api/ecos/webapi",
            "/./api/ecos/webapi",
            "/pub/../api/ecos/webapi",
            "/%61pi/ecos/webapi"
        ]
    )
    fun `blocked webapi paths are denied by GatewaySecurityFilter regardless of role`(rawPath: String) {
        // 1. Direct SecurityWebFilterChain (no firewall) proves GatewaySecurityFilter's own denyAll() blocks every variant.
        executeRequest(directChainWebTestClient, HttpMethod.POST, rawPath, authorities = null)
            .expectStatus().isUnauthorized
        assertThat(downstreamHits.get()).isZero()

        executeRequest(directChainWebTestClient, HttpMethod.POST, rawPath, authorities = AuthRole.USER)
            .expectStatus().isForbidden
        assertThat(downstreamHits.get()).isZero()

        executeRequest(
            directChainWebTestClient,
            HttpMethod.POST,
            rawPath,
            authorities = "${AuthRole.USER},${AuthRole.ADMIN},${AuthRole.SYSTEM}"
        )
            .expectStatus().isForbidden
        assertThat(downstreamHits.get()).isZero()

        executeRequest(directChainWebTestClient, HttpMethod.GET, rawPath, authorities = AuthRole.SYSTEM)
            .expectStatus().isForbidden
        assertThat(downstreamHits.get()).isZero()

        // 2. Full Spring WebFlux application context (with WebFilterChainProxy) also rejects and never reaches router.
        val appAnonStatus = executeRequest(appWebTestClient, HttpMethod.POST, rawPath, authorities = null)
            .expectBody().returnResult().status
        assertThat(appAnonStatus).isIn(HttpStatus.BAD_REQUEST, HttpStatus.UNAUTHORIZED, HttpStatus.FORBIDDEN)
        assertThat(appDownstreamHits()).isZero()

        val appAdminStatus = executeRequest(
            appWebTestClient,
            HttpMethod.POST,
            rawPath,
            authorities = "${AuthRole.USER},${AuthRole.ADMIN},${AuthRole.SYSTEM}"
        )
            .expectBody().returnResult().status
        assertThat(appAdminStatus).isIn(HttpStatus.BAD_REQUEST, HttpStatus.FORBIDDEN)
        assertThat(appDownstreamHits()).isZero()
    }

    @Test
    fun `exact local gateway api ecos webapi remains permitted for internal service-to-service calls`() {
        executeRequest(appWebTestClient, HttpMethod.POST, "/api/ecos/webapi", authorities = null)
            .expectStatus().isOk
            .expectBody(String::class.java).isEqualTo("DOWNSTREAM_REACHED")
        assertThat(appDownstreamHits()).isEqualTo(1)

        executeRequest(directChainWebTestClient, HttpMethod.POST, "/api/ecos/webapi", authorities = null)
            .expectStatus().isOk
            .expectBody(String::class.java).isEqualTo("DOWNSTREAM_REACHED")
        assertThat(downstreamHits.get()).isEqualTo(1)

        executeRequest(appWebTestClient, HttpMethod.POST, "/api/ecos/webapi", authorities = AuthRole.USER)
            .expectStatus().isOk
        assertThat(appDownstreamHits()).isEqualTo(2)
    }

    @Test
    fun `normal proxied api routes continue working for ROLE_USER and reject anonymous`() {
        executeRequest(appWebTestClient, HttpMethod.POST, "/emodel/api/records/query", authorities = null)
            .expectStatus().isUnauthorized
        assertThat(appDownstreamHits()).isZero()

        executeRequest(appWebTestClient, HttpMethod.POST, "/emodel/api/records/query", authorities = AuthRole.USER)
            .expectStatus().isOk
            .expectBody(String::class.java).isEqualTo("DOWNSTREAM_REACHED")
        assertThat(appDownstreamHits()).isEqualTo(1)

        // Query parameters mentioning /api/ecos/webapi must not cause false positives on normal endpoints.
        executeRequest(
            appWebTestClient,
            HttpMethod.GET,
            "/emodel/api/records/query?ref=/api/ecos/webapi",
            authorities = AuthRole.USER
        )
            .expectStatus().isOk
        assertThat(appDownstreamHits()).isEqualTo(2)

        // Non-webapi endpoints under /<app>/api/ecos/* remain unaffected.
        executeRequest(appWebTestClient, HttpMethod.GET, "/emodel/api/ecos/other", authorities = AuthRole.USER)
            .expectStatus().isOk
        assertThat(appDownstreamHits()).isEqualTo(3)
    }

    @Test
    fun `custom registered-app routes continue working for ROLE_USER and reject anonymous`() {
        executeRequest(appWebTestClient, HttpMethod.GET, "/emodel/custom/foo/bar", authorities = null)
            .expectStatus().isUnauthorized
        assertThat(appDownstreamHits()).isZero()

        executeRequest(appWebTestClient, HttpMethod.GET, "/emodel/custom/foo/bar", authorities = AuthRole.USER)
            .expectStatus().isOk
            .expectBody(String::class.java).isEqualTo("DOWNSTREAM_REACHED")
        assertThat(appDownstreamHits()).isEqualTo(1)

        // Unregistered app custom route remains denied by anyExchange().denyAll().
        executeRequest(appWebTestClient, HttpMethod.GET, "/unknownapp/custom/foo/bar", authorities = AuthRole.USER)
            .expectStatus().isForbidden
        assertThat(appDownstreamHits()).isEqualTo(1)
    }

    @Test
    fun `legitimate gateway api pub and management routes preserve existing access rules`() {
        executeRequest(appWebTestClient, HttpMethod.GET, "/api/gateway/touch", authorities = null)
            .expectStatus().isUnauthorized
        executeRequest(appWebTestClient, HttpMethod.GET, "/api/gateway/touch", authorities = AuthRole.USER)
            .expectStatus().isOk

        executeRequest(appWebTestClient, HttpMethod.GET, "/pub/assets/logo.png", authorities = null)
            .expectStatus().isOk
        executeRequest(appWebTestClient, HttpMethod.GET, "/emodel/pub/status", authorities = null)
            .expectStatus().isOk

        executeRequest(appWebTestClient, HttpMethod.GET, "/management/health", authorities = null)
            .expectStatus().isOk
        executeRequest(appWebTestClient, HttpMethod.GET, "/management/info", authorities = null)
            .expectStatus().isOk
        executeRequest(appWebTestClient, HttpMethod.GET, "/management/prometheus", authorities = null)
            .expectStatus().isOk

        executeRequest(appWebTestClient, HttpMethod.GET, "/management/metrics", authorities = AuthRole.USER)
            .expectStatus().isForbidden
        executeRequest(appWebTestClient, HttpMethod.GET, "/management/metrics", authorities = AuthRole.ADMIN)
            .expectStatus().isOk
        executeRequest(appWebTestClient, HttpMethod.GET, "/emodel/management/health", authorities = AuthRole.USER)
            .expectStatus().isForbidden
        executeRequest(appWebTestClient, HttpMethod.GET, "/emodel/management/health", authorities = AuthRole.SYSTEM)
            .expectStatus().isOk
    }

    @Test
    fun `internal webapi deny matcher handles backslashes malformed percent encoding and context paths safely`() {
        val matcher = GatewaySecurityFilter.InternalWebApiDenyMatcher()

        // Backslash separator variants
        assertThat(matcher.isBlockedWebApiPath("/emodel/api\\ecos\\webapi")).isTrue()
        assertThat(matcher.isBlockedWebApiPath("/emodel/foo\\..\\api\\ecos\\webapi")).isTrue()
        assertThat(matcher.isBlockedWebApiPath("/api\\ecos\\webapi")).isTrue()

        // Malformed percent-encoding must not throw
        assertThat(matcher.isBlockedWebApiPath("/emodel/api/ecos/webapi%ZZ")).isFalse()
        assertThat(matcher.isBlockedWebApiPath("/emodel/api/ecos/webapi/%ZZ")).isTrue()
        assertThat(matcher.isBlockedWebApiPath("/emodel/api%2/ecos/webapi")).isFalse()

        // Non-matching similar segment names
        assertThat(matcher.isBlockedWebApiPath("/emodel/api/ecos/webapi2")).isFalse()
        assertThat(matcher.isBlockedWebApiPath("/emodel/api/ecos/webapi-docs")).isFalse()

        // Context path + exact local path vs tampered rawPath
        assertThat(matcher.isBlockedWebApiPath("/api/ecos/webapi", "/gw/api/ecos/webapi", "/gw")).isFalse()
        assertThat(matcher.isBlockedWebApiPath("/api/ecos/webapi", "//api/ecos/webapi", "")).isTrue()

        // Direct ServerWebExchange check
        val exactExchange = MockServerWebExchange.from(MockServerHttpRequest.post("/api/ecos/webapi").build())
        assertThat(matcher.matches(exactExchange).block()?.isMatch).isFalse()

        val proxiedExchange = MockServerWebExchange.from(MockServerHttpRequest.post("/emodel/api/ecos/webapi").build())
        assertThat(matcher.matches(proxiedExchange).block()?.isMatch).isTrue()
    }
}
