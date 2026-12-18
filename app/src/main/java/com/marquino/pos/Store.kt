package com.marquino.pos

import android.app.Application
import android.content.Context
import android.os.Build
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit

@Entity(tableName = "pos_entries", indices = [Index(value = ["id"], unique = true), Index(value = ["revision"])])
internal data class EntryRow(
    @PrimaryKey(autoGenerate = true) val localOrder: Long = 0,
    val id: String,
    val kind: String,
    val payload: String,
    val time: Long,
    val revision: Long? = null,
) {
    fun event() = LedgerEntry(id, kind, JSONObject(payload), time)
}

@Entity(tableName = "pos_sync")
internal data class SyncStamp(@PrimaryKey val id: Int = 1, val time: Long)

@Dao
internal interface BookDao {
    @Query("SELECT * FROM pos_entries ORDER BY revision IS NULL, revision, localOrder")
    fun observe(): Flow<List<EntryRow>>

    @Query("SELECT * FROM pos_entries ORDER BY revision IS NULL, revision, localOrder")
    suspend fun all(): List<EntryRow>

    @Query("SELECT * FROM pos_entries WHERE revision IS NULL ORDER BY localOrder")
    suspend fun pending(): List<EntryRow>

    @Query("SELECT COUNT(*) FROM pos_entries WHERE revision IS NULL")
    fun observePending(): Flow<Int>

    @Query("SELECT COALESCE(MAX(revision), 0) FROM pos_entries")
    suspend fun revision(): Long

    @Query("SELECT localOrder FROM pos_entries WHERE id = :id")
    suspend fun orderOf(id: String): Long?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun write(row: EntryRow)

    @Query("SELECT time FROM pos_sync WHERE id = 1")
    fun observeStamp(): Flow<Long?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun stamp(value: SyncStamp)
}

@Database(entities = [EntryRow::class, SyncStamp::class], version = 1, exportSchema = false)
internal abstract class PosDatabase : RoomDatabase() {
    abstract fun book(): BookDao
}

internal data class Progress(val syncing: Boolean = false, val error: String? = null)

internal class PosStore(
    private val app: PosApplication,
    initialLogin: Login?,
    val register: String,
) {
    val isDemo = initialLogin == null
    val isOwner = initialLogin?.role != CASHIER
    val email = initialLogin?.email.orEmpty()
    private val cloud = Cloud()
    private var login = initialLogin
    private val syncLock = Mutex()
    private val databaseName = initialLogin?.let {
        val project = BuildConfig.SUPABASE_URL.substringAfter("https://").substringBefore('.')
        "ledger-$project-${UUID.fromString(it.id)}-${it.role}.db"
    } ?: "marquino-demo.db"
    private val db = Room.databaseBuilder(app, PosDatabase::class.java, databaseName).build()
    private val dao = db.book()
    private val _progress = MutableStateFlow(Progress())
    val progress = _progress.asStateFlow()
    val ledger = dao.observe().map { projectLedger(it.map(EntryRow::event)) }.flowOn(Dispatchers.Default)
    val pending = dao.observePending()
    val lastSync = dao.observeStamp()

    suspend fun product(id: String?, name: String, category: String, cost: Long, price: Long, opening: Int) {
        ownerOnly()
        require(name.isNotBlank() && name.length <= 80 && category.length <= 40) { "Enter a valid name and category." }
        require(cost in 0..999_999_999 && price in 1..999_999_999) { "Enter valid cost and selling prices." }
        require(opening in 0..100_000) { "Enter an opening quantity from 0 to 100,000." }
        db.withTransaction {
            val productId = id ?: UUID.randomUUID().toString()
            append(PRODUCT, json("product_id" to productId, "name" to name.trim(), "category" to category.trim(),
                "cost" to cost, "price" to price))
            if (id == null && opening > 0) {
                append(STOCK, json("product_id" to productId, "delta" to opening, "reason" to "Opening stock"))
            }
        }
        app.enqueueSync()
    }

    suspend fun adjust(id: String, delta: Int, reason: String) {
        ownerOnly()
        require(delta != 0 && delta in -100_000..100_000 && reason.trim().length in 1..80) {
            "Enter a stock change and a reason."
        }
        db.withTransaction {
            val product = snapshot().products.firstOrNull { it.id == id } ?: error("Product is unavailable.")
            require(delta > 0 || product.quantity + delta >= 0) { "The adjustment exceeds recorded stock." }
            append(STOCK, json("product_id" to id, "delta" to delta, "reason" to reason.trim()))
        }
        app.enqueueSync()
    }

    suspend fun checkout(cart: Map<String, Pair<Int, String>>, cash: Long): Sale {
        require(cart.size in 1..100) { "Add 1 to 100 different products to the sale." }
        require(cash in 1..999_999_999) { "Enter a valid cash amount." }
        val sale = db.withTransaction {
            val products = snapshot().products.associateBy { it.id }
            val lines = cart.map { (id, selected) ->
                val product = products[id] ?: error("A product is unavailable. Review the cart.")
                val (quantity, version) = selected
                require(version == product.version) { "${product.name} changed. Review the cart." }
                require(quantity in 1..10_000 && quantity <= product.quantity) { "Check the stock for ${product.name}." }
                SaleLine(id, version, product.name, quantity, product.price, product.cost)
            }
            require(cash >= lines.sumOf { it.total }) { "Cash received must cover the sale total." }
            val row = append(SALE, json("lines" to JSONArray(lines.map(SaleLine::payload)), "cash" to cash,
                "register" to register))
            Sale(row.id, row.time, register, lines, cash)
        }
        app.enqueueSync()
        return sale
    }

    suspend fun expense(category: String, note: String, amount: Long, fromDrawer: Boolean) {
        ownerOnly()
        require(category.trim().length in 1..40 && note.trim().length <= 160 && amount in 1..999_999_999) {
            "Enter an expense category and a valid amount."
        }
        append(EXPENSE, json("category" to category.trim(), "note" to note.trim(), "amount" to amount,
            "register" to register, "from_drawer" to fromDrawer))
        app.enqueueSync()
    }

    suspend fun refund(id: String, restock: Boolean) {
        ownerOnly()
        syncLock.withLock {
            val sale = snapshot().sales.firstOrNull { it.id == id } ?: error("Sale is unavailable.")
            check(sale.refundedAt == null) { "This sale is already refunded." }
            val body = json("sale_id" to id, "restock" to restock, "register" to register)
            if (isDemo) {
                append(REFUND, body)
            } else {
                exchange()
                check(snapshot().sales.firstOrNull { it.id == id }?.refundedAt == null) {
                    "This sale is already refunded."
                }
                val refund = LedgerEntry(UUID.randomUUID().toString(), REFUND, body, System.currentTimeMillis())
                authorized { cloud.push(refund, it) }
                db.withTransaction { dao.write(EntryRow(id = refund.id, kind = REFUND,
                    payload = refund.body.toString(), time = refund.time)) }
                app.enqueueSync()
            }
        }
    }

    suspend fun sync(): Boolean = syncLock.withLock {
        if (isDemo || !app.isCurrent(this)) return@withLock true
        _progress.value = Progress(syncing = true)
        try {
            exchange()
            dao.stamp(SyncStamp(time = System.currentTimeMillis()))
            _progress.value = Progress()
            true
        } catch (cancelled: CancellationException) {
            _progress.value = Progress()
            throw cancelled
        } catch (error: Exception) {
            _progress.value = Progress(error = error.posMessage())
            (error as? CloudFailure)?.status in setOf(400, 401, 403, 404)
        }
    }

    private suspend fun exchange() {
        var failed: CloudFailure? = null
        for (row in dao.pending()) {
            try {
                authorized { cloud.push(row.event(), it) }
            } catch (failure: CloudFailure) {
                if (failure.status !in 400..499) throw failure
                failed = failure
                break
            }
        }
        while (true) {
            val batch = authorized { cloud.pull(dao.revision(), it) }
            if (batch.isEmpty()) break
            db.withTransaction {
                for ((entry, revision) in batch) {
                    dao.write(EntryRow(dao.orderOf(entry.id) ?: 0, entry.id, entry.kind,
                        entry.body.toString(), entry.time, revision))
                }
            }
        }
        failed?.let { throw it }
    }

    private suspend fun <T> authorized(action: suspend (String) -> T): T {
        check(app.isCurrent(this)) { "Sign in again to continue." }
        var current = requireNotNull(login)
        if (current.expiry - 45 <= System.currentTimeMillis() / 1000) current = renew(current)
        return try {
            action(current.access)
        } catch (failure: CloudFailure) {
            if (failure.status != 401) throw failure
            action(renew(current).access)
        }
    }

    private suspend fun renew(current: Login): Login = cloud.refresh(current).also {
        app.updateLogin(this, it)
        login = it
    }

    private suspend fun append(kind: String, body: JSONObject): EntryRow {
        check(app.isCurrent(this)) { "Sign in again to continue." }
        val row = EntryRow(id = UUID.randomUUID().toString(), kind = kind, payload = body.toString(),
            time = System.currentTimeMillis())
        dao.write(row)
        return row
    }

    private suspend fun snapshot() = withContext(Dispatchers.Default) { projectLedger(dao.all().map(EntryRow::event)) }

    private fun ownerOnly() = check(isOwner) { "Only the owner can perform this action." }

    suspend fun close() = syncLock.withLock { withContext(Dispatchers.IO) { db.close() } }
}

internal fun Exception.posMessage(): String = when (this) {
    is CloudFailure, is IllegalArgumentException, is IllegalStateException -> message ?: "Please try again."
    is java.io.IOException -> "Check your connection or printer and try again."
    else -> "Something went wrong. Please try again."
}

class PosApplication : Application() {
    private val _store = MutableStateFlow<PosStore?>(null)
    internal val store = _store.asStateFlow()
    internal val configured = BuildConfig.SUPABASE_URL.isNotEmpty()
    internal lateinit var printer: ReceiptPrinter
    private lateinit var storage: LoginStorage
    private lateinit var register: String
    private val sessionLock = Mutex()

    override fun onCreate() {
        super.onCreate()
        storage = LoginStorage(this)
        printer = ReceiptPrinter(this)
        val prefs = getSharedPreferences("register", MODE_PRIVATE)
        val code = prefs.getString("id", null) ?: UUID.randomUUID().toString().take(8).also {
            prefs.edit().putString("id", it).apply()
        }
        register = "${Build.MODEL.take(32)} / $code"
        val cached = if (configured) storage.read() else null
        if (cached != null || (!configured && BuildConfig.DEBUG)) _store.value = PosStore(this, cached, register)
    }

    internal suspend fun signIn(email: String, password: String) = sessionLock.withLock {
        val login = Cloud().signIn(email.trim(), password)
        withContext(Dispatchers.IO) { storage.write(login) }
        _store.value = PosStore(this, login, register)
        scheduleSync()
    }

    internal suspend fun signOut() {
        val previous = sessionLock.withLock {
            withContext(Dispatchers.IO) { storage.clear() }
            _store.value.also { _store.value = null }
        }
        previous?.close()
    }

    internal fun isCurrent(session: PosStore) = _store.value === session

    internal suspend fun updateLogin(session: PosStore, login: Login) = sessionLock.withLock {
        check(isCurrent(session)) { "Sign in again to continue." }
        withContext(Dispatchers.IO) { storage.write(login) }
    }

    internal fun enqueueSync() {
        if (!configured || _store.value == null) return
        WorkManager.getInstance(this).enqueueUniqueWork("pos-sync", ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<PosSyncWorker>().setConstraints(network).build())
    }

    internal fun scheduleSync() {
        if (!configured || _store.value == null) return
        enqueueSync()
        WorkManager.getInstance(this).enqueueUniquePeriodicWork("pos-sync-periodic", ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<PosSyncWorker>(15, TimeUnit.MINUTES).setConstraints(network).build())
    }

    private val network = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
}

class PosSyncWorker(context: Context, options: WorkerParameters) : CoroutineWorker(context, options) {
    override suspend fun doWork(): Result {
        val store = (applicationContext as PosApplication).store.value ?: return Result.success()
        return if (store.sync()) Result.success() else Result.retry()
    }
}
