package com.marquino.pos

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.mapSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val Ink = Color(0xFF132A25)
private val Pine = Color(0xFF17674D)
private val Paper = Color(0xFFF4F6F2)
private val Mint = Color(0xFFD9F2E4)
private val Rust = Color(0xFFA23924)

internal typealias RunAction = (suspend () -> Unit) -> Unit

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val app = application as PosApplication
            val store by app.store.collectAsStateWithLifecycle()
            MaterialTheme(colorScheme = lightColorScheme(
                primary = Pine, onPrimary = Color.White, primaryContainer = Mint, onPrimaryContainer = Ink,
                background = Paper, onBackground = Ink, surface = Color.White, onSurface = Ink,
                surfaceVariant = Color(0xFFE7EEE8), onSurfaceVariant = Color(0xFF455A51),
                outline = Color(0xFF829188), outlineVariant = Color(0xFFD5DFD6), error = Rust,
            )) {
                val current = store
                if (current == null) SignIn(app) else key(current) { Register(app, current) }
            }
        }
    }
}

@Composable
private fun SignIn(app: PosApplication) {
    var email by rememberSaveable { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    Scaffold { padding ->
        Box(Modifier.fillMaxSize().padding(padding).background(Paper).padding(24.dp), contentAlignment = Alignment.Center) {
            Surface(shape = RoundedCornerShape(24.dp), border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
                Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    Text("Marquino Electronics", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                    Text(if (app.configured) "Sign in to your register" else "This build needs the Marquino Supabase settings.",
                        style = MaterialTheme.typography.bodyLarge)
                    OutlinedTextField(email, { email = it }, label = { Text("Staff email") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email))
                    OutlinedTextField(password, { password = it }, label = { Text("Password") }, singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                    failure?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    Button(enabled = app.configured && !busy && email.isNotBlank() && password.isNotBlank(), onClick = {
                        busy = true
                        failure = null
                        scope.launch {
                            try { app.signIn(email, password) }
                            catch (cancelled: CancellationException) { throw cancelled }
                            catch (error: Exception) { failure = error.posMessage() }
                            finally { busy = false }
                        }
                    }) { Text(if (busy) "Signing in…" else "Sign in") }
                }
            }
        }
    }
}

private enum class RegisterPage(val title: String) {
    SELL("Checkout"), INVENTORY("Stock"), EXPENSES("Expenses"), HISTORY("Records"), SETTINGS("Settings"),
}

@Composable
private fun Register(app: PosApplication, store: PosStore) {
    val ledger by store.ledger.collectAsStateWithLifecycle(initialValue = Ledger())
    val pending by store.pending.collectAsStateWithLifecycle(initialValue = 0)
    val lastSync by store.lastSync.collectAsStateWithLifecycle(initialValue = null)
    val progress by store.progress.collectAsStateWithLifecycle()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val snackbars = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var cart by rememberSaveable(stateSaver = mapSaver(
        save = { it }, restore = { values -> values.mapValues { it.value as Int } },
    )) { mutableStateOf<Map<String, Int>>(emptyMap()) }
    var page by rememberSaveable { mutableStateOf(RegisterPage.SELL) }
    var busy by remember { mutableStateOf(false) }
    var checkout by remember { mutableStateOf(false) }
    var receipt by remember { mutableStateOf<Pair<Sale, Boolean>?>(null) }
    val removeFromCart: (Product) -> Unit = { item ->
        val quantity = cart[item.id] ?: 0
        cart = if (quantity <= 1) cart - item.id else cart + (item.id to quantity - 1)
    }
    val run: RunAction = { action ->
        if (!busy) {
            busy = true
            scope.launch {
                try { action() }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) { launch { snackbars.showSnackbar(error.posMessage()) } }
                finally { busy = false }
            }
        }
    }

    LaunchedEffect(store, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            app.scheduleSync()
            while (!store.isDemo) {
                delay(35_000)
                app.enqueueSync()
            }
        }
    }

    val selected = ledger.products.mapNotNull { p -> cart[p.id]?.let { p to it } }
    val total = selected.sumOf { (product, quantity) -> product.price * quantity }
    val units = selected.sumOf { it.second }
    val pages = if (store.isOwner) RegisterPage.entries
        else listOf(RegisterPage.SELL, RegisterPage.HISTORY, RegisterPage.SETTINGS)

    Scaffold(
        containerColor = Paper,
        snackbarHost = { SnackbarHost(snackbars) },
        bottomBar = {
            Surface(tonalElevation = 3.dp, shadowElevation = 3.dp) {
                Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 5.dp, vertical = 3.dp)) {
                    pages.forEach { destination ->
                        val active = page == destination
                        TextButton(onClick = { page = destination }, modifier = Modifier.weight(1f)) {
                            Text(destination.title, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.labelMedium,
                                color = if (active) Pine else MaterialTheme.colorScheme.onSurfaceVariant,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium)
                        }
                    }
                }
            }
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            Surface(color = Ink, contentColor = Color.White) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("Marquino Electronics", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleLarge)
                        Text(when {
                            store.isDemo -> "Local demo"
                            progress.syncing -> "Syncing register…"
                            pending > 0 -> "$pending changes waiting to sync"
                            lastSync != null -> "Synced ${timeLabel(requireNotNull(lastSync))}"
                            else -> "Waiting for first sync"
                        }, color = Mint, style = MaterialTheme.typography.labelMedium)
                    }
                    if (!store.isDemo) TextButton(enabled = !progress.syncing && !busy,
                        onClick = { run { store.sync() } }) { Text("Sync now", color = Mint) }
                }
            }
            progress.error?.let { error ->
                Surface(color = MaterialTheme.colorScheme.errorContainer) {
                    Text(error, Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
                        color = MaterialTheme.colorScheme.onErrorContainer, style = MaterialTheme.typography.bodySmall)
                }
            }

            Box(Modifier.weight(1f).fillMaxWidth()) {
                when (page) {
                    RegisterPage.SELL -> Checkout(
                        ledger.products, selected, units, total,
                        add = { item -> cart = cart + (item.id to ((cart[item.id] ?: 0) + 1)) },
                        remove = removeFromCart,
                        review = { checkout = true },
                        openInventory = { if (store.isOwner) page = RegisterPage.INVENTORY },
                        owner = store.isOwner,
                    )
                    RegisterPage.INVENTORY -> InventoryPanel(ledger, store, busy, run)
                    RegisterPage.EXPENSES -> ExpensesPanel(ledger, store, busy, run)
                    RegisterPage.HISTORY -> RecordsPanel(ledger, store, busy, run) { receipt = it to true }
                    RegisterPage.SETTINGS -> SettingsPanel(app, store, pending, busy, run)
                }
            }
        }
    }

    if (checkout) CashDialog(selected, total, busy, remove = removeFromCart, close = { checkout = false }, pay = { cash ->
        val packed = selected.associate { (product, quantity) -> product.id to (quantity to product.version) }
        run {
            val sale = store.checkout(packed, cash)
            checkout = false
            cart = emptyMap()
            receipt = sale to false
        }
    })

    receipt?.let { (sale, copy) ->
        ReceiptDialog(sale, copy, busy, close = { receipt = null }, print = {
            run {
                app.printer.print(sale, copy)
                receipt = sale to true
                scope.launch { snackbars.showSnackbar("Sent to the receipt printer.") }
            }
        })
    }
}

@Composable
private fun Checkout(products: List<Product>, selected: List<Pair<Product, Int>>, units: Int, total: Long,
    add: (Product) -> Unit, remove: (Product) -> Unit, review: () -> Unit, openInventory: () -> Unit, owner: Boolean) {
    var search by rememberSaveable { mutableStateOf("") }
    var category by rememberSaveable { mutableStateOf("") }
    val categories = products.map { it.category }.filter(String::isNotBlank).distinct().sorted()
    val filtered = products.filter { (category.isEmpty() || it.category == category || category !in categories) &&
        (search.isBlank() || it.name.contains(search.trim(), ignoreCase = true)) }
    val amounts = selected.associate { it.first.id to it.second }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 760.dp
        Row(Modifier.fillMaxSize().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Checkout", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                OutlinedTextField(search, { search = it }, modifier = Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text("Search products by name") }, shape = RoundedCornerShape(14.dp))
                if (categories.isNotEmpty()) LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    item { FilterChip(category.isEmpty(), { category = "" }, { Text("All products") }) }
                    items(categories) { group -> FilterChip(group == category, { category = group }, { Text(group) }) }
                }
                if (filtered.isEmpty()) {
                    Column(Modifier.weight(1f).fillMaxWidth().padding(top = 26.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(if (products.isEmpty()) "No products yet" else "No matching products", fontWeight = FontWeight.SemiBold)
                        if (products.isEmpty() && owner) TextButton(onClick = openInventory) { Text("Open stock") }
                    }
                } else LazyVerticalGrid(GridCells.Adaptive(137.dp), Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(9.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                    items(filtered, key = { it.id }) { product ->
                        val inCart = amounts[product.id] ?: 0
                        ElevatedCard(onClick = { add(product) }, enabled = product.quantity > inCart) {
                            Column(Modifier.fillMaxWidth().height(120.dp).padding(12.dp)) {
                                Text(product.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
                                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Spacer(Modifier.weight(1f))
                                Text(money(product.price), fontWeight = FontWeight.Bold, color = Pine)
                                Text(if (inCart > 0) "$inCart in cart · ${product.quantity} stock" else "${product.quantity} in stock",
                                    style = MaterialTheme.typography.labelSmall, color = if (product.quantity <= 0) Rust else Ink)
                            }
                        }
                    }
                }
                if (!wide) Button(onClick = review, enabled = units > 0, modifier = Modifier.fillMaxWidth()) {
                    Text(if (units == 0) "Cart is empty" else "Review cart · $units items · ${money(total)}")
                }
            }
            if (wide) Surface(Modifier.weight(0.59f).fillMaxHeight(), shape = RoundedCornerShape(18.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
                Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Current sale", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (selected.isEmpty()) Text("Tap a product to add it to the sale.")
                        selected.forEach { (product, quantity) ->
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text("${product.name} × $quantity", Modifier.weight(1f), fontWeight = FontWeight.Medium)
                                TextButton(onClick = { remove(product) }) { Text("− 1") }
                            }
                            HorizontalDivider()
                        }
                    }
                    Text(money(total), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                    Button(onClick = review, enabled = units > 0, modifier = Modifier.fillMaxWidth()) { Text("Take cash") }
                }
            }
        }
    }
}

@Composable
private fun CashDialog(products: List<Pair<Product, Int>>, total: Long, busy: Boolean, remove: (Product) -> Unit,
    close: () -> Unit, pay: (Long) -> Unit) {
    var input by rememberSaveable { mutableStateOf("") }
    val cash = parseMoney(input)
    AlertDialog(onDismissRequest = { if (!busy) close() }, title = { Text("Cash checkout") }, text = {
        Column(Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            products.forEach { (item, quantity) ->
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(Modifier.weight(1f)) { AmountRow("${item.name} × $quantity", money(item.price * quantity)) }
                    TextButton(enabled = !busy, onClick = { remove(item) }) { Text("− 1") }
                }
            }
            HorizontalDivider()
            AmountRow("Amount due", money(total))
            MoneyField(input, { input = it }, "Cash received")
            TextButton(onClick = { input = java.math.BigDecimal.valueOf(total, 2).toPlainString() }) { Text("Exact cash") }
            val validCash = cash?.takeIf { it >= total }
            if (validCash != null) AmountRow("Change", money(validCash - total))
        }
    }, confirmButton = {
        Button(onClick = { cash?.let(pay) }, enabled = !busy && products.isNotEmpty() && cash != null && cash >= total) {
            Text(if (busy) "Saving…" else "Save cash sale")
        }
    }, dismissButton = { TextButton(onClick = close, enabled = !busy) { Text("Back to cart") } })
}

@Composable
private fun ReceiptDialog(sale: Sale, copy: Boolean, busy: Boolean, close: () -> Unit, print: () -> Unit) {
    AlertDialog(onDismissRequest = { if (!busy) close() }, title = { Text(if (copy) "Purchase slip" else "Sale saved") },
        text = {
            Column(Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("${sale.number} · ${timeLabel(sale.time)}", style = MaterialTheme.typography.labelMedium)
                if (sale.refundedAt != null) Text("Refunded", color = Rust)
                sale.lines.forEach { AmountRow("${it.name} × ${it.quantity}", money(it.total)) }
                HorizontalDivider()
                AmountRow("Sale total", money(sale.total))
                AmountRow("Cash received", money(sale.cash))
                AmountRow("Change", money(sale.change))
            }
        }, confirmButton = { Button(onClick = print, enabled = !busy) { Text(if (busy) "Printing…" else "Print slip") } },
        dismissButton = { TextButton(onClick = close, enabled = !busy) { Text("Done") } })
}

@Composable
internal fun AmountRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Text(value, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
internal fun MoneyField(value: String, change: (String) -> Unit, label: String) {
    OutlinedTextField(value, change, modifier = Modifier.fillMaxWidth(), singleLine = true,
        label = { Text(label) }, prefix = { Text("₱ ") },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
}
