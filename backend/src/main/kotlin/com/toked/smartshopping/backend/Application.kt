package com.toked.smartshopping.backend

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.plugins.statuspages.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.utils.io.readRemaining
import kotlinx.io.readByteArray
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.*
import java.util.UUID
import com.toked.smartshopping.backend.catalog.*

private val wireJson = Json { encodeDefaults = true; explicitNulls = true }
private val requestIdKey = io.ktor.util.AttributeKey<String>("request-id")

suspend fun main(args: Array<String>) {
    require(args.isEmpty() || args.contentEquals(arrayOf("--check-catalog")) || args.contentEquals(arrayOf("--sync-catalog"))) { "Unknown backend command" }
    // CATALOG_PROVIDER=crawldata|catalogflow (default catalogflow). Validated up front; nothing connects until a request.
    CatalogProviders.source()
    fun configuredCatalog() = CatalogProviders.fromEnvironment() ?: throw ProviderFailure(ProviderFailureCode.UNCONFIGURED)
    if (args.contentEquals(arrayOf("--check-catalog"))) {
        configuredCatalog().use { catalog ->
            try { println(checkCatalogConnection(catalog.provider, catalog.source.label)) }
            catch (failure: ProviderFailure) { error("${catalog.source.label} check failed: ${failure.code}; retry_after_seconds=${failure.retryAfterSeconds}") }
        }
        return
    }
    fun required(name: String) = System.getenv(name)?.takeIf { it.isNotBlank() }
        ?: error("Set $name in the local environment before starting the backend")
    fun number(name: String, default: Long) = System.getenv(name)?.toLong() ?: default
    if (args.contentEquals(arrayOf("--sync-catalog"))) {
        val configured = configuredCatalog()
        configured.use { catalog ->
            Database(System.getenv("DB_URL") ?: "jdbc:postgresql://localhost:5432/smart_shopping",
                System.getenv("DB_USER") ?: "smart_shopping_app", required("DB_PASSWORD")).use { database ->
                database.migrate()
                try {
                    // CrawlData is not incremental: the importer uses its full paged path for it.
                    val result = CatalogImporter(database,catalog.provider).sync(maxPages = catalog.source.maxSyncPages)
                    println("Catalog sync (${catalog.source.label}): received=${result.received}; imported=${result.imported}; rejected=${result.rejected}; sources=${result.sources}; partial=${result.partial}.")
                } catch (failure: ProviderFailure) { error("Catalog sync failed: ${failure.code}; retry_after_seconds=${failure.retryAfterSeconds}") }
            }
        }
        return
    }
    val challengeKey = try { java.util.Base64.getDecoder().decode(required("AUTH_CHALLENGE_KEY")) }
        catch (_: IllegalArgumentException) { error("AUTH_CHALLENGE_KEY must be Base64 with at least 32 decoded bytes") }
    require(challengeKey.size >= 32)
    val googleClientId = required("GOOGLE_WEB_CLIENT_ID")
    val mailer = SmtpAuthMailer(required("SMTP_USERNAME"), required("SMTP_PASSWORD"),
        System.getenv("SMTP_HOST") ?: "smtp.gmail.com", number("SMTP_PORT", 587).toInt())
    val db = Database(System.getenv("DB_URL") ?: "jdbc:postgresql://localhost:5432/smart_shopping",
        System.getenv("DB_USER") ?: "smart_shopping_app", required("DB_PASSWORD"))
    try {
        db.migrate()
        val policy = AuthPolicy(number("ACCESS_TTL_SECONDS",900), number("SESSION_TTL_SECONDS",2592000),
            number("AUTH_RATE_LIMIT",20).toInt(), number("AUTH_RATE_WINDOW_SECONDS",60),
            number("LOGIN_LOCK_THRESHOLD",10).toInt(), number("LOGIN_LOCK_SECONDS",900))
        val service = AuthService(db, policy = policy)
        val flows = AuthFlows(db, service, mailer, GoogleTokenVerifier(googleClientId), challengeKey)
        val catalog = CatalogProviders.fromEnvironment()
        // Without GEOAPIFY_API_KEY the route endpoint answers 503 MAP_PROVIDER_UNCONFIGURED; the checklist still works.
        val map = com.toked.smartshopping.backend.map.GeoapifyConfig.fromEnvironment()?.let { com.toked.smartshopping.backend.map.GeoapifyClient(it) }
        try {
            embeddedServer(Netty, host = System.getenv("HTTP_HOST") ?: "127.0.0.1",
                port = number("HTTP_PORT",8080).toInt()) { authModule(service, flows, catalog?.provider, map) }.start(wait = true)
        } finally { catalog?.close(); map?.close() }
    } finally { db.close() }
}

fun Application.authModule(service: AuthService, flows: AuthFlows? = null, catalog: CatalogProvider? = null,
    map: com.toked.smartshopping.backend.map.MapProvider? = null) {
    if (catalog != null) attributes.put(catalogProviderKey, catalog)
    val profiles = service.shoppingProfiles()
    val plans = service.shoppingPlans()
    val planner = map?.let { com.toked.smartshopping.backend.map.RoutePlanner(it) }
    val products = service.productService(catalog)
    fun extended() = flows ?: throw ApiFailure(503, "AUTH_PROVIDER_UNCONFIGURED")
    install(ContentNegotiation) { json(wireJson) }
    intercept(ApplicationCallPipeline.Setup) {
        val id = "req_${UUID.randomUUID()}"
        call.attributes.put(requestIdKey,id)
        call.response.header("X-Request-ID",id)
        call.response.header(HttpHeaders.CacheControl,"no-store")
    }
    install(StatusPages) {
        exception<ApiFailure> { call, failure ->
            if (failure.status == 401 && call.request.path() !in setOf("/api/v1/auth/login", "/api/v1/auth/refresh"))
                call.response.header(HttpHeaders.WWWAuthenticate,"Bearer")
            failure.retryAfter?.let { call.response.header(HttpHeaders.RetryAfter,it.toString()) }
            call.respond(HttpStatusCode.fromValue(failure.status), ErrorEnvelope(ApiError(failure.code,
                "Request could not be completed.", details = failure.details, retryable = failure.status == 429, field_errors = failure.fields), meta(call)))
        }
        exception<SerializationException> { call, _ -> call.respond(HttpStatusCode.BadRequest,
            ErrorEnvelope(ApiError("MALFORMED_REQUEST","Invalid JSON."),meta(call))) }
        exception<Throwable> { call, failure ->
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            // No exception text, request body, headers or SQL values are written to logs.
            call.application.environment.log.error("Unhandled request failure; request_id={}", call.attributes[requestIdKey])
            call.respond(HttpStatusCode.InternalServerError,ErrorEnvelope(ApiError("INTERNAL_ERROR","Internal server error."),meta(call)))
        }
        status(HttpStatusCode.NotFound) { call, _ -> call.respond(HttpStatusCode.NotFound,
            ErrorEnvelope(ApiError("RESOURCE_NOT_FOUND","Resource not found."),meta(call))) }
    }
    routing {
        route("/api/v1") {
            post("/auth/register") {
                val body = body(call,setOf("email","password","confirm_password"),setOf("device_name"))
                val result = withContext(Dispatchers.IO) {
                    service.rateLimit(call.request.local.remoteHost,"register")
                    extended().register(text(body,"email"),text(body,"password"),text(body,"confirm_password"),optionalText(body,"device_name"),call.request.local.remoteHost)
                }
                call.respond(HttpStatusCode.Accepted,Envelope(result,meta(call)))
            }
            post("/auth/login") {
                val body = body(call,setOf("email","password"),setOf("device_name"))
                val result = withContext(Dispatchers.IO) {
                    service.rateLimit(call.request.local.remoteHost,"login")
                    if (flows == null) service.login(text(body,"email"),text(body,"password"),optionalText(body,"device_name"))
                    else flows.login(text(body,"email"),text(body,"password"),optionalText(body,"device_name"),call.request.local.remoteHost)
                }
                respondAuthStep(call, result)
            }
            post("/auth/email/verify") {
                val b = body(call, setOf("challenge_id", "code"))
                val result = withContext(Dispatchers.IO) {
                    service.rateLimit(call.request.local.remoteHost, "verify-email")
                    extended().verifyEmail(text(b,"challenge_id"), text(b,"code"))
                }
                call.respond(Envelope(result, meta(call)))
            }
            post("/auth/email/resend") {
                val b = body(call, setOf("challenge_id"))
                val result = withContext(Dispatchers.IO) {
                    service.rateLimit(call.request.local.remoteHost, "resend")
                    extended().resend(text(b,"challenge_id"), call.request.local.remoteHost)
                }
                call.respond(HttpStatusCode.Accepted, Envelope(result, meta(call)))
            }
            post("/auth/google/challenge") {
                body(call, emptySet())
                val result = withContext(Dispatchers.IO) {
                    service.rateLimit(call.request.local.remoteHost, "google-challenge")
                    extended().googleChallenge()
                }
                call.respond(Envelope(result, meta(call)))
            }
            post("/auth/google") {
                val b = body(call, setOf("challenge_id", "id_token"), setOf("device_name"))
                val result = withContext(Dispatchers.IO) {
                    service.rateLimit(call.request.local.remoteHost, "google")
                    extended().google(text(b,"challenge_id"),text(b,"id_token"),optionalText(b,"device_name"))
                }
                respondAuthStep(call, result)
            }
            post("/auth/google/link") {
                val b = body(call, setOf("challenge_id", "password"))
                val result = withContext(Dispatchers.IO) {
                    service.rateLimit(call.request.local.remoteHost, "google-link")
                    extended().link(text(b,"challenge_id"),text(b,"password"))
                }
                call.respond(Envelope(result, meta(call)))
            }
            post("/auth/password/forgot") {
                val b = body(call, setOf("email"))
                val result = withContext(Dispatchers.IO) {
                    service.rateLimit(call.request.local.remoteHost, "forgot")
                    extended().forgot(text(b,"email"),call.request.local.remoteHost)
                }
                call.respond(HttpStatusCode.Accepted, Envelope(result, meta(call)))
            }
            post("/auth/password/verify") {
                val b = body(call, setOf("challenge_id", "code"))
                val result = withContext(Dispatchers.IO) {
                    service.rateLimit(call.request.local.remoteHost, "verify-reset")
                    extended().verifyReset(text(b,"challenge_id"),text(b,"code"))
                }
                call.respond(Envelope(result, meta(call)))
            }
            post("/auth/password/reset") {
                val b = body(call, setOf("reset_token", "password", "confirm_password"))
                withContext(Dispatchers.IO) {
                    service.rateLimit(call.request.local.remoteHost, "reset")
                    extended().reset(text(b,"reset_token"),text(b,"password"),text(b,"confirm_password"))
                }
                call.respond(HttpStatusCode.NoContent)
            }
            post("/auth/refresh") {
                val body = body(call,setOf("refresh_token"))
                val result = withContext(Dispatchers.IO) {
                    service.rateLimit(call.request.local.remoteHost,"refresh")
                    service.refresh(text(body,"refresh_token"))
                }
                call.respond(Envelope(result,meta(call)))
            }
            post("/auth/logout") {
                val body = body(call,setOf("refresh_token"))
                withContext(Dispatchers.IO) { service.logout(text(body,"refresh_token")) }
                call.respond(HttpStatusCode.NoContent)
            }
            get("/auth/sessions") {
                val limit = call.request.queryParameters["limit"]?.let { it.toIntOrNull()
                    ?: throw ApiFailure(422,"VALIDATION_ERROR",listOf(FieldError("limit","INVALID_INTEGER"))) } ?: 20
                val result = withContext(Dispatchers.IO) { service.sessions(bearer(call),limit,call.request.queryParameters["cursor"]) }
                call.respond(Envelope(result,meta(call)))
            }
            delete("/auth/sessions/{auth_session_id}") {
                withContext(Dispatchers.IO) { service.revoke(bearer(call),call.parameters["auth_session_id"]!!) }
                call.respond(HttpStatusCode.NoContent)
            }
            post("/auth/logout-all") {
                body(call,emptySet())
                withContext(Dispatchers.IO) { service.logoutAll(bearer(call)) }
                call.respond(HttpStatusCode.NoContent)
            }
            get("/me") {
                val result = withContext(Dispatchers.IO) { service.me(bearer(call)) }
                call.respond(Envelope(result,meta(call)))
            }
            get("/me/shopping-profile") {
                val result = withContext(Dispatchers.IO) { profiles.get(bearer(call)) }
                call.respond(Envelope(result, meta(call)))
            }
            patch("/me/shopping-profile") {
                val b = body(call, setOf("expected_version"), setOf("household_size", "default_period",
                    "preferred_category_ids", "avoided_category_ids", "preferred_brand_ids", "avoided_brand_ids",
                    "max_stores", "optimization_mode"), stringsOnly = false)
                val result = withContext(Dispatchers.IO) { profiles.patch(bearer(call), call.request.headers["Idempotency-Key"], b) }
                call.respond(Envelope(result, meta(call)))
            }
            post("/plans") {
                val access = bearer(call)
                val b = body(call, setOf("budget", "currency", "selections", "category_ids"), stringsOnly = false)
                val result = withContext(Dispatchers.IO) { plans.create(access, call.request.headers["Idempotency-Key"], b) }
                result.location?.let { call.response.header(HttpHeaders.Location, it) }
                call.respond(HttpStatusCode.Created, Envelope(result.data, meta(call)))
            }
            get("/plans") {
                val p = call.request.queryParameters
                val result = withContext(Dispatchers.IO) { plans.list(bearer(call), p["status"], queryLimit(call), p["cursor"]) }
                call.respond(Envelope(result, meta(call)))
            }
            get("/plans/{plan_id}") {
                val result = withContext(Dispatchers.IO) { plans.get(bearer(call), call.parameters["plan_id"]!!) }
                call.respond(Envelope(result, meta(call)))
            }
            patch("/plans/{plan_id}") {
                val access = bearer(call)
                val b = body(call, setOf("expected_version"), setOf("budget", "selections", "category_ids"), stringsOnly = false)
                val result = withContext(Dispatchers.IO) { plans.patch(access, call.parameters["plan_id"]!!, call.request.headers["Idempotency-Key"], b) }
                call.respond(Envelope(result.data, meta(call)))
            }
            delete("/plans/{plan_id}") {
                val p = call.request.queryParameters
                if ((p.names() - setOf("expected_version")).isNotEmpty()) throw ApiFailure(400, "UNKNOWN_FIELD")
                val access = bearer(call)
                withContext(Dispatchers.IO) { plans.delete(access, call.parameters["plan_id"]!!, call.request.headers["Idempotency-Key"], p["expected_version"]) }
                call.respond(HttpStatusCode.NoContent)
            }
            post("/plans/{plan_id}/items") {
                val access = bearer(call)
                val b = body(call, setOf("expected_version", "quantity"), setOf("offer_ref", "expected_offer_version", "custom_name", "unit", "priority"), stringsOnly = false)
                val result = withContext(Dispatchers.IO) { plans.addItem(access, call.parameters["plan_id"]!!, call.request.headers["Idempotency-Key"], b) }
                call.respond(HttpStatusCode.Created, Envelope(result.data, meta(call)))
            }
            patch("/plans/{plan_id}/items/{item_id}") {
                val access = bearer(call)
                val b = body(call, setOf("expected_version"), setOf("quantity", "priority"), stringsOnly = false)
                val result = withContext(Dispatchers.IO) { plans.changeItem(access, call.parameters["plan_id"]!!, call.parameters["item_id"]!!, call.request.headers["Idempotency-Key"], b) }
                call.respond(Envelope(result.data, meta(call)))
            }
            delete("/plans/{plan_id}/items/{item_id}") {
                val p = call.request.queryParameters
                if ((p.names() - setOf("expected_version", "confirm_essential")).isNotEmpty()) throw ApiFailure(400, "UNKNOWN_FIELD")
                val access = bearer(call)
                val result = withContext(Dispatchers.IO) { plans.removeItem(access, call.parameters["plan_id"]!!, call.parameters["item_id"]!!,
                    call.request.headers["Idempotency-Key"], p["expected_version"], p["confirm_essential"]) }
                call.respond(Envelope(result.data, meta(call)))
            }
            post("/plans/{plan_id}/finalization-reviews") {
                val access = bearer(call)
                val b = body(call, setOf("expected_version"), setOf("optimization_option_id"), stringsOnly = false)
                val result = withContext(Dispatchers.IO) { plans.review(access, call.parameters["plan_id"]!!, b) }
                call.respond(HttpStatusCode.Created, Envelope(result, meta(call)))
            }
            post("/plans/{plan_id}/finalize") {
                val access = bearer(call)
                val b = body(call, setOf("expected_version", "review_id", "confirm_price_changes"), setOf("confirmed_essential_action_ids"), stringsOnly = false)
                val result = withContext(Dispatchers.IO) { plans.finalize(access, call.parameters["plan_id"]!!, call.request.headers["Idempotency-Key"], b) }
                call.respond(Envelope(result.data, meta(call)))
            }
            post("/plans/{plan_id}/reopen") {
                val access = bearer(call)
                val b = body(call, setOf("expected_version"), stringsOnly = false)
                val result = withContext(Dispatchers.IO) { plans.reopen(access, call.parameters["plan_id"]!!, call.request.headers["Idempotency-Key"], b) }
                call.respond(Envelope(result.data, meta(call)))
            }
            post("/plans/{plan_id}/route-runs") {
                val access = limited(call, service, MAP)
                val b = body(call, setOf("expected_version", "plan_revision", "start_location"), setOf("travel_mode", "manual_stops", "skipped_retailer_ids"), stringsOnly = false)
                val result = plans.createRoute(access, call.parameters["plan_id"]!!, call.request.headers["Idempotency-Key"], b, planner)
                result.location?.let { call.response.header(HttpHeaders.Location, it) }
                call.respond(HttpStatusCode.Accepted, Envelope(result.data, meta(call)))
            }
            get("/plans/{plan_id}/route-candidates") {
                val p = call.request.queryParameters
                if ((p.names() - setOf("latitude", "longitude", "radius_m")).isNotEmpty()) throw ApiFailure(400, "UNKNOWN_FIELD")
                val result = plans.routeCandidates(limited(call, service, MAP), call.parameters["plan_id"]!!, p["latitude"], p["longitude"], p["radius_m"], planner)
                call.respond(Envelope(result, meta(call)))
            }
            get("/plans/{plan_id}/route-runs/{run_id}") {
                val result = withContext(Dispatchers.IO) { plans.routeRun(bearer(call), call.parameters["plan_id"]!!, call.parameters["run_id"]!!) }
                call.respond(Envelope(result, meta(call)))
            }
            post("/plans/{plan_id}/suggestion-runs") {
                val access = limited(call, service, COMPUTE); val b = body(call, setOf("expected_version"), stringsOnly = false)
                val result = withContext(Dispatchers.IO) { plans.createSuggestions(access, call.parameters["plan_id"]!!, call.request.headers["Idempotency-Key"], b) }
                result.location?.let { call.response.header(HttpHeaders.Location, it) }
                call.respond(HttpStatusCode.Accepted, Envelope(result.data, meta(call)))
            }
            get("/plans/{plan_id}/suggestion-runs/{run_id}") {
                val result = withContext(Dispatchers.IO) { plans.suggestionRun(bearer(call), call.parameters["plan_id"]!!, call.parameters["run_id"]!!) }
                call.respond(Envelope(result, meta(call)))
            }
            post("/plans/{plan_id}/suggestion-runs/{run_id}/accept") {
                val access = bearer(call); val b = body(call, setOf("expected_version", "suggestion_ids"), stringsOnly = false)
                val result = withContext(Dispatchers.IO) { plans.acceptSuggestions(access, call.parameters["plan_id"]!!, call.parameters["run_id"]!!, call.request.headers["Idempotency-Key"], b) }
                call.respond(Envelope(result.data, meta(call)))
            }
            get("/plans/{plan_id}/basket-comparisons") {
                val access = limited(call, service, COMPUTE)
                val result = withContext(Dispatchers.IO) { plans.baskets(access, call.parameters["plan_id"]!!) }
                call.respond(Envelope(result, meta(call)))
            }
            post("/plans/{plan_id}/optimization-runs") {
                val access = limited(call, service, COMPUTE)
                val b = body(call, setOf("expected_version", "mode"), setOf("start_location"), stringsOnly = false)
                val result = plans.createOptimization(access, call.parameters["plan_id"]!!, call.request.headers["Idempotency-Key"], b, planner)
                result.location?.let { call.response.header(HttpHeaders.Location, it) }
                call.respond(HttpStatusCode.Accepted, Envelope(result.data, meta(call)))
            }
            get("/plans/{plan_id}/optimization-runs/{run_id}") {
                val result = withContext(Dispatchers.IO) { plans.optimizationRun(bearer(call), call.parameters["plan_id"]!!, call.parameters["run_id"]!!) }
                call.respond(Envelope(result, meta(call)))
            }
            post("/plans/{plan_id}/optimization-runs/{run_id}/accept") {
                val access = bearer(call)
                val b = body(call, setOf("expected_version", "option_id", "action_ids", "confirmed_essential_action_ids"), stringsOnly = false)
                val result = withContext(Dispatchers.IO) { plans.acceptOptimization(access, call.parameters["plan_id"]!!, call.parameters["run_id"]!!, call.request.headers["Idempotency-Key"], b) }
                call.respond(Envelope(result.data, meta(call)))
            }
            post("/plans/{plan_id}/shopping-sessions") {
                val access = bearer(call)
                val b = body(call, setOf("expected_version", "plan_revision"), setOf("route_id"), stringsOnly = false)
                val result = withContext(Dispatchers.IO) { plans.startSession(access, call.parameters["plan_id"]!!, call.request.headers["Idempotency-Key"], b) }
                result.location?.let { call.response.header(HttpHeaders.Location, it) }
                call.respond(HttpStatusCode.Created, Envelope(result.data, meta(call)))
            }
            get("/shopping-sessions/{session_id}") {
                val result = withContext(Dispatchers.IO) { plans.session(bearer(call), call.parameters["session_id"]!!) }
                call.respond(Envelope(result, meta(call)))
            }
            patch("/shopping-sessions/{session_id}/items/{session_item_id}/outcome") {
                val access = bearer(call)
                val b = body(call, setOf("expected_version", "status"), stringsOnly = false)
                val result = withContext(Dispatchers.IO) { plans.itemOutcome(access, call.parameters["session_id"]!!, call.parameters["session_item_id"]!!,
                    call.request.headers["Idempotency-Key"], b) }
                call.respond(Envelope(result.data, meta(call)))
            }
            post("/shopping-sessions/{session_id}/item-change-proposals") {
                val access = bearer(call)
                val b = body(call, setOf("expected_version", "kind", "offer_ref", "expected_offer_version", "quantity"), setOf("item_id", "priority"), stringsOnly = false)
                val result = withContext(Dispatchers.IO) { plans.createItemProposal(access, call.parameters["session_id"]!!, call.request.headers["Idempotency-Key"], b) }
                result.location?.let { call.response.header(HttpHeaders.Location, it) }
                call.respond(HttpStatusCode.Created, Envelope(result.data, meta(call)))
            }
            get("/shopping-sessions/{session_id}/item-change-proposals/{proposal_id}") {
                val result = withContext(Dispatchers.IO) { plans.itemProposal(bearer(call), call.parameters["session_id"]!!, call.parameters["proposal_id"]!!) }
                call.respond(Envelope(result, meta(call)))
            }
            post("/shopping-sessions/{session_id}/item-change-proposals/{proposal_id}/confirm") {
                val access = bearer(call)
                val b = body(call, setOf("expected_version", "accept_route_change"), setOf("route_proposal_id"), stringsOnly = false)
                val result = withContext(Dispatchers.IO) { plans.confirmItemProposal(access, call.parameters["session_id"]!!, call.parameters["proposal_id"]!!,
                    call.request.headers["Idempotency-Key"], b) }
                call.respond(Envelope(result.data, meta(call)))
            }
            delete("/shopping-sessions/{session_id}/item-change-proposals/{proposal_id}") {
                val p = call.request.queryParameters
                if ((p.names() - setOf("expected_version")).isNotEmpty()) throw ApiFailure(400, "UNKNOWN_FIELD")
                val access = bearer(call)
                withContext(Dispatchers.IO) { plans.rejectItemProposal(access, call.parameters["session_id"]!!, call.parameters["proposal_id"]!!,
                    call.request.headers["Idempotency-Key"], p["expected_version"]) }
                call.respond(HttpStatusCode.NoContent)
            }
            post("/shopping-sessions/{session_id}/route-update-proposals") {
                val access = bearer(call)
                val b = body(call, setOf("expected_version", "item_change_proposal_id", "start_location"), stringsOnly = false)
                val result = plans.createRouteProposal(access, call.parameters["session_id"]!!, call.request.headers["Idempotency-Key"], b, planner)
                result.location?.let { call.response.header(HttpHeaders.Location, it) }
                call.respond(HttpStatusCode.Accepted, Envelope(result.data, meta(call)))
            }
            get("/shopping-sessions/{session_id}/route-update-proposals/{route_proposal_id}") {
                val result = withContext(Dispatchers.IO) { plans.routeProposal(bearer(call), call.parameters["session_id"]!!, call.parameters["route_proposal_id"]!!) }
                call.respond(Envelope(result, meta(call)))
            }
            post("/shopping-sessions/{session_id}/complete") {
                val access = bearer(call)
                val b = body(call, setOf("expected_version", "confirmed_skip_pending_ids"), stringsOnly = false)
                val result = withContext(Dispatchers.IO) { plans.completeSession(access, call.parameters["session_id"]!!, call.request.headers["Idempotency-Key"], b) }
                call.respond(Envelope(result.data, meta(call)))
            }
            get("/histories") {
                val p = call.request.queryParameters
                if ((p.names() - setOf("from", "to", "limit", "cursor")).isNotEmpty()) throw ApiFailure(400, "UNKNOWN_FIELD")
                val result = withContext(Dispatchers.IO) { plans.histories(bearer(call), p["from"], p["to"], queryLimit(call), p["cursor"]) }
                call.respond(Envelope(result, meta(call)))
            }
            get("/histories/{history_id}") {
                val result = withContext(Dispatchers.IO) { plans.history(bearer(call), call.parameters["history_id"]!!) }
                call.respond(Envelope(result, meta(call)))
            }
            post("/templates") {
                val access = bearer(call)
                val b = body(call, setOf("name"), setOf("source_plan_id", "source_history_id"), stringsOnly = false)
                val result = withContext(Dispatchers.IO) { plans.createTemplate(access, call.request.headers["Idempotency-Key"], b) }
                result.location?.let { call.response.header(HttpHeaders.Location, it) }
                call.respond(HttpStatusCode.Created, Envelope(result.data, meta(call)))
            }
            get("/templates") {
                val p = call.request.queryParameters
                if ((p.names() - setOf("q", "limit", "cursor")).isNotEmpty()) throw ApiFailure(400, "UNKNOWN_FIELD")
                val result = withContext(Dispatchers.IO) { plans.templates(bearer(call), p["q"], queryLimit(call), p["cursor"]) }
                call.respond(Envelope(result, meta(call)))
            }
            get("/templates/{template_id}") {
                val result = withContext(Dispatchers.IO) { plans.template(bearer(call), call.parameters["template_id"]!!) }
                call.respond(Envelope(result, meta(call)))
            }
            delete("/templates/{template_id}") {
                val p = call.request.queryParameters
                if ((p.names() - setOf("expected_version")).isNotEmpty()) throw ApiFailure(400, "UNKNOWN_FIELD")
                val access = bearer(call)
                withContext(Dispatchers.IO) { plans.deleteTemplate(access, call.parameters["template_id"]!!, call.request.headers["Idempotency-Key"], p["expected_version"]) }
                call.respond(HttpStatusCode.NoContent)
            }
            post("/templates/{template_id}/reuse") {
                val access = bearer(call)
                val b = body(call, setOf("expected_template_version", "budget", "currency", "selections", "category_ids"), stringsOnly = false)
                val result = withContext(Dispatchers.IO) { plans.reuseTemplate(access, call.parameters["template_id"]!!, call.request.headers["Idempotency-Key"], b) }
                val run = result.data.jsonObject
                // A replay finds the job already done or leased; refresh() then returns without new work.
                val ticket = CatalogTicket(run.getValue("resource_id").jsonPrimitive.content, run.getValue("input_version").jsonPrimitive.int)
                this@authModule.launch { products.refresh(ticket) }
                result.location?.let { call.response.header(HttpHeaders.Location, it) }
                call.respond(HttpStatusCode.Accepted, Envelope(result.data, meta(call)))
            }
            get("/plans/{plan_id}/template-reuse-runs/{run_id}") {
                val access = bearer(call)
                val id = call.parameters["plan_id"]!!
                val result = withContext(Dispatchers.IO) { plans.templateRun(access, id, call.parameters["run_id"]!!) }
                // Polling resumes an interrupted catalog job, like GET catalog does.
                products.pending(access, id)?.let { ticket -> this@authModule.launch { products.refresh(ticket) } }
                call.respond(Envelope(result, meta(call)))
            }
            post("/plans/{plan_id}/template-matches/accept") {
                val access = bearer(call)
                val b = body(call, setOf("expected_version", "run_id", "matches"), stringsOnly = false)
                val result = withContext(Dispatchers.IO) { plans.acceptTemplateMatches(access, call.parameters["plan_id"]!!, call.request.headers["Idempotency-Key"], b) }
                call.respond(Envelope(result.data, meta(call)))
            }
            get("/plans/{plan_id}/catalog") {
                val access = limited(call, service, SEARCH)
                val id = call.parameters["plan_id"]!!
                val p = call.request.queryParameters
                if ((p.names() - setOf("retailer_id","store_id","category_id","q","brand_id","sort","limit","cursor")).isNotEmpty()) throw ApiFailure(400,"UNKNOWN_FIELD")
                val result = products.catalog(access,id,CatalogFilter(p["retailer_id"],p["store_id"],p["category_id"],p["q"],p["brand_id"],p["sort"] ?: "RELEVANCE",queryLimit(call),p["cursor"]))
                products.pending(access,id)?.let { ticket -> this@authModule.launch { products.refresh(ticket) } }
                call.respond(Envelope(result,meta(call)))
            }
            get("/plans/{plan_id}/product-comparisons") {
                val p = call.request.queryParameters
                if ((p.names() - setOf("q","category_id","limit","cursor")).isNotEmpty()) throw ApiFailure(400,"UNKNOWN_FIELD")
                call.respond(Envelope(products.comparisons(limited(call, service, SEARCH),call.parameters["plan_id"]!!,p["q"],p["category_id"],queryLimit(call),p["cursor"]),meta(call)))
            }
            post("/plans/{plan_id}/catalog-refresh") {
                val b = body(call,setOf("expected_version"),stringsOnly=false)
                val result = products.requestRefresh(bearer(call),call.parameters["plan_id"]!!,call.request.headers["Idempotency-Key"],b)
                val ticket = products.ticket(result)
                this@authModule.launch { products.refresh(ticket) }
                call.respond(HttpStatusCode.Accepted,Envelope(result.data,meta(call)))
            }
            get("/products/{product_id}") {
                val planId = call.request.queryParameters["plan_id"] ?: throw ApiFailure(422,"VALIDATION_ERROR",listOf(FieldError("plan_id","REQUIRED")))
                call.respond(Envelope(products.detail(bearer(call),planId,call.parameters["product_id"]!!),meta(call)))
            }
            get("/map/stores") {
                val p = call.request.queryParameters
                call.respond(Envelope(plans.stores(limited(call, service, if (p["bbox"] == null) SEARCH else MAP), p["bbox"], p["q"], p["retailer_ids"], queryLimit(call), p["cursor"], map), meta(call)))
            }
            post("/map/nearest-stores") {
                val access = limited(call, service, MAP)
                call.respond(Envelope(plans.nearestStores(access, body(call, setOf("start_location", "retailer_ids"), setOf("travel_mode"), stringsOnly = false), planner), meta(call)))
            }
            post("/map/geocode") {
                val access = limited(call, service, MAP)
                call.respond(Envelope(plans.geocode(access, body(call, setOf("query"), setOf("bias"), stringsOnly = false), map), meta(call)))
            }
            post("/map/reverse-geocode") {
                val access = limited(call, service, MAP)
                call.respond(Envelope(plans.reverseGeocode(access, body(call, setOf("location"), stringsOnly = false), map), meta(call)))
            }
            get("/stores/{store_id}") {
                val result = withContext(Dispatchers.IO) { plans.store(bearer(call), call.parameters["store_id"]!!) }
                call.respond(Envelope(result, meta(call)))
            }
            get("/stores/{store_id}/catalog") {
                val p = call.request.queryParameters
                if ((p.names() - setOf("category_id", "q", "limit", "cursor")).isNotEmpty()) throw ApiFailure(400, "UNKNOWN_FIELD")
                call.respond(Envelope(products.storeCatalog(limited(call, service, SEARCH), call.parameters["store_id"]!!, p["category_id"], p["q"], queryLimit(call), p["cursor"]), meta(call)))
            }
            post("/private-stores") {
                val access = bearer(call)
                val b = body(call, setOf("name", "location"), setOf("address", "confirm_duplicate"), stringsOnly = false)
                val result = withContext(Dispatchers.IO) { plans.createStore(access, call.request.headers["Idempotency-Key"], b) }
                result.location?.let { call.response.header(HttpHeaders.Location, it) }
                call.respond(HttpStatusCode.Created, Envelope(result.data, meta(call)))
            }
            patch("/private-stores/{store_id}") {
                val access = bearer(call)
                val b = body(call, setOf("expected_version"), setOf("name", "location", "address"), stringsOnly = false)
                val result = withContext(Dispatchers.IO) { plans.changeStore(access, call.parameters["store_id"]!!, call.request.headers["Idempotency-Key"], b) }
                call.respond(Envelope(result.data, meta(call)))
            }
            delete("/private-stores/{store_id}") {
                val access = bearer(call); val p = call.request.queryParameters
                if ((p.names() - "expected_version").isNotEmpty()) throw ApiFailure(400, "UNKNOWN_FIELD")
                withContext(Dispatchers.IO) { plans.deleteStore(access, call.parameters["store_id"]!!, call.request.headers["Idempotency-Key"], p["expected_version"]) }
                call.respond(HttpStatusCode.NoContent)
            }
            post("/private-stores/{store_id}/products") {
                val access = bearer(call)
                val b = body(call, setOf("expected_version", "category_id", "unit"), setOf("product_id", "custom_name", "package_size"), stringsOnly = false)
                val result = withContext(Dispatchers.IO) { plans.addStoreProduct(access, call.parameters["store_id"]!!, call.request.headers["Idempotency-Key"], b) }
                call.respond(HttpStatusCode.Created, Envelope(result.data, meta(call)))
            }
            patch("/private-stores/{store_id}/products/{product_id}") {
                val access = bearer(call)
                val b = body(call, setOf("expected_version"), setOf("custom_name", "category_id", "package_size", "unit", "status"), stringsOnly = false)
                val result = withContext(Dispatchers.IO) { plans.changeStoreProduct(access, call.parameters["store_id"]!!, call.parameters["product_id"]!!, call.request.headers["Idempotency-Key"], b) }
                call.respond(Envelope(result.data, meta(call)))
            }
            put("/private-stores/{store_id}/products/{product_id}/offer") {
                val access = bearer(call)
                val b = body(call, setOf("expected_version", "price", "currency", "observed_at", "stock_status"), stringsOnly = false)
                val result = withContext(Dispatchers.IO) { plans.setStoreOffer(access, call.parameters["store_id"]!!, call.parameters["product_id"]!!, call.request.headers["Idempotency-Key"], b) }
                call.respond(Envelope(result.data, meta(call)))
            }
            for (offerOnly in listOf(false, true)) delete("/private-stores/{store_id}/products/{product_id}" + if (offerOnly) "/offer" else "") {
                val access = bearer(call); val p = call.request.queryParameters
                if ((p.names() - "expected_version").isNotEmpty()) throw ApiFailure(400, "UNKNOWN_FIELD")
                val result = withContext(Dispatchers.IO) { plans.removeStoreProduct(access, call.parameters["store_id"]!!, call.parameters["product_id"]!!,
                    call.request.headers["Idempotency-Key"], p["expected_version"], offerOnly) }
                call.respond(Envelope(result.data, meta(call)))
            }
            for (kind in listOf("categories", "brands", "retailers")) get("/$kind") {
                val parameters = call.request.queryParameters
                val limit = parameters["limit"]?.toIntOrNull() ?: if (parameters["limit"] == null) 20
                    else throw ApiFailure(422, "VALIDATION_ERROR", listOf(FieldError("limit", "INVALID_INTEGER")))
                val result = withContext(Dispatchers.IO) {
                    profiles.references(bearer(call), kind, parameters["q"], parameters["parent_id"], limit, parameters["cursor"])
                }
                call.respond(Envelope(result, meta(call)))
            }
        }
    }
}

private suspend fun respondAuthStep(call: ApplicationCall, result: Any) {
    when (result) {
        is AuthResult -> call.respond(Envelope(result, meta(call)))
        is ChallengeDto -> call.respond(HttpStatusCode.Accepted, Envelope(result, meta(call)))
        else -> error("Unsupported authentication step")
    }
}

private fun meta(call: ApplicationCall) = Meta(call.attributes[requestIdKey])
private fun queryLimit(call: ApplicationCall): Int = call.request.queryParameters["limit"]?.let {
    it.toIntOrNull() ?: throw ApiFailure(422, "VALIDATION_ERROR", listOf(FieldError("limit", "INVALID_INTEGER")))
} ?: 20
/** Group name to requests per minute for one User. The app polls a loading catalog 40 times a minute, so SEARCH leaves room for that. */
private val SEARCH = "search" to 120
private val MAP = "map" to 30
private val COMPUTE = "compute" to 30
private suspend fun limited(call: ApplicationCall, service: AuthService, group: Pair<String, Int>): String {
    val access = bearer(call)
    withContext(Dispatchers.IO) { service.userRateLimit(access, group.first, group.second) }
    return access
}
private fun bearer(call: ApplicationCall): String {
    val header = call.request.headers[HttpHeaders.Authorization] ?: throw ApiFailure(401,"AUTH_REQUIRED")
    val pieces = header.split(' ')
    if (pieces.size != 2 || !pieces[0].equals("Bearer",true) || pieces[1].isBlank()) throw ApiFailure(401,"ACCESS_TOKEN_INVALID")
    return pieces[1]
}

private suspend fun body(call: ApplicationCall, required: Set<String>, optional: Set<String> = emptySet(), stringsOnly: Boolean = true): JsonObject {
    if (!call.request.contentType().match(ContentType.Application.Json)) throw ApiFailure(400,"MALFORMED_REQUEST")
    // Bounded read prevents a large credential request from allocating an unbounded body.
    val bytes = call.receiveChannel().readRemaining(8193).readByteArray()
    if (bytes.size > 8192) throw ApiFailure(400,"MALFORMED_REQUEST")
    val parsed = wireJson.parseToJsonElement(bytes.decodeToString()) as? JsonObject ?: throw ApiFailure(400,"MALFORMED_REQUEST")
    if ((parsed.keys - required - optional).isNotEmpty()) throw ApiFailure(400,"UNKNOWN_FIELD")
    if (!parsed.keys.containsAll(required)) throw ApiFailure(400,"MALFORMED_REQUEST")
    if (stringsOnly) {
        required.forEach { text(parsed,it) }
        optional.forEach { optionalText(parsed,it) }
    }
    return parsed
}

private fun text(body: JsonObject, name: String): String {
    val value = body[name] as? JsonPrimitive ?: throw ApiFailure(400,"MALFORMED_REQUEST")
    if (!value.isString) throw ApiFailure(400,"MALFORMED_REQUEST")
    return value.content
}

private fun optionalText(body: JsonObject, name: String): String? = if (name in body) text(body,name) else null
