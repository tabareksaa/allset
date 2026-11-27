package com.allset.mobile

import android.Manifest
import android.graphics.Bitmap
import android.content.pm.PackageManager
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal

private val Forest = Color(0xFF1E765D)
private val Ink = Color(0xFF172B28)
private val Muted = Color(0xFF78827E)
private val CanvasColor = Color(0xFFF5F7F4)
private val PaleGreen = Color(0xFFE8F4ED)
private val LineColor = Color(0xFFE6EBE6)

private data class Person(val id: String, val name: String, val email: String)
private data class FriendGroup(val id: String, val name: String, val members: List<Person>)
private data class BillItem(val id: String, val name: String, val quantity: Int, val unitPriceMinor: Long)
private data class BillParticipant(val userId: String, val name: String, val amountMinor: Long, val status: String)
private data class Bill(
    val id: String, val code: String, val merchant: String, val location: String, val table: String,
    val status: String, val totalMinor: Long, val paidMinor: Long, val requestsCreated: Boolean,
    val items: List<BillItem>, val participants: List<BillParticipant>, val expiresAt: Long,
)
private data class PaymentRequest(val id: String, val merchant: String, val code: String, val amountMinor: Long, val status: String)
private data class AuthSubmission(val register: Boolean, val name: String, val email: String, val password: String)
private enum class AppTab(val title: String, val symbol: String) { ACCOUNT("Hesap", "⌂"), PAYMENTS("Ödemeler", "↗"), GROUPS("Gruplar", "♧"), MERCHANT("İşletme", "▤") }

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val initialCode = intent?.data?.takeIf { it.scheme == "allset" && it.host == "bill" }?.lastPathSegment
        setContent { AllSetApp(initialCode) }
    }
}

@Composable
private fun AllSetApp(initialCode: String?) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val preferences = remember { context.getSharedPreferences("allset", 0) }
    var token by remember { mutableStateOf(preferences.getString("token", null)) }
    var profile by remember { mutableStateOf<Person?>(null) }
    var groups by remember { mutableStateOf(emptyList<FriendGroup>()) }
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

    fun runAction(action: suspend () -> Unit) {
        scope.launch {
            busy = true
            try { action(); message = null }
            catch (e: Exception) { message = e.message ?: "İşlem tamamlanamadı." }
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

    val localNetworkPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val submission = pendingAuth
        pendingAuth = null
        if (granted && submission != null) {
            submitAuth(submission)
        } else if (submission != null) {
            message = "AllSet sunucusuna bağlanmak için Yerel ağ izni gerekli."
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
            message = e.message ?: "Sunucuya bağlanılamadı."
        } finally { loading = false }
    }

    LaunchedEffect(token, initialCode) {
        if (token != null && !initialCode.isNullOrBlank()) {
            try {
                val result = withContext(Dispatchers.IO) { Api.request("/public/bills/${initialCode}").getJSONObject("bill") }
                activeBill = result.toBill()
                selectedTab = AppTab.ACCOUNT
            } catch (e: Exception) { message = e.message ?: "QR kod açılamadı." }
        }
    }

    LaunchedEffect(message) { if (message != null) snackbar.showSnackbar(message!!) }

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
                        TextButton(onClick = { preferences.edit().remove("token").apply(); token = null; profile = null; activeBill = null }) { Text("Çıkış", color = Forest) }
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
                        onGroup = { selectedGroupId = it },
                        onRefresh = { runAction { refresh(currentToken) } },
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
                    AppTab.PAYMENTS -> PaymentsScreen(Modifier.padding(padding), requests, currentToken)
                    AppTab.GROUPS -> GroupsScreen(Modifier.padding(padding), groups, currentToken, busy, { runAction(it) }, { refresh(currentToken) })
                    AppTab.MERCHANT -> MerchantScreen(Modifier.padding(padding), bills, activeBill, currentToken, busy, { runAction(it) }, { bill -> activeBill = bill; selectedTab = AppTab.ACCOUNT }, { refresh(currentToken) })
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
        Text("Hesabı birlikte, kolayca bölüş.", color = Muted, fontSize = 15.sp)
        Spacer(Modifier.height(22.dp))
        Card(colors = CardDefaults.cardColors(containerColor = Color.White), shape = RoundedCornerShape(20.dp)) {
            Column(Modifier.fillMaxWidth().padding(18.dp)) {
                Text(if (register) "Hesap oluştur" else "Giriş yap", color = Ink, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(13.dp))
                if (register) { OutlinedTextField(name, { name = it }, label = { Text("Adın") }, singleLine = true, modifier = Modifier.fillMaxWidth()) ; Spacer(Modifier.height(8.dp)) }
                OutlinedTextField(email, { email = it }, label = { Text("E-posta") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(password, { password = it }, label = { Text("Şifre (en az 10 karakter)") }, singleLine = true, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(13.dp))
                Button(onClick = { onSubmit(register, name.trim(), email.trim(), password) }, enabled = !busy && email.isNotBlank() && password.isNotBlank() && (!register || name.isNotBlank()), modifier = Modifier.fillMaxWidth().height(48.dp), colors = ButtonDefaults.buttonColors(containerColor = Forest)) {
                    if (busy) CircularProgressIndicator(Modifier.size(18.dp), color = Color.White, strokeWidth = 2.dp) else Text(if (register) "Hesap oluştur" else "Giriş yap", fontWeight = FontWeight.Bold)
                }
                TextButton(onClick = { register = !register }) { Text(if (register) "Zaten hesabın var mı? Giriş yap" else "Yeni misin? Hesap oluştur", color = Forest) }
            }
        }
        if (!error.isNullOrBlank()) Text(error, color = Color(0xFFAD493F), modifier = Modifier.padding(top = 12.dp))
        Spacer(Modifier.height(14.dp))
        Text("Sunucu: ${Api.BASE_URL}", color = Muted, fontSize = 11.sp)
    }
}

@Composable
private fun AccountScreen(
    modifier: Modifier, bill: Bill?, groups: List<FriendGroup>, selectedGroupId: String, token: String, busy: Boolean,
    onGroup: (String) -> Unit, onRefresh: () -> Unit, onSplitEqual: (List<String>) -> Unit,
    onSplitItems: (List<String>, JSONArray) -> Unit, onPaymentTab: () -> Unit,
) {
    var picked by remember(bill?.id, selectedGroupId) { mutableStateOf(emptySet<String>()) }
    var showAssignments by remember { mutableStateOf(false) }
    val group = groups.firstOrNull { it.id == selectedGroupId } ?: groups.firstOrNull()
    LaunchedEffect(group?.id, bill?.id) { picked = group?.members?.map { it.id }?.toSet().orEmpty() }
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        ScreenTitle("Hesap", "Adisyon ve kişi payları sunucuda saklanır.")
        if (bill == null) {
            InfoCard("Henüz adisyon yok", "İşletme sekmesinden adisyon oluşturabilir ya da işletmenin QR kodunu okutabilirsin.")
            Spacer(Modifier.height(12.dp)); Button(onClick = onRefresh) { Text("Yenile") }
            return@Column
        }
        BillCard(bill)
        Spacer(Modifier.height(13.dp))
        if (!bill.requestsCreated) {
            Text("Ödemeye katılacak grup", color = Ink, fontWeight = FontWeight.Bold, fontSize = 15.sp)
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
            Button(onClick = { onSplitEqual(picked.toList()) }, enabled = !busy && picked.isNotEmpty(), modifier = Modifier.fillMaxWidth()) { Text("Eşit bölüştür ve talepleri oluştur") }
            Spacer(Modifier.height(7.dp))
            OutlinedButton(onClick = { showAssignments = true }, enabled = !busy && picked.isNotEmpty(), modifier = Modifier.fillMaxWidth()) { Text("Ürünleri kişilere ata") }
            Spacer(Modifier.height(8.dp))
            Text("Ödeme talepleri oluşturulunca paylar değiştirilemez.", color = Muted, fontSize = 11.sp)
        } else {
            SectionLabel("Ödeme talepleri", "${moneyMinor(bill.paidMinor)} / ${moneyMinor(bill.totalMinor)}")
            Spacer(Modifier.height(8.dp))
            bill.participants.forEach { participant ->
                Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) { Text(participant.name, color = Ink, fontWeight = FontWeight.SemiBold); Text(if (participant.status == "paid") "Ödendi" else "Ödeme bekliyor", color = Muted, fontSize = 11.sp) }
                    Text(moneyMinor(participant.amountMinor), color = Ink, fontWeight = FontWeight.Bold)
                }
            }
            Spacer(Modifier.height(10.dp))
            InfoCard("Ödeme altyapısı kurulumu bekliyor", "Paylar ve talepler API'de kayıtlı. Phantom imza doğrulaması ve escrow programı devreye alınmadan para transferi başlatılmaz.")
            Spacer(Modifier.height(10.dp)); TextButton(onClick = onPaymentTab) { Text("Ödeme taleplerine git →") }
        }
    }
    if (showAssignments && bill != null) ItemAssignmentsDialog(bill, group?.members.orEmpty().filter { it.id in picked }, onDismiss = { showAssignments = false }, onSubmit = { assignments -> showAssignments = false; onSplitItems(picked.toList(), assignments) })
}

@Composable
private fun BillCard(bill: Bill) {
    Card(colors = CardDefaults.cardColors(containerColor = Forest), shape = RoundedCornerShape(19.dp)) {
        Column(Modifier.fillMaxWidth().padding(18.dp)) {
            Text(bill.merchant, color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            Text(listOf(bill.location, bill.table).filter { it.isNotBlank() }.joinToString(" · "), color = Color.White.copy(alpha = .76f), fontSize = 12.sp)
            Spacer(Modifier.height(16.dp)); Text("HESAP TOPLAMI", color = Color.White.copy(alpha = .72f), fontSize = 10.sp, fontWeight = FontWeight.Bold)
            Text(moneyMinor(bill.totalMinor), color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(7.dp)); Text("${bill.code} · ${bill.items.size} ürün", color = Color.White.copy(alpha = .8f), fontSize = 11.sp)
        }
    }
    Spacer(Modifier.height(10.dp))
    Card(colors = CardDefaults.cardColors(containerColor = Color.White), shape = RoundedCornerShape(16.dp)) {
        Column(Modifier.fillMaxWidth().padding(14.dp)) {
            Text("Adisyon ürünleri", color = Ink, fontWeight = FontWeight.Bold)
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
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Ürünleri ata") }, text = {
        Column(Modifier.height(380.dp).verticalScroll(rememberScrollState())) {
            Text("Her ürün adedinin kime ait olduğunu seç.", color = Muted, fontSize = 12.sp)
            bill.items.forEach { item ->
                Spacer(Modifier.height(10.dp)); Text("${item.name} · ${moneyMinor(item.unitPriceMinor)} / adet", color = Ink, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                repeat(item.quantity) { unit -> AssignmentPicker("${item.id}:$unit", if (item.quantity > 1) "Adet ${unit + 1}" else "Kişi", assignmentMap, members) }
            }
        }
    }, confirmButton = { Button(onClick = {
        val list = JSONArray()
        bill.items.forEach { item -> repeat(item.quantity) { unit -> list.put(JSONObject().put("itemId", item.id).put("unitIndex", unit).put("userId", assignmentMap["${item.id}:$unit"])) } }
        onSubmit(list)
    }, enabled = members.isNotEmpty()) { Text("Talepleri oluştur") } }, dismissButton = { TextButton(onClick = onDismiss) { Text("Vazgeç") } })
}

@Composable
private fun AssignmentPicker(key: String, label: String, assignments: MutableMap<String, String>, members: List<Person>) {
    var expanded by remember(key) { mutableStateOf(false) }
    val person = members.firstOrNull { it.id == assignments[key] }
    Box {
        OutlinedButton(onClick = { expanded = true }, modifier = Modifier.fillMaxWidth()) { Text("$label: ${person?.name ?: "Kişi seç"}") }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) { members.forEach { p -> DropdownMenuItem(text = { Text(p.name) }, onClick = { assignments[key] = p.id; expanded = false }) } }
    }
}

@Composable
private fun GroupsScreen(modifier: Modifier, groups: List<FriendGroup>, token: String, busy: Boolean, launch: (suspend () -> Unit) -> Unit, refresh: suspend () -> Unit) {
    var createOpen by remember { mutableStateOf(false) }
    var inviteGroup by remember { mutableStateOf<FriendGroup?>(null) }
    Column(modifier.fillMaxSize().padding(16.dp)) {
        ScreenTitle("Gruplarım", "Kayıtlı kişilerle yeni hesap başlat.")
        if (groups.isEmpty()) InfoCard("Grup bulunamadı", "Arkadaş grubu oluşturup kayıtlı kişileri e-posta ile ekle.")
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(groups, key = { it.id }) { group ->
                Card(colors = CardDefaults.cardColors(containerColor = Color.White), shape = RoundedCornerShape(16.dp)) {
                    Column(Modifier.fillMaxWidth().padding(15.dp)) {
                        Text(group.name, color = Ink, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                        Text("${group.members.size} üye", color = Muted, fontSize = 12.sp)
                        group.members.forEach { Text("• ${it.name}  ${it.email}", color = Muted, fontSize = 11.sp, modifier = Modifier.padding(top = 4.dp)) }
                        TextButton(onClick = { inviteGroup = group }) { Text("＋ Üye ekle") }
                    }
                }
            }
        }
        Button(onClick = { createOpen = true }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("＋ Yeni grup") }
    }
    if (createOpen) TextInputDialog("Yeni grup", "Grup adı", "Oluştur", onDismiss = { createOpen = false }) { name ->
        createOpen = false
        launch { withContext(Dispatchers.IO) { Api.request("/api/groups", "POST", token, JSONObject().put("name", name)) }; refresh() }
    }
    inviteGroup?.let { group -> TextInputDialog("${group.name} grubuna üye ekle", "Kişinin kayıtlı e-posta adresi", "Ekle", onDismiss = { inviteGroup = null }) { email ->
        inviteGroup = null
        launch { withContext(Dispatchers.IO) { Api.request("/api/groups/${group.id}/members", "POST", token, JSONObject().put("email", email)) }; refresh() }
    } }
}

@Composable
private fun MerchantScreen(modifier: Modifier, bills: List<Bill>, activeBill: Bill?, token: String, busy: Boolean, launch: (suspend () -> Unit) -> Unit, onOpen: (Bill) -> Unit, refresh: suspend () -> Unit) {
    var createOpen by remember { mutableStateOf(false) }
    Column(modifier.fillMaxSize().padding(16.dp)) {
        ScreenTitle("İşletme", "Adisyon oluştur ve QR kodunu göster.")
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(bills, key = { it.id }) { bill ->
                Card(colors = CardDefaults.cardColors(containerColor = Color.White), shape = RoundedCornerShape(16.dp), modifier = Modifier.clickable { onOpen(bill) }) {
                    Row(Modifier.fillMaxWidth().padding(15.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) { Text(bill.merchant, color = Ink, fontWeight = FontWeight.Bold); Text("${bill.code} · ${bill.items.size} ürün", color = Muted, fontSize = 11.sp) }
                        Text(moneyMinor(bill.totalMinor), color = Forest, fontWeight = FontWeight.Bold)
                    }
                }
            }
            if (bills.isEmpty()) item { InfoCard("Adisyon yok", "İlk adisyonunu oluştur; ürün ve tutarlar sunucuda saklanır.") }
            if (activeBill != null) item { QrCard(activeBill) }
        }
        Button(onClick = { createOpen = true }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("＋ Yeni adisyon") }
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
            Text("Adisyon QR kodu", color = Ink, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp)); QrImage(payload, Modifier.size(210.dp))
            Text("${bill.merchant} · ${moneyMinor(bill.totalMinor)}", color = Muted, fontSize = 12.sp)
            Text("${bill.code} · Telefon kamerasıyla okut", color = Forest, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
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
    Image(bitmap.asImageBitmap(), contentDescription = "Adisyon QR kodu", modifier = modifier)
}

@Composable
private fun PaymentsScreen(modifier: Modifier, requests: List<PaymentRequest>, token: String) {
    Column(modifier.fillMaxSize().padding(16.dp)) {
        ScreenTitle("Ödeme talepleri", "Sana ayrılan tutarlar ve adisyonlar.")
        if (requests.isEmpty()) InfoCard("Bekleyen talep yok", "Bir arkadaşın adisyonu bölüştürdüğünde ödeme talebin burada görünür.")
        LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(requests, key = { it.id }) { request ->
                Card(colors = CardDefaults.cardColors(containerColor = Color.White), shape = RoundedCornerShape(16.dp)) {
                    Column(Modifier.fillMaxWidth().padding(15.dp)) {
                        Text(request.merchant, color = Ink, fontWeight = FontWeight.Bold)
                        Text(request.code, color = Muted, fontSize = 11.sp)
                        Spacer(Modifier.height(8.dp)); Text(moneyMinor(request.amountMinor), color = Forest, fontSize = 23.sp, fontWeight = FontWeight.Bold)
                        Text(if (request.status == "pending") "Ödeme bekliyor" else request.status, color = Muted, fontSize = 11.sp)
                    }
                }
            }
            if (requests.isNotEmpty()) item { InfoCard("Transfer kullanıma hazır değil", "Cüzdan ve Devnet escrow programı sunucuya bağlanana kadar bu talepler kayıtlı kalır; bu ekrandan para çekilmez.") }
        }
    }
}

@Composable
private fun GroupPicker(groups: List<FriendGroup>, selectedId: String, onSelect: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val current = groups.firstOrNull { it.id == selectedId }
    Box {
        OutlinedButton(onClick = { expanded = true }, modifier = Modifier.fillMaxWidth()) { Text(current?.name ?: "Grup seç") }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) { groups.forEach { group -> DropdownMenuItem(text = { Text(group.name) }, onClick = { onSelect(group.id); expanded = false }) } }
    }
}

@Composable
private fun NewBillDialog(onDismiss: () -> Unit, onCreate: (String, String, String, String) -> Unit) {
    var merchant by remember { mutableStateOf("") }; var location by remember { mutableStateOf("") }; var table by remember { mutableStateOf("") }
    var lines by remember { mutableStateOf("") }; var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Adisyon oluştur") }, text = {
        Column(Modifier.height(440.dp).verticalScroll(rememberScrollState())) {
            OutlinedTextField(merchant, { merchant = it }, label = { Text("İşletme adı") }, singleLine = true)
            OutlinedTextField(location, { location = it }, label = { Text("Konum (isteğe bağlı)") }, singleLine = true)
            OutlinedTextField(table, { table = it }, label = { Text("Masa (isteğe bağlı)") }, singleLine = true)
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(lines, { lines = it }, label = { Text("Ürünler") }, placeholder = { Text("Kahve | 2 | 75,00\nPasta | 1 | 120,00") }, minLines = 4)
            Text("Her satıra ürün adı | adet | birim fiyatı (TL) yaz.", color = Muted, fontSize = 10.sp)
            if (error != null) Text(error!!, color = Color(0xFFAD493F), fontSize = 11.sp)
        }
    }, confirmButton = { Button(onClick = { try { parseBillLines(lines); if (merchant.isBlank()) error = "İşletme adını yaz." else { error = null; onCreate(merchant.trim(),location.trim(),table.trim(),lines) } } catch (e: Exception) { error = e.message } }) { Text("Adisyonu kaydet") } }, dismissButton = { TextButton(onClick = onDismiss) { Text("Vazgeç") } })
}

@Composable
private fun TextInputDialog(title: String, label: String, action: String, onDismiss: () -> Unit, onSubmit: (String) -> Unit) {
    var value by remember { mutableStateOf("") }
    AlertDialog(onDismissRequest = onDismiss, title = { Text(title) }, text = { OutlinedTextField(value, { value = it }, label = { Text(label) }, singleLine = true) }, confirmButton = { Button(onClick = { if (value.isNotBlank()) onSubmit(value.trim()) }, enabled = value.isNotBlank()) { Text(action) } }, dismissButton = { TextButton(onClick = onDismiss) { Text("Vazgeç") } })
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

private fun JSONObject.toPerson() = Person(getString("id"), optString("name"), optString("email"))
private fun JSONObject.toGroup(): FriendGroup {
    val list = optJSONArray("members") ?: JSONArray()
    return FriendGroup(getString("id"), optString("name"), (0 until list.length()).map { list.getJSONObject(it).toPerson() })
}
private fun JSONObject.toBill(): Bill {
    val rawItems = optJSONArray("items") ?: JSONArray()
    val rawPeople = optJSONArray("participants") ?: JSONArray()
    return Bill(
        getString("id"), optString("code"), optString("merchantName"), optString("merchantLocation"), optString("tableLabel"),
        optString("status"), optLong("totalMinor"), optLong("paidMinor"), optBoolean("requestsCreated"),
        (0 until rawItems.length()).map { rawItems.getJSONObject(it).let { item -> BillItem(item.getString("id"), item.getString("name"), item.getInt("quantity"), item.getLong("unitPriceMinor")) } },
        (0 until rawPeople.length()).map { rawPeople.getJSONObject(it).let { p -> BillParticipant(p.getString("userId"), p.getString("name"), p.getLong("amountMinor"), p.optString("status")) } },
        optLong("expiresAt"),
    )
}
private fun JSONObject.toPaymentRequest() = PaymentRequest(getString("id"), optString("merchantName"), optString("billCode"), optLong("amountMinor"), optString("status"))

private fun parseBillLines(raw: String): JSONArray {
    val result = JSONArray()
    raw.lines().filter { it.isNotBlank() }.forEach { line ->
        val parts = line.split("|").map { it.trim() }
        if (parts.size != 3) throw IllegalArgumentException("Her ürün satırını Ürün | adet | birim fiyat biçiminde yaz.")
        val quantity = parts[1].toIntOrNull() ?: throw IllegalArgumentException("Ürün adedi sayı olmalı.")
        val price = try { BigDecimal(parts[2].replace(',', '.')).movePointRight(2).longValueExact() } catch (_: Exception) { throw IllegalArgumentException("Fiyatı 12,50 gibi TL olarak yaz.") }
        if (parts[0].isBlank() || quantity !in 1..500 || price < 0) throw IllegalArgumentException("Ürün adı, adet veya fiyat geçersiz.")
        result.put(JSONObject().put("name", parts[0]).put("quantity", quantity).put("unitPriceMinor", price))
    }
    if (result.length() == 0) throw IllegalArgumentException("En az bir ürün ekle.")
    return result
}

private fun moneyMinor(minor: Long): String = "₺" + "%.2f".format(java.util.Locale("tr", "TR"), minor / 100.0)
