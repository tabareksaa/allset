package com.allset.mobile

import android.Manifest
import android.graphics.Bitmap
import android.content.pm.PackageManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val Forest = Color(0xFF1E765D)
private val Ink = Color(0xFF172B28)
private val Muted = Color(0xFF78827E)
private val CanvasColor = Color(0xFFF5F7F4)
private val PaleGreen = Color(0xFFE8F4ED)
private val LineColor = Color(0xFFE6EBE6)

private data class Person(val id: String, val name: String, val email: String, val walletAddress: String = "")
private data class FriendGroup(val id: String, val name: String, val ownerId: String, val members: List<Person>)
private data class BillItem(val id: String, val name: String, val quantity: Int, val unitPriceMinor: Long)
private data class BillParticipant(val userId: String, val name: String, val amountMinor: Long, val status: String, val walletAddress: String)
private data class Bill(
    val id: String, val code: String, val merchant: String, val location: String, val table: String,
    val status: String, val totalMinor: Long, val paidMinor: Long, val requestsCreated: Boolean,
    val items: List<BillItem>, val participants: List<BillParticipant>, val expiresAt: Long,
    val merchantWallet: String, val escrowAddress: String, val chainStatus: String,
)
private data class PaymentAssignedItem(val name: String, val quantity: Int, val totalMinor: Long)
private data class PaymentRequest(val id: String, val billId: String, val merchant: String, val code: String, val amountMinor: Long, val status: String, val expiresAt: Long, val billStatus: String, val items: List<PaymentAssignedItem>)
private data class ChatMessage(val id: String, val groupId: String, val senderId: String, val senderName: String, val body: String, val createdAt: Long)
private data class AuthSubmission(val register: Boolean, val name: String, val email: String, val password: String)
private enum class AppTab(val title: String, val symbol: String) { ACCOUNT("Account", "⌂"), PAYMENTS("Payments", "↗"), GROUPS("Groups", "♧"), CHAT("Chat", "☏"), MERCHANT("Business", "▤") }

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PhantomRedirects.deliver(intent?.data)
        val initialCode = intent?.data?.takeIf { it.scheme == "allset" && it.host == "bill" }?.lastPathSegment
        setContent { AllSetApp(initialCode) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        PhantomRedirects.deliver(intent.data)
    }
}

@Composable
private fun AllSetApp(initialCode: String?) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val activity = context as ComponentActivity
    val phantom = remember { PhantomWalletClient(activity) }
    val preferences = remember { context.getSharedPreferences("allset", 0) }
    var token by remember { mutableStateOf(preferences.getString("token", null)) }
    var profile by remember { mutableStateOf<Person?>(null) }
    var groups by remember { mutableStateOf(emptyList<FriendGroup>()) }
    var chatMessages by remember { mutableStateOf(emptyList<ChatMessage>()) }
    var bills by remember { mutableStateOf(emptyList<Bill>()) }
    var requests by remember { mutableStateOf(emptyList<PaymentRequest>()) }
    var activeBill by remember { mutableStateOf<Bill?>(null) }
    var selectedGroupId by remember { mutableStateOf("") }
    var selectedTab by remember { mutableStateOf(AppTab.ACCOUNT) }
    var loading by remember { mutableStateOf(token != null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var pendingAuth by remember { mutableStateOf<AuthSubmission?>(null) }
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    suspend fun refresh(currentToken: String) {
        val data = withContext(Dispatchers.IO) {
            Triple(
                Api.request("/api/groups", token = currentToken).optJSONArray("groups") ?: JSONArray(),
                Api.request("/api/bills", token = currentToken).optJSONArray("bills") ?: JSONArray(),
                Api.request("/api/payments/requests", token = currentToken).optJSONArray("requests") ?: JSONArray(),
            )
        }
        groups = (0 until data.first.length()).map { data.first.getJSONObject(it).toGroup() }
        bills = (0 until data.second.length()).map { data.second.getJSONObject(it).toBill() }
        requests = (0 until data.third.length()).map { data.third.getJSONObject(it).toPaymentRequest() }
        if (selectedGroupId !in groups.map { it.id }) selectedGroupId = groups.firstOrNull()?.id.orEmpty()
        if (activeBill == null || bills.any { it.id == activeBill?.id }) activeBill = bills.firstOrNull { it.id == activeBill?.id } ?: bills.firstOrNull()
    }

    suspend fun refreshChat(currentToken: String, groupId: String) {
        if (groupId.isBlank()) { chatMessages = emptyList(); return }
        val response = withContext(Dispatchers.IO) { Api.request("/api/groups/$groupId/messages", token = currentToken) }
        val rows = response.optJSONArray("messages") ?: JSONArray()
        chatMessages = (0 until rows.length()).map { rows.getJSONObject(it).toChatMessage() }
    }

    fun runAction(action: suspend () -> Unit) {
        scope.launch {
            busy = true
            try { action(); message = null }
            catch (e: Exception) { message = e.message ?: "The action could not be completed." }
            finally { busy = false }
        }
    }

    fun submitAuth(submission: AuthSubmission) {
        runAction {
            val body = JSONObject().put("email", submission.email).put("password", submission.password)
            if (submission.register) body.put("name", submission.name)
            val route = if (submission.register) "/api/auth/register" else "/api/auth/login"
            val result = withContext(Dispatchers.IO) { Api.request(route, "POST", body = body) }
            val received = result.getString("token")
            preferences.edit().putString("token", received).apply()
            token = received
            profile = result.getJSONObject("user").toPerson()
        }
    }

    fun linkWallet() {
        val currentToken = token ?: return
        runAction {
            val walletAddress = phantom.connect()
            val challenge = withContext(Dispatchers.IO) {
                Api.request("/api/wallet/challenge", "POST", currentToken, JSONObject().put("address", walletAddress))
            }
            val signature = phantom.signMessage(challenge.getString("message"), walletAddress)
            val linked = withContext(Dispatchers.IO) {
                Api.request("/api/wallet", "POST", currentToken, JSONObject()
                    .put("address", walletAddress)
                    .put("challengeId", challenge.getString("challengeId"))
                    .put("signature", signature))
            }
            profile = linked.getJSONObject("user").toPerson()
            refresh(currentToken)
        }
    }

    fun scanBill() {
        GmsBarcodeScanning.getClient(context).startScan()
            .addOnSuccessListener { barcode ->
                val scanned = barcode.rawValue.orEmpty()
                val uri = runCatching { Uri.parse(scanned) }.getOrNull()
                val code = uri?.takeIf { it.scheme == "allset" && it.host == "bill" }?.lastPathSegment
                if (code.isNullOrBlank()) {
                    message = "This QR code is not an AllSet bill."
                } else {
                    val currentToken = token ?: return@addOnSuccessListener
                    runAction {
                        val result = withContext(Dispatchers.IO) { Api.request("/public/bills/$code") }
                        activeBill = result.getJSONObject("bill").toBill()
                        selectedTab = AppTab.ACCOUNT
                        refresh(currentToken)
                    }
                }
            }
            .addOnFailureListener { error -> message = error.message ?: "The QR code could not be scanned." }
    }

    suspend fun runWalletTransaction(unsignedBase64: String, currentToken: String): String {
        val expectedAddress = profile?.walletAddress?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Connect your Phantom wallet first.")
        val signedBase64 = phantom.signTransaction(unsignedBase64, expectedAddress)
        return withContext(Dispatchers.IO) {
            Api.request("/api/solana/broadcast", "POST", currentToken,
                JSONObject().put("transaction", signedBase64)).getString("signature")
        }
    }

    fun runEscrowAction(billId: String, action: String) {
        val currentToken = token ?: return
        runAction {
            suspend fun submit(route: String) {
                val prepared = withContext(Dispatchers.IO) {
                    Api.request("/api/bills/$billId/escrow/$route", "POST", currentToken, JSONObject())
                }
                val signature = runWalletTransaction(prepared.getString("transaction"), currentToken)
                var confirmed = false
                var lastError: Exception? = null
                repeat(18) {
                    if (!confirmed) {
                        try {
                            withContext(Dispatchers.IO) {
                                Api.request("/api/bills/$billId/escrow/confirm", "POST", currentToken,
                                    JSONObject().put("kind", prepared.getString("kind")).put("signature", signature))
                            }
                            confirmed = true
                        } catch (error: Exception) {
                            lastError = error
                            val errorText = error.message.orEmpty()
                            val retryable = errorText.contains("cannot be read", ignoreCase = true) ||
                                (errorText.contains("yet", ignoreCase = true) &&
                                    listOf("confirm", "final", "read").any { errorText.contains(it, ignoreCase = true) })
                            if (!retryable) throw error
                            delay(1500)
                        }
                    }
                }
                if (!confirmed) throw lastError ?: IllegalStateException("The on-chain transaction could not be confirmed.")
            }
            if (action == "deposit") {
                val current = withContext(Dispatchers.IO) { Api.request("/api/bills/$billId/escrow", token = currentToken) }
                if (current.isNull("escrow")) submit("initialize")
            }
            submit(action)
            refresh(currentToken)
        }
    }

    val localNetworkPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val submission = pendingAuth
        pendingAuth = null
        if (granted && submission != null) {
            submitAuth(submission)
        } else if (submission != null) {
            message = "Local network access is required to connect to the AllSet server."
        }
    }

    fun authenticate(register: Boolean, name: String, email: String, password: String) {
        val submission = AuthSubmission(register, name, email, password)
        val requiresLocalNetworkPermission = Build.VERSION.SDK_INT >= 37 &&
            context.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED
        if (requiresLocalNetworkPermission) {
            pendingAuth = submission
            localNetworkPermission.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
        } else {
            submitAuth(submission)
        }
    }

    LaunchedEffect(token) {
        val current = token ?: return@LaunchedEffect
        loading = true
        try {
            val me = withContext(Dispatchers.IO) { Api.request("/api/me", token = current).getJSONObject("user") }
            profile = me.toPerson()
            refresh(current)
        } catch (e: Exception) {
            preferences.edit().remove("token").apply()
            token = null
            profile = null
            message = e.message ?: "Could not connect to the server."
        } finally { loading = false }
    }

    LaunchedEffect(token, selectedTab, selectedGroupId) {
        val current = token ?: return@LaunchedEffect
        if (selectedTab != AppTab.CHAT) return@LaunchedEffect
        chatMessages = emptyList()
        while (true) {
            runCatching { refreshChat(current, selectedGroupId) }
            delay(5_000)
        }
    }

    LaunchedEffect(token, initialCode) {
        if (token != null && !initialCode.isNullOrBlank()) {
            try {
                val result = withContext(Dispatchers.IO) { Api.request("/public/bills/${initialCode}").getJSONObject("bill") }
                activeBill = result.toBill()
                selectedTab = AppTab.ACCOUNT
            } catch (e: Exception) { message = e.message ?: "Could not open the QR code." }
        }
    }

    LaunchedEffect(message) { if (message != null) snackbar.showSnackbar(message!!) }

    LaunchedEffect(token) {
        val current = token ?: return@LaunchedEffect
        while (true) {
            delay(15_000)
            runCatching { refresh(current) }
        }
    }

    MaterialTheme(colorScheme = lightColorScheme(primary = Forest, onPrimary = Color.White, background = CanvasColor, surface = Color.White, onSurface = Ink)) {
        if (token == null) {
            AuthScreen(busy = busy, error = message, onSubmit = ::authenticate)
        } else if (loading && profile == null) {
            Box(Modifier.fillMaxSize().background(CanvasColor), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = Forest) }
        } else {
            val currentToken = token!!
            Scaffold(
                containerColor = CanvasColor,
                snackbarHost = { SnackbarHost(snackbar) },
                topBar = {
                    Row(Modifier.fillMaxWidth().background(Color.White).padding(horizontal = 18.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("allset", color = Forest, fontSize = 23.sp, fontWeight = FontWeight.ExtraBold, modifier = Modifier.weight(1f))
                        Text(profile?.name ?: "", color = Muted, fontSize = 12.sp)
                        TextButton(onClick = { preferences.edit().remove("token").apply(); token = null; profile = null; activeBill = null }) { Text("Log out", color = Forest) }
                    }
                },
                bottomBar = {
                    NavigationBar(containerColor = Color.White) {
                        AppTab.entries.forEach { tab ->
                            NavigationBarItem(selected = selectedTab == tab, onClick = { selectedTab = tab }, icon = { Text(tab.symbol, fontSize = 19.sp) }, label = { Text(tab.title, fontSize = 10.sp) })
                        }
                    }
                },
            ) { padding ->
                when (selectedTab) {
                    AppTab.ACCOUNT -> AccountScreen(
                        Modifier.padding(padding), activeBill, groups, selectedGroupId, currentToken, busy,
                        profile = profile,
                        onGroup = { selectedGroupId = it },
                        onRefresh = { runAction { refresh(currentToken) } },
                        onWalletConnect = ::linkWallet,
                        onScan = ::scanBill,
                        onSplitEqual = { ids ->
                            val bill = activeBill ?: return@AccountScreen
                            runAction {
                                val result = withContext(Dispatchers.IO) { Api.request("/api/bills/${bill.id}/split", "POST", currentToken, JSONObject().put("mode", "equal").put("participantIds", JSONArray(ids))) }
                                activeBill = result.getJSONObject("bill").toBill()
                                refresh(currentToken)
                            }
                        },
                        onSplitItems = { ids, assignments ->
                            val bill = activeBill ?: return@AccountScreen
                            runAction {
                                val result = withContext(Dispatchers.IO) { Api.request("/api/bills/${bill.id}/split", "POST", currentToken, JSONObject().put("mode", "items").put("participantIds", JSONArray(ids)).put("assignments", assignments)) }
                                activeBill = result.getJSONObject("bill").toBill()
                                refresh(currentToken)
                            }
                        },
                        onPaymentTab = { selectedTab = AppTab.PAYMENTS },
                    )
                    AppTab.PAYMENTS -> PaymentsScreen(
                        Modifier.padding(padding), requests, currentToken, profile?.walletAddress.orEmpty(), busy,
                        onPay = { request -> runEscrowAction(request.billId, "deposit") },
                        onRefund = { request -> runEscrowAction(request.billId, "refund") },
                        onRefresh = { runAction { refresh(currentToken) } },
                    )
                    AppTab.GROUPS -> GroupsScreen(
                        Modifier.padding(padding), groups, currentToken, busy, profile?.id.orEmpty(),
                        { group, person -> runAction { withContext(Dispatchers.IO) { Api.request("/api/groups/${group.id}/members", "DELETE", currentToken, JSONObject().put("userId", person.id)) }; refresh(currentToken) } },
                        { runAction(it) }, { refresh(currentToken) },
                    )
                    AppTab.CHAT -> ChatScreen(
                        Modifier.padding(padding), groups, selectedGroupId, chatMessages, profile?.id.orEmpty(), busy,
                        onGroup = { selectedGroupId = it },
                        onSend = { body ->
                            val groupId = selectedGroupId
                            runAction {
                                withContext(Dispatchers.IO) {
                                    Api.request("/api/groups/$groupId/messages", "POST", currentToken, JSONObject().put("body", body))
                                }
                                refreshChat(currentToken, groupId)
                            }
                        },
                    )
                    AppTab.MERCHANT -> MerchantScreen(
                        Modifier.padding(padding), bills, activeBill, currentToken, busy, { runAction(it) },
                        { bill -> activeBill = bill; selectedTab = AppTab.ACCOUNT }, { refresh(currentToken) },
                        profile?.walletAddress.orEmpty(), { bill -> runEscrowAction(bill.id, "settle") }, ::linkWallet,
                    )
                }
            }
        }
    }
}

@Composable
private fun AuthScreen(busy: Boolean, error: String?, onSubmit: (Boolean, String, String, String) -> Unit) {
    var register by remember { mutableStateOf(true) }
    var name by remember { mutableStateOf("") }
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    Column(Modifier.fillMaxSize().background(CanvasColor).verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.Center) {
        Text("allset", color = Forest, fontSize = 34.sp, fontWeight = FontWeight.ExtraBold)
        Spacer(Modifier.height(5.dp))
        Text("Split expenses together, with ease.", color = Muted, fontSize = 15.sp)
        Spacer(Modifier.height(22.dp))
        Card(colors = CardDefaults.cardColors(containerColor = Color.White), shape = RoundedCornerShape(20.dp)) {
            Column(Modifier.fillMaxWidth().padding(18.dp)) {
                Text(if (register) "Create account" else "Sign in", color = Ink, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(13.dp))
                if (register) { OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true, modifier = Modifier.fillMaxWidth()) ; Spacer(Modifier.height(8.dp)) }
                OutlinedTextField(email, { email = it }, label = { Text("Email") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(password, { password = it }, label = { Text("Password (at least 10 characters)") }, singleLine = true, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(13.dp))
                Button(onClick = { onSubmit(register, name.trim(), email.trim(), password) }, enabled = !busy && email.isNotBlank() && password.isNotBlank() && (!register || name.isNotBlank()), modifier = Modifier.fillMaxWidth().height(48.dp), colors = ButtonDefaults.buttonColors(containerColor = Forest)) {
                    if (busy) CircularProgressIndicator(Modifier.size(18.dp), color = Color.White, strokeWidth = 2.dp) else Text(if (register) "Create account" else "Sign in", fontWeight = FontWeight.Bold)
                }
                TextButton(onClick = { register = !register }) { Text(if (register) "Already have an account? Sign in" else "New here? Create an account", color = Forest) }
            }
        }
        if (!error.isNullOrBlank()) Text(error, color = Color(0xFFAD493F), modifier = Modifier.padding(top = 12.dp))
        Spacer(Modifier.height(14.dp))
        Text("Server: ${Api.BASE_URL}", color = Muted, fontSize = 11.sp)
    }
}

@Composable
private fun AccountScreen(
    modifier: Modifier, bill: Bill?, groups: List<FriendGroup>, selectedGroupId: String, token: String, busy: Boolean,
    profile: Person?,
    onGroup: (String) -> Unit, onRefresh: () -> Unit, onSplitEqual: (List<String>) -> Unit,
    onSplitItems: (List<String>, JSONArray) -> Unit, onPaymentTab: () -> Unit,
    onWalletConnect: () -> Unit, onScan: () -> Unit,
) {
    var picked by remember(bill?.id, selectedGroupId) { mutableStateOf(emptySet<String>()) }
    var showAssignments by remember { mutableStateOf(false) }
    val group = groups.firstOrNull { it.id == selectedGroupId } ?: groups.firstOrNull()
    LaunchedEffect(group?.id, bill?.id) { picked = group?.members?.map { it.id }?.toSet().orEmpty() }
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        ScreenTitle("Account", "Bills and each person’s share are saved on the server.")
        WalletCard(profile?.walletAddress.orEmpty(), onWalletConnect)
        Spacer(Modifier.height(8.dp))
        OutlinedButton(onClick = onScan, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("Scan QR code") }
        Spacer(Modifier.height(10.dp))
        if (bill == null) {
            InfoCard("No bills yet", "Create a bill from the Business tab, or scan the business QR code.")
            Spacer(Modifier.height(12.dp)); Button(onClick = onRefresh) { Text("Refresh") }
            return@Column
        }
        BillCard(bill)
        Spacer(Modifier.height(13.dp))
        if (!bill.requestsCreated) {
            Text("Group joining the bill", color = Ink, fontWeight = FontWeight.Bold, fontSize = 15.sp)
            Spacer(Modifier.height(7.dp))
            GroupPicker(groups, selectedGroupId, onGroup)
            Spacer(Modifier.height(7.dp))
            group?.members?.forEach { person ->
                Row(Modifier.fillMaxWidth().clickable { picked = if (person.id in picked) picked - person.id else picked + person.id }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = person.id in picked, onCheckedChange = { picked = if (it) picked + person.id else picked - person.id })
                    Column { Text(person.name, color = Ink, fontSize = 13.sp); Text(person.email, color = Muted, fontSize = 10.sp) }
                }
            }
            Spacer(Modifier.height(7.dp))
            Button(onClick = { onSplitEqual(picked.toList()) }, enabled = !busy && picked.isNotEmpty(), modifier = Modifier.fillMaxWidth()) { Text("Split equally and create payment requests") }
            Spacer(Modifier.height(7.dp))
            OutlinedButton(onClick = { showAssignments = true }, enabled = !busy && picked.isNotEmpty(), modifier = Modifier.fillMaxWidth()) { Text("Assign items to people") }
            Spacer(Modifier.height(8.dp))
            Text("Shares cannot be changed after payment requests are created.", color = Muted, fontSize = 11.sp)
        } else {
            SectionLabel("Payment requests", "${moneyMinor(bill.paidMinor)} / ${moneyMinor(bill.totalMinor)}")
            Spacer(Modifier.height(8.dp))
            bill.participants.forEach { participant ->
                Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) { Text(participant.name, color = Ink, fontWeight = FontWeight.SemiBold); Text(if (participant.status == "paid") "Paid" else "Payment pending", color = Muted, fontSize = 11.sp) }
                    Text(moneyMinor(participant.amountMinor), color = Ink, fontWeight = FontWeight.Bold)
                }
            }
            Spacer(Modifier.height(10.dp))
            InfoCard("Devnet test network", "These payments are not real money. Phantom wallets need Devnet SOL and test USDC. The allset-chain program must be deployed to Devnet for escrow payments.")
            Spacer(Modifier.height(10.dp)); TextButton(onClick = onPaymentTab) { Text("Go to payment requests →") }
        }
    }
    if (showAssignments && bill != null) ItemAssignmentsDialog(bill, group?.members.orEmpty().filter { it.id in picked }, onDismiss = { showAssignments = false }, onSubmit = { assignments -> showAssignments = false; onSplitItems(picked.toList(), assignments) })
}

@Composable
private fun WalletCard(walletAddress: String, onConnect: () -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = Color.White), shape = RoundedCornerShape(15.dp)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Phantom wallet", color = Ink, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                Text(if (walletAddress.isBlank()) "Wallet not connected" else "${walletAddress.take(6)}…${walletAddress.takeLast(5)} · Devnet",
                    color = if (walletAddress.isBlank()) Muted else Forest, fontSize = 11.sp)
            }
            OutlinedButton(onClick = onConnect) { Text(if (walletAddress.isBlank()) "Connect" else "Refresh") }
        }
    }
}

@Composable
private fun BillCard(bill: Bill) {
    Card(colors = CardDefaults.cardColors(containerColor = Forest), shape = RoundedCornerShape(19.dp)) {
        Column(Modifier.fillMaxWidth().padding(18.dp)) {
            Text(bill.merchant, color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            Text(listOf(bill.location, bill.table).filter { it.isNotBlank() }.joinToString(" · "), color = Color.White.copy(alpha = .76f), fontSize = 12.sp)
            Spacer(Modifier.height(16.dp)); Text("BILL TOTAL", color = Color.White.copy(alpha = .72f), fontSize = 10.sp, fontWeight = FontWeight.Bold)
            Text(moneyMinor(bill.totalMinor), color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(7.dp)); Text("${bill.code} · ${bill.items.size} items", color = Color.White.copy(alpha = .8f), fontSize = 11.sp)
        }
    }
    Spacer(Modifier.height(10.dp))
    Card(colors = CardDefaults.cardColors(containerColor = Color.White), shape = RoundedCornerShape(16.dp)) {
        Column(Modifier.fillMaxWidth().padding(14.dp)) {
            Text("Bill items", color = Ink, fontWeight = FontWeight.Bold)
            bill.items.forEach { item ->
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("${item.name} × ${item.quantity}", color = Ink, fontSize = 12.sp)
                    Text(moneyMinor(item.unitPriceMinor * item.quantity), color = Ink, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
private fun ItemAssignmentsDialog(bill: Bill, members: List<Person>, onDismiss: () -> Unit, onSubmit: (JSONArray) -> Unit) {
    val assignmentMap = remember(bill.id, members.map { it.id }) { mutableStateMapOf<String, String>().apply { bill.items.forEach { item -> repeat(item.quantity) { unit -> put("${item.id}:$unit", members.firstOrNull()?.id.orEmpty()) } } } }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Assign items") }, text = {
        Column(Modifier.height(380.dp).verticalScroll(rememberScrollState())) {
            Text("Choose who each item belongs to.", color = Muted, fontSize = 12.sp)
            bill.items.forEach { item ->
            Spacer(Modifier.height(10.dp)); Text("${item.name} · ${moneyMinor(item.unitPriceMinor)} / item", color = Ink, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                repeat(item.quantity) { unit -> AssignmentPicker("${item.id}:$unit", if (item.quantity > 1) "Item ${unit + 1}" else "Person", assignmentMap, members) }
            }
        }
    }, confirmButton = { Button(onClick = {
        val list = JSONArray()
        bill.items.forEach { item -> repeat(item.quantity) { unit -> list.put(JSONObject().put("itemId", item.id).put("unitIndex", unit).put("userId", assignmentMap["${item.id}:$unit"])) } }
        onSubmit(list)
    }, enabled = members.isNotEmpty()) { Text("Create requests") } }, dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
}

@Composable
private fun AssignmentPicker(key: String, label: String, assignments: MutableMap<String, String>, members: List<Person>) {
    var expanded by remember(key) { mutableStateOf(false) }
    val person = members.firstOrNull { it.id == assignments[key] }
    Box {
        OutlinedButton(onClick = { expanded = true }, modifier = Modifier.fillMaxWidth()) { Text("$label: ${person?.name ?: "Select a person"}") }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) { members.forEach { p -> DropdownMenuItem(text = { Text(p.name) }, onClick = { assignments[key] = p.id; expanded = false }) } }
    }
}

@Composable
private fun GroupsScreen(
    modifier: Modifier, groups: List<FriendGroup>, token: String, busy: Boolean, currentUserId: String,
    onRemoveMember: (FriendGroup, Person) -> Unit, launch: (suspend () -> Unit) -> Unit, refresh: suspend () -> Unit,
) {
    var createOpen by remember { mutableStateOf(false) }
    var inviteGroup by remember { mutableStateOf<FriendGroup?>(null) }
    var pendingRemoval by remember { mutableStateOf<Pair<FriendGroup, Person>?>(null) }
    Column(modifier.fillMaxSize().padding(16.dp)) {
        ScreenTitle("My groups", "Start a new bill with saved contacts.")
        if (groups.isEmpty()) InfoCard("No groups found", "Create a group and add registered users by email.")
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(groups, key = { it.id }) { group ->
                Card(colors = CardDefaults.cardColors(containerColor = Color.White), shape = RoundedCornerShape(16.dp)) {
                    Column(Modifier.fillMaxWidth().padding(15.dp)) {
                        Text(groupTitle(group), color = Ink, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                        Text("${group.members.size} members", color = Muted, fontSize = 12.sp)
                        group.members.forEach { person ->
                            Row(Modifier.fillMaxWidth().padding(top = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text("${person.name}  ${person.email}", color = Muted, fontSize = 11.sp, modifier = Modifier.weight(1f))
                                if (currentUserId == group.ownerId && person.id != currentUserId) TextButton(onClick = { pendingRemoval = group to person }) { Text("Remove", color = Color(0xFFAD493F)) }
                            }
                        }
                        TextButton(onClick = { inviteGroup = group }) { Text("＋ Add member") }
                    }
                }
            }
        }
        Button(onClick = { createOpen = true }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("＋ New group") }
    }
    if (createOpen) TextInputDialog("New group", "Group name", "Create", onDismiss = { createOpen = false }) { name ->
        createOpen = false
        launch { withContext(Dispatchers.IO) { Api.request("/api/groups", "POST", token, JSONObject().put("name", name)) }; refresh() }
    }
    inviteGroup?.let { group -> TextInputDialog("Add a member to ${groupTitle(group)}", "Registered email address", "Add", onDismiss = { inviteGroup = null }) { email ->
        inviteGroup = null
        launch { withContext(Dispatchers.IO) { Api.request("/api/groups/${group.id}/members", "POST", token, JSONObject().put("email", email)) }; refresh() }
    } }
    pendingRemoval?.let { (group, person) ->
        AlertDialog(
            onDismissRequest = { pendingRemoval = null },
            title = { Text("Remove group member") },
            text = { Text("Remove ${person.name} from ${groupTitle(group)}?") },
            confirmButton = { Button(onClick = { pendingRemoval = null; onRemoveMember(group, person) }) { Text("Remove") } },
            dismissButton = { TextButton(onClick = { pendingRemoval = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun ChatScreen(
    modifier: Modifier,
    groups: List<FriendGroup>,
    selectedGroupId: String,
    messages: List<ChatMessage>,
    currentUserId: String,
    busy: Boolean,
    onGroup: (String) -> Unit,
    onSend: (String) -> Unit,
) {
    var draft by remember { mutableStateOf("") }
    val listState = rememberLazyListState()
    LaunchedEffect(messages.size, selectedGroupId) {
        if (messages.isNotEmpty()) listState.animateScrollToItem(messages.lastIndex)
    }
    val group = groups.firstOrNull { it.id == selectedGroupId }
    Column(modifier.fillMaxSize().padding(16.dp)) {
        ScreenTitle("Group chat", "Messages are shared with everyone in the selected group.")
        if (groups.isNotEmpty()) GroupPicker(groups, selectedGroupId, onGroup)
        Spacer(Modifier.height(10.dp))
        if (groups.isEmpty()) {
            InfoCard("No groups yet", "Create a group and add friends to start chatting.")
        } else {
            Text(group?.let(::groupTitle) ?: "Select a group", color = Ink, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
            Spacer(Modifier.height(8.dp))
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (messages.isEmpty()) {
                    item { InfoCard("No messages yet", "Send the first message to your group.") }
                }
                items(messages, key = { it.id }) { message ->
                    val mine = message.senderId == currentUserId
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = if (mine) Arrangement.End else Arrangement.Start) {
                        Card(
                            modifier = Modifier.fillMaxWidth(.82f),
                            colors = CardDefaults.cardColors(containerColor = if (mine) PaleGreen else Color.White),
                            shape = RoundedCornerShape(16.dp),
                        ) {
                            Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 9.dp)) {
                                if (!mine) Text(message.senderName, color = Forest, fontWeight = FontWeight.Bold, fontSize = 11.sp)
                                Text(message.body, color = Ink, fontSize = 14.sp)
                                Text(chatTime(message.createdAt), color = Muted, fontSize = 10.sp, modifier = Modifier.align(Alignment.End))
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it.take(2000) },
                    modifier = Modifier.weight(1f),
                    placeholder = { Text("Write a message…") },
                    maxLines = 4,
                )
                Button(
                    onClick = { val text = draft.trim(); if (text.isNotEmpty()) { draft = ""; onSend(text) } },
                    enabled = !busy && draft.isNotBlank() && selectedGroupId.isNotBlank(),
                ) { Text("Send") }
            }
        }
    }
}

@Composable
private fun MerchantScreen(
    modifier: Modifier, bills: List<Bill>, activeBill: Bill?, token: String, busy: Boolean,
    launch: (suspend () -> Unit) -> Unit, onOpen: (Bill) -> Unit, refresh: suspend () -> Unit,
    walletAddress: String, onSettle: (Bill) -> Unit, onWalletConnect: () -> Unit,
) {
    var createOpen by remember { mutableStateOf(false) }
    Column(modifier.fillMaxSize().padding(16.dp)) {
        ScreenTitle("Business", "Bills, QR codes, and on-chain payment status.")
        WalletCard(walletAddress, onWalletConnect)
        Spacer(Modifier.height(8.dp))
        OutlinedButton(onClick = { launch { refresh() } }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("Refresh payment status") }
        Spacer(Modifier.height(8.dp))
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(bills, key = { it.id }) { bill ->
                Card(colors = CardDefaults.cardColors(containerColor = Color.White), shape = RoundedCornerShape(16.dp), modifier = Modifier.clickable { onOpen(bill) }) {
                    Column(Modifier.fillMaxWidth().padding(15.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) { Text(bill.merchant, color = Ink, fontWeight = FontWeight.Bold); Text("${bill.code} · ${bill.items.size} items", color = Muted, fontSize = 11.sp) }
                            Text(moneyMinor(bill.totalMinor), color = Forest, fontWeight = FontWeight.Bold)
                        }
                        Spacer(Modifier.height(6.dp))
                        Text("Paid ${moneyMinor(bill.paidMinor)} · Remaining ${moneyMinor((bill.totalMinor - bill.paidMinor).coerceAtLeast(0))}", color = Ink, fontSize = 12.sp)
                        Text("Status: ${bill.chainStatus.ifBlank { if (bill.requestsCreated) "Payment pending" else "Split pending" }} · Time left: ${timeLeft(bill.expiresAt)}", color = Muted, fontSize = 11.sp)
                        if (bill.participants.isNotEmpty()) {
                            Spacer(Modifier.height(5.dp))
                            bill.participants.forEach { participant ->
                                Text("${participant.name}: ${moneyMinor(participant.amountMinor)} · ${participantStatus(participant.status)}", color = Muted, fontSize = 11.sp)
                            }
                        }
                        if (bill.chainStatus == "funded") {
                            Spacer(Modifier.height(8.dp))
                            Button(onClick = { onSettle(bill) }, enabled = !busy && walletAddress.isNotBlank() && walletAddress == bill.merchantWallet, modifier = Modifier.fillMaxWidth()) {
                                Text(if (walletAddress == bill.merchantWallet) "Transfer funds to the business wallet" else "Business Phantom wallet required")
                            }
                        }
                        if (bill.chainStatus == "settled") Text("Devnet USDC was transferred to the business wallet.", color = Forest, fontSize = 11.sp, modifier = Modifier.padding(top = 6.dp))
                    }
                }
            }
            if (bills.isEmpty()) item { InfoCard("No bills", "Create your first bill. Items and amounts are saved on the server.") }
            if (activeBill != null) item { QrCard(activeBill) }
        }
        Button(onClick = { createOpen = true }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("＋ New bill") }
    }
    if (createOpen) NewBillDialog(onDismiss = { createOpen = false }) { merchant, location, table, lines ->
        createOpen = false
        launch {
            val items = parseBillLines(lines)
            val body = JSONObject().put("merchantName", merchant).put("merchantLocation", location).put("tableLabel", table).put("items", items)
            val result = withContext(Dispatchers.IO) { Api.request("/api/bills", "POST", token, body) }
            val bill = result.getJSONObject("bill").toBill()
            refresh()
            onOpen(bill)
        }
    }
}

@Composable
private fun QrCard(bill: Bill) {
    val payload = "allset://bill/${bill.code}"
    Card(colors = CardDefaults.cardColors(containerColor = Color.White), shape = RoundedCornerShape(16.dp)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text("Bill QR code", color = Ink, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp)); QrImage(payload, Modifier.size(210.dp))
            Text("${bill.merchant} · ${moneyMinor(bill.totalMinor)}", color = Muted, fontSize = 12.sp)
            Text("${bill.code} · Scan with your phone camera", color = Forest, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun QrImage(payload: String, modifier: Modifier = Modifier) {
    val bitmap = remember(payload) {
        val matrix = QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, 480, 480)
        Bitmap.createBitmap(matrix.width, matrix.height, Bitmap.Config.ARGB_8888).apply {
            for (y in 0 until matrix.height) for (x in 0 until matrix.width) setPixel(x, y, if (matrix[x, y]) android.graphics.Color.BLACK else android.graphics.Color.WHITE)
        }
    }
    Image(bitmap.asImageBitmap(), contentDescription = "Bill QR code", modifier = modifier)
}

@Composable
private fun PaymentsScreen(
    modifier: Modifier, requests: List<PaymentRequest>, token: String, walletAddress: String, busy: Boolean,
    onPay: (PaymentRequest) -> Unit, onRefund: (PaymentRequest) -> Unit, onRefresh: () -> Unit,
) {
    Column(modifier.fillMaxSize().padding(16.dp)) {
        ScreenTitle("Payment requests", "Pay with Devnet test USDC. Your wallet will ask you to approve each transaction.")
        OutlinedButton(onClick = onRefresh, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("Refresh payments") }
        Spacer(Modifier.height(10.dp))
        if (requests.isEmpty()) InfoCard("No pending requests", "Your payment request will appear here when a friend splits a bill.")
        LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(requests, key = { it.id }) { request ->
                Card(colors = CardDefaults.cardColors(containerColor = Color.White), shape = RoundedCornerShape(16.dp)) {
                    Column(Modifier.fillMaxWidth().padding(15.dp)) {
                        Text(request.merchant, color = Ink, fontWeight = FontWeight.Bold)
                        Text("Bill ${request.code}", color = Muted, fontSize = 11.sp)
                        if (request.items.isNotEmpty()) {
                            Spacer(Modifier.height(7.dp))
                            Text("Items assigned to you", color = Ink, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                            request.items.forEach { item ->
                                Text("${item.name} × ${item.quantity} · ${moneyMinor(item.totalMinor)}", color = Muted, fontSize = 11.sp)
                            }
                        }
                        Spacer(Modifier.height(8.dp)); Text(moneyMinor(request.amountMinor), color = Forest, fontSize = 23.sp, fontWeight = FontWeight.Bold)
                        val expired = System.currentTimeMillis() / 1000 >= request.expiresAt
                        Text(when (request.status) { "paid" -> "Paid on-chain"; "refunded" -> "Refunded"; else -> if (expired) "Expired" else "Payment pending · ${timeLeft(request.expiresAt)}" }, color = Muted, fontSize = 11.sp)
                        if (request.status == "pending" && !expired && request.billStatus !in listOf("settled", "refunded")) {
                            Spacer(Modifier.height(8.dp))
                            if (walletAddress.isBlank()) Text("Connect your Phantom wallet from the Account tab before paying.", color = Muted, fontSize = 11.sp)
                            Button(onClick = { onPay(request) }, enabled = !busy && walletAddress.isNotBlank(), modifier = Modifier.fillMaxWidth()) { Text("Pay with Devnet USDC") }
                        }
                        if (request.status == "paid" && expired && request.billStatus in listOf("refunding", "open")) {
                            Spacer(Modifier.height(8.dp))
                            Button(onClick = { onRefund(request) }, enabled = !busy && walletAddress.isNotBlank(), modifier = Modifier.fillMaxWidth()) { Text("Claim Devnet USDC refund") }
                        }
                    }
                }
            }
            if (requests.isNotEmpty()) item { InfoCard("Test network", "USDC shown here is not real money. Each transfer requires Phantom approval. Your wallet needs test USDC and Devnet SOL for transaction fees.") }
        }
    }
}

private fun timeLeft(expiresAt: Long): String {
    val seconds = (expiresAt - System.currentTimeMillis() / 1000).coerceAtLeast(0)
    return "%02d:%02d".format(seconds / 60, seconds % 60)
}

@Composable
private fun GroupPicker(groups: List<FriendGroup>, selectedId: String, onSelect: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val current = groups.firstOrNull { it.id == selectedId }
    Box {
        OutlinedButton(onClick = { expanded = true }, modifier = Modifier.fillMaxWidth()) { Text(current?.let(::groupTitle) ?: "Select a group") }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) { groups.forEach { group -> DropdownMenuItem(text = { Text(groupTitle(group)) }, onClick = { onSelect(group.id); expanded = false }) } }
    }
}

@Composable
private fun NewBillDialog(onDismiss: () -> Unit, onCreate: (String, String, String, String) -> Unit) {
    var merchant by remember { mutableStateOf("") }; var location by remember { mutableStateOf("") }; var table by remember { mutableStateOf("") }
    var lines by remember { mutableStateOf("") }; var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Create a bill") }, text = {
        Column(Modifier.height(440.dp).verticalScroll(rememberScrollState())) {
            OutlinedTextField(merchant, { merchant = it }, label = { Text("Business name") }, singleLine = true)
            OutlinedTextField(location, { location = it }, label = { Text("Location (optional)") }, singleLine = true)
            OutlinedTextField(table, { table = it }, label = { Text("Table (optional)") }, singleLine = true)
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(lines, { lines = it }, label = { Text("Items") }, placeholder = { Text("Coffee | 2 | 75.00\nCake | 1 | 120.00") }, minLines = 4)
            Text("Enter one item per line as item | quantity | TRY price. On Devnet, the same amount is used as test USDC.", color = Muted, fontSize = 10.sp)
            if (error != null) Text(error!!, color = Color(0xFFAD493F), fontSize = 11.sp)
        }
    }, confirmButton = { Button(onClick = { try { parseBillLines(lines); if (merchant.isBlank()) error = "Enter a business name." else { error = null; onCreate(merchant.trim(),location.trim(),table.trim(),lines) } } catch (e: Exception) { error = e.message } }) { Text("Save bill") } }, dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
}

@Composable
private fun TextInputDialog(title: String, label: String, action: String, onDismiss: () -> Unit, onSubmit: (String) -> Unit) {
    var value by remember { mutableStateOf("") }
    AlertDialog(onDismissRequest = onDismiss, title = { Text(title) }, text = { OutlinedTextField(value, { value = it }, label = { Text(label) }, singleLine = true) }, confirmButton = { Button(onClick = { if (value.isNotBlank()) onSubmit(value.trim()) }, enabled = value.isNotBlank()) { Text(action) } }, dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
}

@Composable
private fun ScreenTitle(title: String, subtitle: String) {
    Text(title, color = Ink, fontSize = 24.sp, fontWeight = FontWeight.Bold)
    Text(subtitle, color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp, bottom = 15.dp))
}

@Composable
private fun InfoCard(title: String, body: String) {
    Card(colors = CardDefaults.cardColors(containerColor = Color.White), shape = RoundedCornerShape(16.dp)) {
        Column(Modifier.fillMaxWidth().padding(16.dp)) { Text(title, color = Ink, fontWeight = FontWeight.Bold); Spacer(Modifier.height(5.dp)); Text(body, color = Muted, fontSize = 12.sp, lineHeight = 18.sp) }
    }
}

@Composable
private fun SectionLabel(title: String, trailing: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) { Text(title, color = Ink, fontWeight = FontWeight.Bold); Text(trailing, color = Forest, fontWeight = FontWeight.Bold) }
}

private fun JSONObject.toPerson() = Person(getString("id"), optString("name"), optString("email"), optString("walletAddress").takeUnless { it == "null" }.orEmpty())
private fun JSONObject.toGroup(): FriendGroup {
    val list = optJSONArray("members") ?: JSONArray()
    return FriendGroup(getString("id"), optString("name"), optString("ownerId"), (0 until list.length()).map { list.getJSONObject(it).toPerson() })
}
private fun JSONObject.toChatMessage() = ChatMessage(
    getString("id"), optString("group_id"), optString("user_id"),
    optString("sender_name", "Member"), optString("body"), optLong("created_at"),
)
private fun JSONObject.toBill(): Bill {
    val rawItems = optJSONArray("items") ?: JSONArray()
    val rawPeople = optJSONArray("participants") ?: JSONArray()
    return Bill(
        id = getString("id"), code = optString("code"), merchant = optString("merchantName"),
        location = optString("merchantLocation"), table = optString("tableLabel"), status = optString("status"),
        totalMinor = optLong("totalMinor"), paidMinor = optLong("paidMinor"), requestsCreated = optBoolean("requestsCreated"),
        items = (0 until rawItems.length()).map { rawItems.getJSONObject(it).let { item -> BillItem(item.getString("id"), item.getString("name"), item.getInt("quantity"), item.getLong("unitPriceMinor")) } },
        participants = (0 until rawPeople.length()).map { rawPeople.getJSONObject(it).let { p -> BillParticipant(p.getString("userId"), p.getString("name"), p.getLong("amountMinor"), p.optString("status"), p.optString("walletAddress").takeUnless { it == "null" }.orEmpty()) } },
        expiresAt = optLong("expiresAt"), merchantWallet = optString("merchantWallet").takeUnless { it == "null" }.orEmpty(),
        escrowAddress = optString("escrowAddress").takeUnless { it == "null" }.orEmpty(), chainStatus = optString("chainStatus").takeUnless { it == "null" }.orEmpty(),
    )
}
private fun JSONObject.toPaymentRequest() = PaymentRequest(
    id = getString("id"), billId = optString("billId"), merchant = optString("merchantName"),
    code = optString("billCode"), amountMinor = optLong("amountMinor"), status = optString("status"),
    expiresAt = optLong("expiresAt"), billStatus = optString("billStatus"),
    items = (optJSONArray("items") ?: JSONArray()).let { list ->
        (0 until list.length()).map { list.getJSONObject(it).let { item -> PaymentAssignedItem(item.getString("name"), item.getInt("quantity"), item.getLong("totalMinor")) } }
    },
)

private fun participantStatus(status: String): String = when (status) {
    "paid" -> "Paid"
    "refunded" -> "Refunded"
    "pending" -> "Payment pending"
    else -> status.replaceFirstChar { it.uppercase(Locale.US) }
}

private fun parseBillLines(raw: String): JSONArray {
    val result = JSONArray()
    raw.lines().filter { it.isNotBlank() }.forEach { line ->
        val parts = line.split("|").map { it.trim() }
        if (parts.size != 3) throw IllegalArgumentException("Enter each item as item | quantity | unit price.")
        val quantity = parts[1].toIntOrNull() ?: throw IllegalArgumentException("Item quantity must be a number.")
        val price = try { BigDecimal(parts[2].replace(',', '.')).movePointRight(2).longValueExact() } catch (_: Exception) { throw IllegalArgumentException("Enter the price in TRY, for example 12.50.") }
        if (parts[0].isBlank() || quantity !in 1..500 || price < 0) throw IllegalArgumentException("Item name, quantity, or price is invalid.")
        result.put(JSONObject().put("name", parts[0]).put("quantity", quantity).put("unitPriceMinor", price))
    }
    if (result.length() == 0) throw IllegalArgumentException("Add at least one item.")
    return result
}

private fun moneyMinor(minor: Long): String = "₺" + "%.2f".format(Locale.US, minor / 100.0)

private fun chatTime(timestamp: Long): String = SimpleDateFormat("HH:mm", Locale.US).format(Date(timestamp * 1000))

private fun groupTitle(group: FriendGroup): String = if (group.name == "Arkadaşlarım") "My Friends" else group.name
