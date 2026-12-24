package com.toked.smartshopping.auth

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import com.toked.smartshopping.shopping.*

data class LogoutOutcome(val serverRevoked: Boolean, val localCleared: Boolean)

/** One owner serializes refresh, token persistence and protected requests. Callers own cancellation. */
class AuthSessionRepository(private val api: AuthGateway, private val store: SessionStore) : PlanGateway {
    private val mutex = Mutex()
    private var session: AuthSession? = null
    private var lastLogoutConfirmed = false

    suspend fun save(value: AuthSession) = mutex.withLock {
        store.save(value)
        session = value
        lastLogoutConfirmed = false
    }

    suspend fun restore(): AuthSession? = mutex.withLock {
        session = try { store.load() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { endSession() }
        if (session == null) return@withLock null
        lastLogoutConfirmed = false
        val account = authorized { api.me(it) }
        val current = session ?: throw AuthFailure.SessionEnded()
        if (account.userId != current.account.userId) endSession()
        val updated = AuthSession(account, current.accessToken, current.refreshToken, current.sessionId, current.refreshExpiresAt)
        store.save(updated)
        session = updated
        updated
    }

    suspend fun sessions(cursor: String? = null): AuthSessionPage = mutex.withLock {
        authorized { api.sessions(it, cursor) }
    }

    suspend fun shoppingProfile(): ShoppingProfile = mutex.withLock { authorized { api.shoppingProfile(it) } }
    suspend fun saveShoppingProfile(patch: ProfilePatch): ShoppingProfile = mutex.withLock { authorized { api.saveShoppingProfile(it, patch) } }
    suspend fun references(kind: String, cursor: String?): ReferencePage = mutex.withLock { authorized { api.references(it, kind, cursor) } }
    override suspend fun planMaxStores(): Int = shoppingProfile().maxStores
    override suspend fun planReferences(kind: String, cursor: String?): PlanReferencePage = mutex.withLock { authorized { api.planReferences(it, kind, cursor) } }
    override suspend fun planStores(retailerId: String?, query: String, cursor: String?): PlanStorePage = mutex.withLock { authorized { api.planStores(it, retailerId, query, cursor) } }
    override suspend fun planStore(id: String): PlanStore = mutex.withLock { authorized { api.planStore(it, id) } }
    override suspend fun plans(cursor: String?): PlanPage = mutex.withLock { authorized { api.plans(it, cursor) } }
    override suspend fun plan(id: String): ShoppingPlanView = mutex.withLock { authorized { api.plan(it, id) } }
    override suspend fun catalog(planId: String, filter: CatalogFilter, cursor: String?): CatalogPage = mutex.withLock { authorized { api.catalog(it,planId,filter,cursor) } }
    override suspend fun comparisons(planId: String, filter: CatalogFilter, cursor: String?): ComparisonPage = mutex.withLock { authorized { api.comparisons(it,planId,filter,cursor) } }
    override suspend fun refreshCatalog(planId: String, intent: CatalogRefreshIntent): ShoppingPlan = mutex.withLock { authorized { api.refreshCatalog(it,planId,intent) } }
    override suspend fun productDetail(planId: String, productId: String): CatalogDetail = mutex.withLock { authorized { api.productDetail(it,planId,productId) } }
    override suspend fun savePlan(mutation: PlanMutation): ShoppingPlanView = mutex.withLock { authorized { api.savePlan(it, mutation) } }
    override suspend fun deletePlan(id: String, version: Int) = mutex.withLock { authorized { api.deletePlan(it, id, version) } }
    override suspend fun addItem(planId: String, mutation: PlanMutation): ShoppingPlanView = mutex.withLock { authorized { api.addItem(it, planId, mutation) } }
    override suspend fun changeItem(planId: String, itemId: String, mutation: PlanMutation): ShoppingPlanView = mutex.withLock { authorized { api.changeItem(it, planId, itemId, mutation) } }
    override suspend fun removeItem(planId: String, itemId: String, version: Int, confirmEssential: Boolean): ShoppingPlanView =
        mutex.withLock { authorized { api.removeItem(it, planId, itemId, version, confirmEssential) } }
    override suspend fun reviewPlan(planId: String, version: Int): FinalizationReview = mutex.withLock { authorized { api.reviewPlan(it, planId, version) } }
    override suspend fun finalizePlan(planId: String, mutation: PlanMutation) = mutex.withLock { authorized { api.finalizePlan(it, planId, mutation) } }
    override suspend fun reopenPlan(planId: String, mutation: PlanMutation): ShoppingPlanView = mutex.withLock { authorized { api.reopenPlan(it, planId, mutation) } }
    override suspend fun startSession(planId: String, mutation: PlanMutation): ShoppingSession = mutex.withLock { authorized { api.startSession(it, planId, mutation) } }
    override suspend fun session(id: String): ShoppingSession = mutex.withLock { authorized { api.session(it, id) } }
    override suspend fun sessionOutcome(sessionId: String, itemId: String, mutation: PlanMutation): ShoppingSession =
        mutex.withLock { authorized { api.sessionOutcome(it, sessionId, itemId, mutation) } }
    override suspend fun completeSession(sessionId: String, mutation: PlanMutation): ShoppingHistory = mutex.withLock { authorized { api.completeSession(it, sessionId, mutation) } }
    override suspend fun proposeItem(sessionId: String, mutation: PlanMutation): ItemProposal = mutex.withLock { authorized { api.proposeItem(it, sessionId, mutation) } }
    override suspend fun proposeRoute(sessionId: String, mutation: PlanMutation): RouteProposal = mutex.withLock { authorized { api.proposeRoute(it, sessionId, mutation) } }
    override suspend fun confirmItem(sessionId: String, proposalId: String, mutation: PlanMutation): ShoppingSession =
        mutex.withLock { authorized { api.confirmItem(it, sessionId, proposalId, mutation) } }
    override suspend fun histories(cursor: String?): HistoryPage = mutex.withLock { authorized { api.histories(it, cursor) } }
    override suspend fun saveTemplate(mutation: PlanMutation): ShoppingTemplate = mutex.withLock { authorized { api.saveTemplate(it, mutation) } }
    override suspend fun templates(cursor: String?): TemplatePage = mutex.withLock { authorized { api.templates(it, cursor) } }
    override suspend fun reuseTemplate(templateId: String, mutation: PlanMutation): ReuseRun = mutex.withLock { authorized { api.reuseTemplate(it, templateId, mutation) } }
    override suspend fun reuseRun(planId: String, runId: String): ReuseRun = mutex.withLock { authorized { api.reuseRun(it, planId, runId) } }
    override suspend fun acceptMatches(planId: String, mutation: PlanMutation): ShoppingPlanView = mutex.withLock { authorized { api.acceptMatches(it, planId, mutation) } }
    override suspend fun baskets(planId: String): BasketComparison = mutex.withLock { authorized { api.baskets(it, planId) } }
    override suspend fun optimize(planId: String, mutation: PlanMutation): OptimizationRun = mutex.withLock { authorized { api.optimize(it, planId, mutation) } }
    override suspend fun acceptOptimization(planId: String, runId: String, mutation: PlanMutation): ShoppingPlanView = mutex.withLock { authorized { api.acceptOptimization(it, planId, runId, mutation) } }
    override suspend fun suggest(planId: String, mutation: PlanMutation): SuggestionRun = mutex.withLock { authorized { api.suggest(it, planId, mutation) } }
    override suspend fun acceptSuggestions(planId: String, runId: String, mutation: PlanMutation): ShoppingPlanView = mutex.withLock { authorized { api.acceptSuggestions(it, planId, runId, mutation) } }
    override suspend fun createRoute(planId: String, mutation: PlanMutation): RouteRun = mutex.withLock { authorized { api.createRoute(it, planId, mutation) } }
    override suspend fun routeCandidates(planId: String, start: GeoPoint, radius: Int): RouteCandidates =
        mutex.withLock { authorized { api.routeCandidates(it, planId, start, radius) } }
    override suspend fun geocode(query: String, bias: GeoPoint?): List<AddressOption> = mutex.withLock { authorized { api.geocode(it, query, bias) } }
    override suspend fun mapStores(area: MapArea, retailerIds: List<String>): PlanStorePage = mutex.withLock { authorized { api.mapStores(it, area, retailerIds) } }
    override suspend fun nearestStores(start: GeoPoint, retailerIds: List<String>): List<NearestStore> = mutex.withLock { authorized { api.nearestStores(it, start, retailerIds) } }
    override suspend fun addressAt(point: GeoPoint): AddressOption? = mutex.withLock { authorized { api.addressAt(it, point) } }
    override suspend fun storeCatalog(storeId: String, query: String, cursor: String?): StoreCatalogPage = mutex.withLock { authorized { api.storeCatalog(it, storeId, query, cursor) } }
    override suspend fun saveStore(storeId: String?, mutation: PlanMutation): PlanStore = mutex.withLock { authorized { api.saveStore(it, storeId, mutation) } }
    override suspend fun saveStoreProduct(storeId: String, productId: String?, mutation: PlanMutation): StoreProductChange =
        mutex.withLock { authorized { api.saveStoreProduct(it, storeId, productId, mutation) } }
    override suspend fun setStoreOffer(storeId: String, productId: String, mutation: PlanMutation): StoreProductChange =
        mutex.withLock { authorized { api.setStoreOffer(it, storeId, productId, mutation) } }
    override suspend fun removeStoreProduct(storeId: String, productId: String, version: Int, offerOnly: Boolean): Int =
        mutex.withLock { authorized { api.removeStoreProduct(it, storeId, productId, version, offerOnly) } }
    override suspend fun deleteStore(storeId: String, version: Int) = mutex.withLock { authorized { api.deleteStore(it, storeId, version) } }
    override suspend fun deleteTemplate(id: String, version: Int) = mutex.withLock { authorized { api.deleteTemplate(it, id, version) } }

    suspend fun revoke(id: String): Boolean = mutex.withLock {
        val current = session ?: throw AuthFailure.SessionEnded()
        authorized { api.revoke(it, id) }
        val revokedCurrent = current.sessionId == id
        if (revokedCurrent) { session = null; store.clear() }
        revokedCurrent
    }

    suspend fun logout(all: Boolean = false): LogoutOutcome = mutex.withLock {
        var serverRevoked = lastLogoutConfirmed
        var localCleared = false
        try {
            val current = session ?: store.load()
            if (current != null) {
                session = current
                if (all) authorized { api.logoutAll(it) } else api.logout(current.refreshToken)
                serverRevoked = true
                lastLogoutConfirmed = true
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            serverRevoked = false
            lastLogoutConfirmed = false
        }
        finally {
            session = null
            withContext(NonCancellable) {
                try { store.clear(); localCleared = true } catch (_: Exception) { }
            }
        }
        LogoutOutcome(serverRevoked, localCleared)
    }

    private suspend fun <T> authorized(block: suspend (String) -> T): T {
        val current = session ?: throw AuthFailure.SessionEnded()
        try { return block(current.accessToken) }
        catch (failure: AuthFailure.Http) {
            if (failure.status !in setOf(401, 403)) throw failure
            if (failure.status != 401 || failure.code !in setOf("ACCESS_TOKEN_EXPIRED", "ACCESS_TOKEN_INVALID")) endSession()
        }
        // Once the request might rotate on the server, the previous token must never survive a restart.
        store.clear()
        session = null
        val rotated = try { api.refresh(current) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { endSession() }
        try {
            require(rotated.sessionId == current.sessionId && rotated.account.userId == current.account.userId)
            require(rotated.accessToken != current.accessToken && rotated.refreshToken != current.refreshToken)
            require(withinOriginalSessionExpiry(current.refreshExpiresAt, rotated.refreshExpiresAt))
            store.save(rotated)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            try { api.logout(rotated.refreshToken) } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { }
            endSession()
        }
        session = rotated
        try { return block(rotated.accessToken) }
        catch (failure: AuthFailure.Http) {
            if (failure.status in setOf(401, 403)) endSession()
            throw failure
        }
    }

    private suspend fun endSession(): Nothing {
        session = null
        store.clear()
        throw AuthFailure.SessionEnded()
    }
}
