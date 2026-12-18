package com.marquino.pos

import android.Manifest
import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import java.math.BigDecimal
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

@Composable
internal fun InventoryPanel(ledger: Ledger, store: PosStore, busy: Boolean, run: RunAction) {
    var search by rememberSaveable { mutableStateOf("") }
    var edit by remember { mutableStateOf<Pair<Boolean, Product?>>(false to null) }
    var adjustment by remember { mutableStateOf<Product?>(null) }
    var movementProduct by remember { mutableStateOf<Product?>(null) }
    val filtered = ledger.products.filter { it.name.contains(search.trim(), ignoreCase = true) }
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            PanelHeading("Inventory", "Add product") { edit = true to null }
            OutlinedTextField(search, { search = it }, Modifier.fillMaxWidth(), label = { Text("Find a product") }, singleLine = true)
        }
        if (filtered.isEmpty()) item { Text(if (ledger.products.isEmpty()) "Add your first product." else "No matching products.") }
        items(filtered, key = { it.id }) { product ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(product.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text("${product.quantity} in stock", color = if (product.quantity <= 0) MaterialTheme.colorScheme.error
                            else MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Medium)
                    }
                    if (product.category.isNotBlank()) Text(product.category, style = MaterialTheme.typography.labelMedium)
                    Text("Selling ${money(product.price)}  ·  Cost ${product.cost?.let(::money) ?: "—"}")
                    if (product.quantity < 0) Text("Count physical stock and record a correction.", color = MaterialTheme.colorScheme.error)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        TextButton(onClick = { edit = true to product }) { Text("Edit") }
                        TextButton(onClick = { adjustment = product }) { Text("Adjust stock") }
                        TextButton(onClick = { movementProduct = product }) { Text("Movements") }
                    }
                }
            }
        }
        item { Text("", Modifier.padding(bottom = 5.dp)) }
    }

    if (edit.first) ProductDialog(edit.second, busy, close = { edit = false to null }) { name, category, cost, price, opening ->
        run {
            store.product(edit.second?.id, name, category, cost, price, opening)
            edit = false to null
        }
    }
    adjustment?.let { product ->
        AdjustmentDialog(product, busy, close = { adjustment = null }) { delta, reason ->
            run { store.adjust(product.id, delta, reason); adjustment = null }
        }
    }
    movementProduct?.let { product ->
        AlertDialog(onDismissRequest = { movementProduct = null }, title = { Text(product.name) }, text = {
            val movements = ledger.movements.filter { it.productId == product.id }
            Column(Modifier.heightIn(max = 430.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (movements.isEmpty()) Text("No stock movements yet.")
                movements.forEach { movement ->
                    Column {
                        AmountRow(movement.reason, "%+d".format(movement.quantity))
                        Text(timeLabel(movement.time), style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }, confirmButton = { TextButton(onClick = { movementProduct = null }) { Text("Done") } })
    }
}

@Composable
private fun ProductDialog(product: Product?, busy: Boolean, close: () -> Unit, save: (String, String, Long, Long, Int) -> Unit) {
    var name by rememberSaveable { mutableStateOf(product?.name.orEmpty()) }
    var category by rememberSaveable { mutableStateOf(product?.category.orEmpty()) }
    var costInput by rememberSaveable { mutableStateOf(product?.cost?.let(::decimal).orEmpty()) }
    var priceInput by rememberSaveable { mutableStateOf(product?.price?.let(::decimal).orEmpty()) }
    var opening by rememberSaveable { mutableStateOf("0") }
    val cost = parseMoney(costInput)
    val price = parseMoney(priceInput)
    val stock = opening.toIntOrNull()
    AlertDialog(onDismissRequest = { if (!busy) close() }, title = { Text(if (product == null) "Add product" else "Edit product") }, text = {
        Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedTextField(name, { name = it }, label = { Text("Product name") }, singleLine = true)
            OutlinedTextField(category, { category = it }, label = { Text("Category") }, singleLine = true)
            MoneyField(costInput, { costInput = it }, "Purchase cost")
            MoneyField(priceInput, { priceInput = it }, "Selling price")
            if (product == null) OutlinedTextField(opening, { opening = it }, label = { Text("Opening quantity") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
        }
    }, confirmButton = {
        Button(enabled = !busy && name.isNotBlank() && cost != null && price != null && price > 0 && stock != null && stock >= 0,
            onClick = { save(name.trim(), category.trim(), requireNotNull(cost), requireNotNull(price), requireNotNull(stock)) }) { Text("Save product") }
    }, dismissButton = { TextButton(enabled = !busy, onClick = close) { Text("Cancel") } })
}

@Composable
private fun AdjustmentDialog(product: Product, busy: Boolean, close: () -> Unit, save: (Int, String) -> Unit) {
    var amount by rememberSaveable { mutableStateOf("") }
    var reason by rememberSaveable { mutableStateOf("") }
    var adding by rememberSaveable { mutableStateOf(true) }
    val quantity = amount.toIntOrNull()?.takeIf { it in 1..100_000 }
    AlertDialog(onDismissRequest = { if (!busy) close() }, title = { Text("Adjust ${product.name}") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Recorded stock ${product.quantity}")
            Row {
                TextButton(onClick = { adding = true }) { Text(if (adding) "✓ Add stock" else "Add stock") }
                TextButton(onClick = { adding = false }) { Text(if (!adding) "✓ Remove stock" else "Remove stock") }
            }
            OutlinedTextField(amount, { amount = it }, label = { Text("Quantity") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
            OutlinedTextField(reason, { reason = it }, label = { Text("Reason") }, singleLine = true)
        }
    }, confirmButton = {
        Button(enabled = !busy && quantity != null && reason.isNotBlank(), onClick = {
            val count = requireNotNull(quantity)
            save(if (adding) count else -count, reason)
        }) { Text("Record change") }
    }, dismissButton = { TextButton(onClick = close, enabled = !busy) { Text("Cancel") } })
}

@Composable
internal fun ExpensesPanel(ledger: Ledger, store: PosStore, busy: Boolean, run: RunAction) {
    var form by remember { mutableStateOf(false) }
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item { PanelHeading("Expenses", "Add expense") { form = true } }
        if (ledger.expenses.isEmpty()) item { Text("No expenses recorded.") }
        items(ledger.expenses, key = { it.id }) { expense ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    AmountRow(expense.category, money(expense.amount))
                    if (expense.note.isNotBlank()) Text(expense.note)
                    Text(timeLabel(expense.time) + if (expense.fromDrawer) " · Cash drawer" else "",
                        style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
    if (form) ExpenseDialog(busy, close = { form = false }) { category, note, amount, fromDrawer ->
        run { store.expense(category, note, amount, fromDrawer); form = false }
    }
}

@Composable
private fun ExpenseDialog(busy: Boolean, close: () -> Unit, save: (String, String, Long, Boolean) -> Unit) {
    var category by rememberSaveable { mutableStateOf("") }
    var note by rememberSaveable { mutableStateOf("") }
    var input by rememberSaveable { mutableStateOf("") }
    var fromDrawer by rememberSaveable { mutableStateOf(false) }
    val amount = parseMoney(input)?.takeIf { it > 0 }
    AlertDialog(onDismissRequest = { if (!busy) close() }, title = { Text("Record expense") }, text = {
        Column(Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedTextField(category, { category = it }, label = { Text("Category") }, singleLine = true,
                placeholder = { Text("Rent, supplies, delivery…") })
            OutlinedTextField(note, { note = it }, label = { Text("Note") })
            MoneyField(input, { input = it }, "Amount")
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(fromDrawer, { fromDrawer = it })
                Text("Paid out of this register’s cash drawer")
            }
        }
    }, confirmButton = { Button(onClick = { save(category, note, requireNotNull(amount), fromDrawer) },
        enabled = !busy && category.isNotBlank() && amount != null) { Text("Save expense") } },
        dismissButton = { TextButton(onClick = close, enabled = !busy) { Text("Cancel") } })
}

@Composable
internal fun RecordsPanel(ledger: Ledger, store: PosStore, busy: Boolean, run: RunAction, showReceipt: (Sale) -> Unit) {
    val today = shopDay(System.currentTimeMillis())
    var day by rememberSaveable { mutableStateOf(today.toString()) }
    var refund by remember { mutableStateOf<Sale?>(null) }
    var count by remember { mutableStateOf(false) }
    val date = LocalDate.parse(day)
    val totals = ledger.totals(date)
    val sales = ledger.sales.filter { shopDay(it.time) == date || it.refundedAt?.let(::shopDay) == date }
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            PanelHeading("Sales records", if (store.isOwner) "Count drawer" else null) { count = true }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { day = date.minusDays(1).toString() }) { Text("Previous") }
                Text(date.format(DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US)), fontWeight = FontWeight.SemiBold)
                TextButton(enabled = date < today, onClick = { day = date.plusDays(1).toString() }) { Text("Next") }
            }
        }
        if (store.isOwner) item {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    AmountRow("Cash sales", money(totals.sales))
                    AmountRow("Cash refunds", money(totals.refunds))
                    AmountRow("Gross profit", totals.profit?.let(::money) ?: "Cost pending")
                    AmountRow("Operating expenses", money(totals.expenses))
                }
            }
        }
        if (sales.isEmpty()) item { Text("No sales for this date.") }
        items(sales, key = { it.id }) { sale ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    AmountRow("Sale ${sale.number}", money(sale.total))
                    Text("${timeLabel(sale.time)} · ${sale.register}", style = MaterialTheme.typography.labelMedium)
                    if (sale.refundedAt != null) Text("Refunded ${timeLabel(sale.refundedAt)}", color = MaterialTheme.colorScheme.error)
                    Row {
                        TextButton(onClick = { showReceipt(sale) }) { Text("Purchase slip") }
                        if (store.isOwner && sale.refundedAt == null) TextButton(onClick = { refund = sale }) { Text("Refund sale") }
                    }
                }
            }
        }
    }
    if (count) DrawerDialog(ledger.drawer(date, store.register), close = { count = false })
    refund?.let { sale ->
        RefundDialog(sale, store.isDemo, busy, close = { refund = null }) { restock ->
            run { store.refund(sale.id, restock); refund = null }
        }
    }
}

@Composable
private fun RefundDialog(sale: Sale, demo: Boolean, busy: Boolean, close: () -> Unit, confirm: (Boolean) -> Unit) {
    var restock by rememberSaveable { mutableStateOf(true) }
    AlertDialog(onDismissRequest = { if (!busy) close() }, title = { Text("Refund ${money(sale.total)}") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(if (demo) "Record a full cash refund for ${sale.number}."
                else "Confirm the refund online before handing cash to the customer.")
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(restock, { restock = it })
                Text("Return the items to sellable stock")
            }
        }
    }, confirmButton = { Button(onClick = { confirm(restock) }, enabled = !busy) { Text("Record refund") } },
        dismissButton = { TextButton(onClick = close, enabled = !busy) { Text("Cancel") } })
}

@Composable
private fun DrawerDialog(movement: Long, close: () -> Unit) {
    var opening by rememberSaveable { mutableStateOf("0.00") }
    var counted by rememberSaveable { mutableStateOf("") }
    val expected = parseMoney(opening)?.plus(movement)
    val actual = parseMoney(counted)
    AlertDialog(onDismissRequest = close, title = { Text("Count this register’s cash") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            AmountRow("Recorded cash movement", money(movement))
            MoneyField(opening, { opening = it }, "Opening cash")
            MoneyField(counted, { counted = it }, "Counted cash")
            if (expected != null) AmountRow("Expected cash", money(expected))
            if (expected != null && actual != null) AmountRow("Difference", money(actual - expected))
        }
    }, confirmButton = { TextButton(onClick = close) { Text("Done") } })
}

@Composable
internal fun SettingsPanel(app: PosApplication, store: PosStore, pending: Int, busy: Boolean, run: RunAction) {
    val context = LocalContext.current
    var printer by remember { mutableStateOf(app.printer.selected()) }
    var choices by remember { mutableStateOf<List<PrinterChoice>?>(null) }
    var confirmSignOut by remember { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) run { choices = app.printer.paired() }
    }
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { PanelHeading("Settings") }
        item {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                    Text("Receipt printer", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text(printer?.name ?: "Select a paired Bluetooth receipt printer.")
                    TextButton(onClick = { context.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }) { Text("Android Bluetooth settings") }
                    Button(onClick = {
                        if (app.printer.hasPermission()) run { choices = app.printer.paired() }
                        else permission.launch(Manifest.permission.BLUETOOTH_CONNECT)
                    }) { Text("Choose paired printer") }
                }
            }
        }
        item {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                    Text("Register", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text(store.register)
                    if (store.isDemo) Text("Demo data is stored on this device. A Supabase-configured build is required for shared sales and stock.")
                    else {
                        Text(store.email)
                        Text(if (store.isOwner) "Owner access" else "Cashier access")
                        TextButton(enabled = !busy, onClick = { confirmSignOut = true }) { Text("Sign out") }
                    }
                }
            }
        }
    }
    choices?.let { devices ->
        AlertDialog(onDismissRequest = { choices = null }, title = { Text("Paired printers") }, text = {
            Column(Modifier.heightIn(max = 340.dp).verticalScroll(rememberScrollState())) {
                if (devices.isEmpty()) Text("Pair the printer in Android Bluetooth settings first.")
                devices.forEach { option ->
                    TextButton(onClick = { app.printer.select(option); printer = option; choices = null }) { Text(option.name) }
                }
            }
        }, confirmButton = { TextButton(onClick = { choices = null }) { Text("Done") } })
    }
    if (confirmSignOut) AlertDialog(onDismissRequest = { confirmSignOut = false }, title = { Text("Sign out?") },
        text = { Text(if (pending > 0) "Sign in here with the same account to sync the $pending pending changes."
            else "Internet access is required the next time you sign in.") },
        confirmButton = { Button(enabled = !busy, onClick = { run { app.signOut() } }) { Text("Sign out") } },
        dismissButton = { TextButton(enabled = !busy, onClick = { confirmSignOut = false }) { Text("Cancel") } })
}

@Composable
private fun PanelHeading(title: String, action: String? = null, click: () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 6.dp), horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        action?.let { Button(onClick = click) { Text(it) } }
    }
}

private fun decimal(cents: Long): String = BigDecimal.valueOf(cents, 2).toPlainString()
