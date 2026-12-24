package com.toked.smartshopping.auth

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.tooling.preview.Preview
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import android.widget.Toast
import androidx.lifecycle.Lifecycle
import com.toked.smartshopping.ui.theme.SmartShoppingTheme
import com.toked.smartshopping.home.HomeContent
import com.toked.smartshopping.shopping.*

@Composable
fun RegisterScreen(viewModel: RegisterViewModel, modifier: Modifier = Modifier) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val plans by viewModel.plans.state.collectAsStateWithLifecycle()
    val catalog by viewModel.plans.catalog.state.collectAsStateWithLifecycle()
    val list by viewModel.plans.list.state.collectAsStateWithLifecycle()
    val session by viewModel.plans.session.state.collectAsStateWithLifecycle()
    val picker by viewModel.plans.session.picker.state.collectAsStateWithLifecycle()
    val route by viewModel.plans.route.state.collectAsStateWithLifecycle()
    val map by viewModel.plans.map.state.collectAsStateWithLifecycle()
    val store by viewModel.plans.store.state.collectAsStateWithLifecycle()
    val optimize by viewModel.plans.optimize.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    LaunchedEffect(viewModel, lifecycleOwner, context) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            viewModel.events.collect { event ->
                when (event) {
                    is AuthUiEvent.Notice -> Toast.makeText(context,event.text,Toast.LENGTH_SHORT).show()
                    AuthUiEvent.ClearGoogle -> try { clearGoogleState(context) }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { /* App logout still clears its own session. */ }
                }
            }
        }
    }
    LaunchedEffect(viewModel) { viewModel.start() }
    LaunchedEffect(state.page, state.account?.userId, viewModel) {
        if (state.page == AuthPage.HOME_ENTRY) state.account?.let { viewModel.plans.home(it.userId, it.mode) }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_START) { viewModel.onResume() }
    BackHandler(enabled = state.page in setOf(AuthPage.REGISTER,AuthPage.FORGOT,AuthPage.VERIFY_EMAIL,AuthPage.VERIFY_RESET,AuthPage.RESET_PASSWORD,AuthPage.LINK_GOOGLE)) { viewModel.showLogin() }
    BackHandler(enabled = state.page == AuthPage.ONBOARDING) { viewModel.skipOnboarding() }
    BackHandler(enabled = state.page == AuthPage.HOME_ENTRY || state.page == AuthPage.REGISTER_SUCCESS) { }
    BackHandler(enabled = state.page == AuthPage.SESSIONS) { viewModel.home() }
    AuthContent(state, viewModel::edit, viewModel::submit, viewModel::showLogin,
        viewModel::showRegister, viewModel::skipOnboarding, viewModel::showProfile, viewModel::retryRestore, modifier,
        onSessions = { viewModel.showSessions() }, onMoreSessions = { viewModel.showSessions(more = true) },
        onRevoke = viewModel::revokeSession, onLogout = viewModel::logout, onHome = viewModel::home,
        onGoogle = { scope.launch { viewModel.signInGoogle { nonce -> googleIdToken(context,nonce) } } },
        onForgot = viewModel::showForgot,onResend = viewModel::resend,onContinue = viewModel::continueAfterRegistration,
        onProfileEdit = viewModel::editProfile, onProfileSelect = viewModel::selectProfileReference,
        onProfileSave = viewModel::saveProfile, onProfileReload = viewModel::loadProfile,
        onProfileReferences = viewModel::retryProfileReferences, onProfileDialog = viewModel::profileDialog,
        plans = plans, onPlanAction = viewModel.plans::onAction, catalog = catalog, onCatalogAction = viewModel.plans.catalog::onAction,
        list = list, onListAction = viewModel.plans.list::onAction,
        session = session, onSessionAction = viewModel.plans.session::onAction, picker = picker, onPickerAction = viewModel.plans.session.picker::onAction,
        route = route, onRouteAction = viewModel.plans.route::onAction,
        map = map, onMapAction = viewModel.plans.map::onAction, store = store, onStoreAction = viewModel.plans.store::onAction,
        optimize = optimize, onOptimizeAction = viewModel.plans.optimize::onAction)
}

@Composable
fun AuthContent(
    state: RegisterUiState,
    onEdit: (String, String) -> Unit,
    onSubmit: () -> Unit,
    onLogin: () -> Unit,
    onRegister: () -> Unit,
    onSkip: () -> Unit,
    onProfile: () -> Unit,
    onRetryRestore: () -> Unit,
    modifier: Modifier = Modifier,
    onSessions: () -> Unit = {},
    onMoreSessions: () -> Unit = {},
    onRevoke: (String) -> Unit = {},
    onLogout: (Boolean) -> Unit = {},
    onHome: () -> Unit = {},
    onGoogle: () -> Unit = {},
    onForgot: () -> Unit = {},
    onResend: () -> Unit = {},
    onContinue: () -> Unit = {},
    onProfileEdit: (String, String) -> Unit = { _, _ -> },
    onProfileSelect: (String, String, String) -> Unit = { _, _, _ -> },
    onProfileSave: () -> Unit = {},
    onProfileReload: () -> Unit = {},
    onProfileReferences: () -> Unit = {},
    onProfileDialog: (String) -> Unit = {},
    plans: PlanUiState = PlanUiState(),
    onPlanAction: (PlanAction) -> Unit = {},
    catalog: CatalogUiState = CatalogUiState(),
    onCatalogAction: (CatalogAction)->Unit = {},
    list: ListUiState = ListUiState(),
    onListAction: (ListAction)->Unit = {},
    session: SessionUiState = SessionUiState(),
    onSessionAction: (SessionAction)->Unit = {},
    picker: CatalogUiState = CatalogUiState(),
    onPickerAction: (CatalogAction)->Unit = {},
    route: RouteUiState = RouteUiState(),
    onRouteAction: (RouteAction)->Unit = {},
    map: MapUiState = MapUiState(),
    onMapAction: (MapAction)->Unit = {},
    store: StoreUiState = StoreUiState(),
    onStoreAction: (StoreAction)->Unit = {},
    optimize: OptimizeUiState = OptimizeUiState(),
    onOptimizeAction: (OptimizeAction)->Unit = {},
) {
    if (state.page == AuthPage.ONBOARDING) {
        ShoppingProfileContent(state.profile, onProfileEdit, onProfileSelect, onProfileSave, onSkip,
            onProfileReload, onProfileReferences, onProfileDialog, modifier, ownerEmail = state.account?.email.orEmpty())
        return
    }
    if (state.page == AuthPage.HOME_ENTRY) {
        SessionDialogs(session, onSessionAction)
        // Home leaves the composition while another screen is open; keep its tab so Back returns there.
        val homeState = rememberSaveableStateHolder()
        if (store.open) {
            // While shopping, a chosen product goes to the Session's own quantity and route questions, which wait under this screen.
            StoreContent(store, onStoreAction, plans.copy(retailers = plans.retailers.ifEmpty { map.retailers }), modifier, if (session.open) picker else catalog,
                if (session.open) ({ onStoreAction(StoreAction.Close); onPickerAction(it) }) else onCatalogAction)
            return
        }
        val openStore: (PlanStore) -> Unit = { onStoreAction(StoreAction.Open(it, (if (session.open) picker else catalog).plan?.plan?.categoryIds.orEmpty())) }
        if (session.open) { SessionContent(session, plans, onSessionAction, modifier, picker, onPickerAction, openStore); return }
        if (route.open) {
            RouteContent(route, onRouteAction, modifier)
            return
        }
        if (optimize.open) { OptimizeContent(optimize, plans, onOptimizeAction, modifier); return }
        if (plans.step != PlanStep.CLOSED) {
            PlanContent(plans, onPlanAction, modifier, catalog, onCatalogAction, list, onListAction, openStore)
            return
        }
        homeState.SaveableStateProvider(state.account?.userId.orEmpty()) {
            HomeContent(
                email = state.account?.email.orEmpty(),
                maxStores = state.account?.maxStores ?: 3,
                modeLabel = modeLabel(state.account?.mode),
                onProfile = onProfile,
                onSessions = onSessions,
                onLogout = { onLogout(false) },
                modifier = modifier,
                plans = plans, onPlanAction = onPlanAction,
                session = session, onSessionAction = onSessionAction,
                map = map, onMapAction = onMapAction, onStoreAction = onStoreAction,
            )
        }
        return
    }
    if (state.page in setOf(AuthPage.FORGOT,AuthPage.VERIFY_EMAIL,AuthPage.VERIFY_RESET,AuthPage.RESET_PASSWORD,AuthPage.LINK_GOOGLE,AuthPage.REGISTER_SUCCESS)) {
        Surface(modifier.fillMaxSize(),color = MaterialTheme.colorScheme.background) {
            AuthStepContent(state,onEdit,onSubmit,onLogin,onResend,onContinue,Modifier.fillMaxSize().safeDrawingPadding().imePadding())
        }
        return
    }
    if (state.page == AuthPage.LOGIN_ENTRY) {
        Surface(modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            if (state.passwordResetComplete) {
                ResetPasswordSuccessContent(onLogin, Modifier.fillMaxSize().safeDrawingPadding().imePadding())
            } else LoginContent(state, onEdit, onSubmit, onRegister,
                Modifier.fillMaxSize().safeDrawingPadding().imePadding(),onGoogle,onForgot)
        }
        return
    }
    if (state.page == AuthPage.REGISTER) {
        Surface(modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            RegisterContent(
                state, onEdit, onSubmit, onLogin,
                Modifier.fillMaxSize().safeDrawingPadding().imePadding(), onGoogle,
            )
        }
        return
    }
    Surface(modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Box(Modifier.fillMaxSize().safeDrawingPadding().imePadding(), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = 480.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp)) {
                Text("Smart Shopping", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                when (state.page) {
                    AuthPage.FORGOT,AuthPage.VERIFY_EMAIL,AuthPage.VERIFY_RESET,AuthPage.RESET_PASSWORD,AuthPage.LINK_GOOGLE,AuthPage.REGISTER_SUCCESS -> Unit
                    AuthPage.REGISTER -> Unit
                    AuthPage.STARTING -> {
                        Text("Chào mừng bạn", style = MaterialTheme.typography.headlineMedium)
                        if (state.message == null) CircularProgressIndicator()
                        else {
                            Text(state.message)
                            Button(onRetryRestore, enabled = !state.sending) { Text("Thử lại") }
                            TextButton({ onLogout(false) }, enabled = !state.sending) { Text("Đăng xuất trên thiết bị này") }
                        }
                    }
                    AuthPage.LOGIN_ENTRY -> Unit
                    AuthPage.ONBOARDING -> Unit
                    AuthPage.HOME_ENTRY -> Unit
                    AuthPage.SESSIONS -> SessionsContent(state, onSessions, onMoreSessions, onRevoke, onLogout, onHome)
                }
            }
        }
    }
}

private fun modeLabel(mode: String?) = when (mode) {
    "CHEAPEST" -> "Tiết kiệm nhất"
    "CONVENIENT" -> "Thuận tiện nhất"
    else -> "Cân bằng chi phí và sự thuận tiện"
}

@Preview(showBackground = true)
@Composable
private fun RegistrationPreview() {
    SmartShoppingTheme { AuthContent(RegisterUiState(page = AuthPage.REGISTER), { _, _ -> }, {}, {}, {}, {}, {}, {}) }
}
