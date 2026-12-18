package com.marquino.pos

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID

internal data class PrinterChoice(val name: String, val address: String)

internal class ReceiptPrinter(private val context: Context) {
    private val prefs = context.getSharedPreferences("receipt-printer", Context.MODE_PRIVATE)
    private val manager get() = context.getSystemService(BluetoothManager::class.java)

    fun hasPermission(): Boolean = Build.VERSION.SDK_INT < 31 ||
        context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    fun paired(): List<PrinterChoice> {
        check(hasPermission()) { "Allow Nearby devices to select a receipt printer." }
        val adapter = manager?.adapter ?: error("Bluetooth is unavailable on this device.")
        check(adapter.isEnabled) { "Turn on Bluetooth and pair the printer in Android Settings." }
        return adapter.bondedDevices.map { PrinterChoice(it.name.orEmpty().ifBlank { "Bluetooth device" }, it.address) }
            .sortedBy { it.name }
    }

    fun selected(): PrinterChoice? {
        val address = prefs.getString("address", null) ?: return null
        return PrinterChoice(prefs.getString("name", null) ?: "Receipt printer", address)
    }

    fun select(printer: PrinterChoice) {
        prefs.edit().putString("address", printer.address).putString("name", printer.name).apply()
    }

    @SuppressLint("MissingPermission")
    suspend fun print(sale: Sale, copy: Boolean) = withContext(Dispatchers.IO) {
        val choice = selected() ?: error("Pair and select a receipt printer in Settings first.")
        check(paired().any { it.address == choice.address }) { "The selected printer is no longer paired." }
        val adapter = requireNotNull(manager?.adapter)
        val service = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        adapter.getRemoteDevice(choice.address).createRfcommSocketToServiceRecord(service).use { socket ->
            socket.connect()
            socket.outputStream.apply {
                write(byteArrayOf(0x1B, 0x40))
                write(plainReceipt(sale, copy).toByteArray(Charsets.US_ASCII))
                flush()
            }
        }
    }
}

internal fun plainReceipt(sale: Sale, copy: Boolean): String = buildString {
    fun line(label: String, amount: Long) {
        val formatted = "PHP ${pesos(amount)}"
        appendLine(label.take(31 - formatted.length).padEnd(32 - formatted.length) + formatted)
    }

    appendLine("     MARQUINO ELECTRONICS")
    appendLine(if (copy) "     PURCHASE SLIP (COPY)" else "         PURCHASE SLIP")
    appendLine("For reference")
    appendLine(sale.number)
    appendLine(timeLabel(sale.time).replace('·', '-'))
    appendLine("--------------------------------")
    for (item in sale.lines) {
        val name = item.name.map { if (it.isISOControl()) ' ' else it }.joinToString("")
        name.chunked(32).forEach { appendLine(it) }
        line("${item.quantity} x ${pesos(item.price)}", item.total)
    }
    appendLine("--------------------------------")
    line("TOTAL", sale.total)
    line("CASH", sale.cash)
    line("CHANGE", sale.change)
    if (sale.refundedAt != null) appendLine("REFUNDED")
    appendLine()
    appendLine()
    appendLine()
}
